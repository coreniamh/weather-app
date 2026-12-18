package com.weatherstation.web.dto;

import com.weatherstation.domain.RejectionReason;

/**
 * One metric value that was not stored, located precisely enough for the client to fix it.
 *
 * @param index  position in the submitted batch; 0 for a single-bundle request
 * @param metric the metric name as submitted, or null when the whole bundle was rejected
 */
public record RejectedReading(
        int index,
        String sensorId,
        String metric,
        RejectionReason reason,
        String detail) {
}
