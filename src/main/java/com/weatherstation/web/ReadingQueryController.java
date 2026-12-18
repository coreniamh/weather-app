package com.weatherstation.web;

import com.weatherstation.service.ReadingQueryService;
import com.weatherstation.web.dto.ReadingQueryResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Read side of the API: aggregate statistics over a date range.
 *
 * <p>Every parameter is optional, which is what makes the brief's own example work as
 * {@code ?sensorIds=SENSOR-001&metrics=TEMPERATURE,HUMIDITY&from=<7 days ago>}. Defaults are
 * resolved in the service, not here, so they are testable without a servlet.
 *
 * <p>{@code Instant} binding is left to Spring's converter, which requires a real ISO-8601
 * instant with an offset. A timestamp without a zone is refused rather than assumed to be UTC —
 * the same rule as ingestion, for the same reason: guessing a zone silently shifts a window by up
 * to a day.
 */
@RestController
public class ReadingQueryController {

    private final ReadingQueryService queryService;

    public ReadingQueryController(ReadingQueryService queryService) {
        this.queryService = queryService;
    }

    @GetMapping(value = "/api/v1/readings/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReadingQueryResponse> query(
            @RequestParam(required = false) List<String> sensorIds,
            @RequestParam(required = false) List<String> metrics,
            @RequestParam(required = false) String statistic,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to) {

        return ResponseEntity.ok(queryService.query(sensorIds, metrics, statistic, from, to));
    }
}
