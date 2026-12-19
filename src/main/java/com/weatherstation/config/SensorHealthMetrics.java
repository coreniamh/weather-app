package com.weatherstation.config;

import com.weatherstation.domain.SensorStatus;
import com.weatherstation.service.SensorHealthService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.stereotype.Component;

/**
 * Publishes sensor health as gauges, evaluated when Prometheus scrapes.
 *
 * <p>This is what replaces the scheduled job (DEC-035). A scrape is already a heartbeat arriving
 * every 15 to 60 seconds, so binding the gauge to a function means the fleet is re-checked on that
 * cadence with no thread, no cached state and no scheduler to die quietly. The alerting story is
 * unchanged — {@code weather_sensors_down > 0} is a Prometheus rule — and there is no longer a
 * background task between the database and the alert that could stop running without anyone
 * noticing.
 *
 * <p>The cost is one grouped query per scrape. At 500 sensors that is a single indexed aggregate,
 * which is less work than the scheduler's own query would have been at the same frequency.
 */
@Component
public class SensorHealthMetrics implements MeterBinder {

    private final SensorHealthService healthService;

    public SensorHealthMetrics(SensorHealthService healthService) {
        this.healthService = healthService;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        gauge(registry, SensorStatus.DOWN, "weather.sensors.down",
                "Active sensors that have not reported within 3x their expected interval");
        gauge(registry, SensorStatus.LATE, "weather.sensors.late",
                "Active sensors overdue by more than 1.5x their expected interval");
        gauge(registry, SensorStatus.OK, "weather.sensors.ok",
                "Active sensors reporting on schedule");
    }

    private void gauge(MeterRegistry registry, SensorStatus status, String name, String help) {
        Gauge.builder(name, healthService, service -> service.count(status))
                .description(help)
                .strongReference(true)
                .register(registry);
    }
}
