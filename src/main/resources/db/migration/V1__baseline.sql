-- Baseline schema for the weather sensor service.
--
-- Readings are stored narrow: one row per sensor/metric/instant rather than one row per
-- reported bundle with a nullable column per metric (DEC-002). Stations send partial bundles
-- and queries select individual metrics, both of which the narrow shape handles without sparse
-- columns or per-metric SQL.

CREATE TABLE sensor (
    id                        BIGSERIAL    PRIMARY KEY,
    external_id               VARCHAR(64)  NOT NULL,
    name                      VARCHAR(128),
    location                  VARCHAR(128),
    expected_interval_seconds INTEGER      NOT NULL,
    active                    BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at                TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT uq_sensor_external_id UNIQUE (external_id),
    -- A zero or negative interval would make staleness detection divide the fleet into
    -- "always late", so it is rejected at the source rather than guarded at every read.
    CONSTRAINT ck_sensor_interval_positive CHECK (expected_interval_seconds > 0)
);

COMMENT ON COLUMN sensor.expected_interval_seconds IS
    'How often this sensor should report. Staleness is judged as a multiple of this, so one '
    'rule covers both the 5-minute and the 24-hour fleet (DEC-009).';

CREATE TABLE reading (
    id          BIGSERIAL        PRIMARY KEY,
    sensor_id   BIGINT           NOT NULL,
    metric      VARCHAR(32)      NOT NULL,
    value       DOUBLE PRECISION NOT NULL,
    recorded_at TIMESTAMPTZ      NOT NULL,
    received_at TIMESTAMPTZ      NOT NULL DEFAULT now(),

    CONSTRAINT fk_reading_sensor FOREIGN KEY (sensor_id) REFERENCES sensor (id),

    -- Defence in depth behind the MetricType enum. Adding a metric needs a one-line constraint
    -- swap, which is O(1) with NOT VALID -- unlike the wide model, where it would mean adding a
    -- column to a table of millions of rows.
    CONSTRAINT ck_reading_metric CHECK (
        metric IN ('TEMPERATURE', 'HUMIDITY', 'PRESSURE', 'WIND_SPEED', 'RAINFALL')
    ),

    -- PostgreSQL stores NaN without complaint and treats it as equal to itself, and a single
    -- NaN turns every SUM and AVG over the containing range into NaN. One malfunctioning sensor
    -- would silently poison every aggregate that touched it, so it is refused at the column.
    CONSTRAINT ck_reading_value_finite CHECK (
        value <> 'NaN'::float8
        AND value <> 'Infinity'::float8
        AND value <> '-Infinity'::float8
    )
);

COMMENT ON COLUMN reading.recorded_at IS
    'When the sensor measured the value. Deduplication key, query key, and the basis for '
    'sensor health.';
COMMENT ON COLUMN reading.received_at IS
    'When this service stored the value. Separate from recorded_at so a backfill is '
    'distinguishable from a late duplicate (DEC-007).';

-- Deduplication and the per-sensor query path, in one index.
--
-- UNIQUE gives idempotent ingestion through ON CONFLICT DO NOTHING, which absorbs a sensor
-- replaying cached readings without a read-then-write race (DEC-004). metric is part of the key
-- because one bundle legitimately yields several rows sharing a sensor and an instant.
--
-- INCLUDE (value) carries the aggregated column in the index leaf, so a per-sensor MIN/MAX/
-- SUM/AVG over a date range is an index-only scan with no heap access. Folding the covering
-- index into the unique one avoids maintaining two indexes over nearly identical columns.
CREATE UNIQUE INDEX uq_reading_dedup
    ON reading (sensor_id, metric, recorded_at)
    INCLUDE (value);

-- The all-sensors query path. It cannot use the index above, whose leading column is sensor_id.
CREATE INDEX idx_reading_metric_time
    ON reading (metric, recorded_at)
    INCLUDE (sensor_id, value);
