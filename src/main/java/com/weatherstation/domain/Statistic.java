package com.weatherstation.domain;

import java.util.Optional;

/**
 * The aggregate a query asks for.
 *
 * <p>The brief states both that the service "should return the average value" and that the query
 * defines "the statistic for the metric: min, max, sum or average". Those contradict, so the
 * statistic is a parameter and AVG is the default, which satisfies both readings and makes the
 * brief's own example query work with nothing specified (DEC-005).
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

    /**
     * The SQL aggregate function name. Never interpolated from user input: callers map a parsed
     * enum constant to this, so the value reaching SQL is always one of four compile-time
     * constants.
     */
    public String sqlFunction() {
        return sqlFunction;
    }

    public static Optional<Statistic> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(valueOf(raw.trim().toUpperCase()));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }
}
