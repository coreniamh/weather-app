package com.weatherstation.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.Map;

/**
 * What a weather station sends: one sensor, one instant, and the metrics it managed to read.
 *
 * <p>The metrics arrive as a {@code Map<String, Double>} rather than a typed structure on
 * purpose. Stations report partial bundles — some have no rain gauge, some have a failed
 * humidity sensor — so a fixed shape with five nullable fields would not distinguish "not
 * fitted" from "failed to read". The raw string key also lets an unknown metric be reported as
 * a precise, per-metric rejection rather than failing the whole payload during deserialisation.
 */
public record ReadingBundleRequest(

        @NotBlank(message = "sensorId is required")
        @Size(max = 64, message = "sensorId must be at most 64 characters")
        String sensorId,

        @NotNull(message = "recordedAt is required")
        Instant recordedAt,

        @NotEmpty(message = "metrics must contain at least one reading")
        Map<String, Double> metrics) {
}
