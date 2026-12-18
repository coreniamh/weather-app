package com.weatherstation.domain;

import java.util.Locale;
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

    /**
     * Whether this statistic returns a value that a sensor actually reported.
     *
     * <p>MIN and MAX select a stored reading; SUM and AVG compute a new number. The difference
     * decides rounding: a computed average of doubles comes back as 8.420000000000002, which is
     * binary floating-point noise and is rounded away, but rounding a selected reading would
     * misreport a measurement the sensor really sent. So the two are not treated alike.
     */
    public boolean selectsAnActualReading() {
        return this == MIN || this == MAX;
    }

    /** The valid values, for error messages. Built from the enum so it cannot drift. */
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
