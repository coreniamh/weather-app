package com.weatherstation.web.dto;

import com.weatherstation.domain.SensorStatus;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A count by status, then the sensors that are not OK. Listing all 500 would bury the three that
 * need attention, and the summary already carries the total. {@code ?includeOk=true} returns
 * everything, for a UI drawing the full fleet.
 */
public record SensorHealthResponse(Instant checkedAt,
                                   Map<SensorStatus, Integer> summary,
                                   List<SensorHealth> sensors) {
}
