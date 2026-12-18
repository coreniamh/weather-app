package com.weatherstation.web;

import java.util.List;

/**
 * A query named sensors that do not exist.
 *
 * <p>A 404 rather than an empty 200, and this is the whole point. "No such sensor" and "that
 * sensor reported nothing in this window" are different facts with the same shape — an empty
 * result set — and a UI that cannot tell them apart will show a clean, confident "no data" chart
 * for a sensor ID that was simply mistyped. Distinguishing them in the protocol is the only
 * place the distinction can be made.
 */
public class UnknownSensorException extends RuntimeException {

    private final List<String> unknownSensorIds;

    public UnknownSensorException(List<String> unknownSensorIds) {
        super("Unknown sensor ids: " + unknownSensorIds);
        this.unknownSensorIds = List.copyOf(unknownSensorIds);
    }

    public List<String> unknownSensorIds() {
        return unknownSensorIds;
    }
}
