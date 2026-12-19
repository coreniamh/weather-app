-- Sensor health asks a different question from every other query: not "aggregate a range" but
-- "when did each sensor last report". A grouped max(recorded_at) cannot be answered from an index
-- in PostgreSQL, which has no loose index scan, so it read every row in the table -- 12M at steady
-- state -- to produce 500 numbers, and did it once per gauge on every Prometheus scrape.
--
-- With this index the query becomes a LATERAL probe per sensor: 500 descending index lookups
-- stopping at the first row each, independent of how many readings the table holds.
--
-- uq_reading_dedup cannot serve it. Its leading column is sensor_id, but metric sits between
-- sensor_id and recorded_at, so "latest row for this sensor" would still have to scan and sort
-- every metric's entries for that sensor rather than stopping at the first.
CREATE INDEX idx_reading_sensor_time
    ON reading (sensor_id, recorded_at DESC);

COMMENT ON INDEX idx_reading_sensor_time IS
    'Serves the per-sensor latest-reading probe behind sensor health.';
