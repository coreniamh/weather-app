package com.weatherstation.domain;

import java.util.Locale;
import java.util.Optional;

/**
 * The aggregate a query asks for.
 *
 * <p>The brief says both "should return the average value" and "the statistic for the metric:
 * min, max, sum or average". A parameter defaulting to AVG satisfies both.
 */
public enum Statistic {

    MIN("min"),
    MAX("max"),
    SUM("sum"),
    AVG("avg");

    public static final Statistic DEFAULT = AVG;

    private final String sqlFunction;

    Statistic(String sqlFunction) {
        this.sqlFunction = sqlFunction;
    }

    /** The SQL function name. Reached only from a parsed enum constant, never from user input. */
    public String sqlFunction() {
        return sqlFunction;
    }

    /**
     * Whether this returns a value a sensor actually reported. MIN and MAX select a stored
     * reading; SUM and AVG compute one. Decides rounding: an average prints as
     * 8.420000000000002 and is rounded, but rounding a stored reading misreports a measurement.
     */
    public boolean selectsAnActualReading() {
        return this == MIN || this == MAX;
    }

    /** Valid values for error messages, built from the enum so it cannot drift. */
    public static String validValues() {
        StringBuilder names = new StringBuilder();
        for (Statistic statistic : values()) {
            if (!names.isEmpty()) {
                names.append(", ");
            }
            names.append(statistic.name());
        }
        return names.toString();
    }

    public static Optional<Statistic> parse(String raw) {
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
