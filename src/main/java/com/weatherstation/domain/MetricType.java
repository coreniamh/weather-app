package com.weatherstation.domain;

import java.util.Locale;
import java.util.Optional;

/**
 * The metrics an all-in-one weather station can report, with the unit each is stored in.
 *
 * <p>Ranges are wider than Irish climate records on purpose: they reject sensor faults — a stuck
 * line reading -9999, a humidity of 500% — not unusual weather.
 *
 * <p>Source of truth for what a valid metric is. The database carries a matching CHECK
 * constraint, kept in step by {@code MetricTypeSchemaTest}.
 */
public enum MetricType {

    TEMPERATURE(Unit.CELSIUS, -30.0, 50.0),
    HUMIDITY(Unit.PERCENT, 0.0, 100.0),
    PRESSURE(Unit.HECTOPASCAL, 850.0, 1100.0),
    WIND_SPEED(Unit.METRES_PER_SECOND, 0.0, 120.0),
    RAINFALL(Unit.MILLIMETRES, 0.0, 500.0);

    public enum Unit {
        CELSIUS, PERCENT, HECTOPASCAL, METRES_PER_SECOND, MILLIMETRES
    }

    private final Unit unit;
    private final double min;
    private final double max;

    MetricType(Unit unit, double min, double max) {
        this.unit = unit;
        this.min = min;
        this.max = max;
    }

    public Unit unit() {
        return unit;
    }

    public double min() {
        return min;
    }

    public double max() {
        return max;
    }

    /**
     * Rejects NaN and both infinities as well as out-of-range values. PostgreSQL stores NaN
     * happily, and one NaN turns every AVG and SUM over its range into NaN.
     */
    public boolean accepts(double value) {
        return Double.isFinite(value) && value >= min && value <= max;
    }

    public String rejectionReason(double value) {
        if (Double.isNaN(value)) {
            return "value must be a number, was NaN";
        }
        if (Double.isInfinite(value)) {
            return "value must be finite, was " + value;
        }
        if (value < min || value > max) {
            return "%s must be between %s and %s %s, was %s"
                    .formatted(name(), min, max, unit, value);
        }
        return null;
    }

    /** Case-insensitive lookup that does not throw, for mapping untrusted input. */
    public static Optional<MetricType> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(valueOf(raw.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }
}
