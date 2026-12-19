package com.weatherstation.web;

import java.util.List;

/**
 * A query named sensors that do not exist: a 404, not an empty 200.
 *
 * <p>"No such sensor" and "that sensor reported nothing" are different facts with the same shape,
 * and a UI that cannot tell them apart draws a confident empty chart for a mistyped id.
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
