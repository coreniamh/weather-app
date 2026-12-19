-- The fleet: 500 stations, 300 reporting every 5 minutes and 200 every 24 hours.
--
-- Sensors are seeded rather than created on first reading. Ingestion rejects unknown
-- identifiers, so the fleet is a known, bounded set and a typo'd sensor id is an error an
-- operator sees rather than a new "sensor" quietly appearing.
--
-- Commissioning sensor 501 currently requires a migration; a registration endpoint is not done.

INSERT INTO sensor (external_id, name, location, expected_interval_seconds, active)
SELECT
    'SENSOR-' || lpad(n::text, 3, '0'),
    'Weather Station ' || n,
    (ARRAY[
        'Dublin', 'Cork', 'Galway', 'Limerick', 'Waterford',
        'Sligo', 'Donegal', 'Kerry', 'Mayo', 'Wexford'
    ])[1 + (n % 10)],
    CASE WHEN n <= 300 THEN 300 ELSE 86400 END,
    TRUE
FROM generate_series(1, 500) AS n;
