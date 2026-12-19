package com.weatherstation.config;

import com.weatherstation.domain.SensorStatus;
import com.weatherstation.service.SensorHealthService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.stereotype.Component;

/**
 * Sensor health as gauges, evaluated when Prometheus scrapes.
 *
 * <p>This replaces the scheduled job. A scrape is already a heartbeat every 15 to 60 seconds, so
 * binding each gauge to a function re-checks the fleet on that cadence with no thread and no
 * cached state. {@code weather_sensors_down > 0} is still the alert rule, with nothing between
 * the database and the alert that could stop running unnoticed.
 *
 * <p>Costs one query per gauge, so three per scrape -- each a lateral probe of 500 index rows,
 * not a scan of the readings. An earlier version of this comment claimed one query per scrape,
 * which was never true: Micrometer evaluates each gauge's function independently. Collapsing the
 * three into one would mean caching a snapshot, and a cached gauge can report a fleet state that
 * has already changed, which is the property this design exists to avoid.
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
