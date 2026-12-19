package com.weatherstation.web;

import com.weatherstation.service.SensorHealthService;
import com.weatherstation.web.dto.SensorHealthResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Fleet health. Always 200, even when sensors are down: a sensor failing is this endpoint
 * working, and the answer is bad news. A 503 would conflate "the fleet has a problem" with "this
 * service has a problem", leaving a poller unable to tell an outage from a flat battery.
 */
@RestController
public class SensorHealthController {

    private final SensorHealthService healthService;

    public SensorHealthController(SensorHealthService healthService) {
        this.healthService = healthService;
    }

    @GetMapping(value = "/api/v1/sensors/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SensorHealthResponse> health(
            @RequestParam(defaultValue = "false") boolean includeOk) {
        return ResponseEntity.ok(healthService.check(includeOk));
    }
}
