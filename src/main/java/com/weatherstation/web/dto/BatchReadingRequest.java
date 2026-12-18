package com.weatherstation.web.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/**
 * A backfill from a sensor that was offline and cached its readings.
 *
 * <p>Bounded deliberately. The cap is enforced in the service with a 413 naming the limit rather
 * than by a size annotation, so an oversized dump gets an actionable error instead of a generic
 * validation failure. Truly unbounded dumps are out of scope (OI-01).
 */
public record BatchReadingRequest(

        @NotEmpty(message = "readings must contain at least one bundle")
        List<@Valid ReadingBundleRequest> readings) {
}
