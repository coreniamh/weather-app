package com.weatherstation.web.dto;

import com.weatherstation.domain.SensorStatus;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Fleet health: a count by status, then the sensors that are not OK.
 *
 * <p>{@code sensors} deliberately lists only LATE and DOWN. With 500 sensors, including the 497
 * healthy ones would bury the three that need attention in a response nobody reads to the end,
 * and the summary already carries the total. {@code ?includeOk=true} returns everything, for a UI
 * drawing a full fleet view.
 */
public record SensorHealthResponse(Instant checkedAt,
                                   Map<SensorStatus, Integer> summary,
                                   List<SensorHealth> sensors) {
}
