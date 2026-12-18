package com.weatherstation.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * A weather station. Sensors are pre-registered and never created implicitly by an incoming
 * reading (DEC-015): an auto-created sensor would have no expected reporting interval, so it
 * could never be detected as missing, which defeats the health monitoring entirely.
 */
@Entity
@Table(name = "sensor")
public class Sensor {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The identifier the sensor reports as. Stable, externally owned, unique. */
    @Column(name = "external_id", nullable = false, length = 64, updatable = false)
    private String externalId;

    @Column(name = "name", length = 128)
    private String name;

    @Column(name = "location", length = 128)
    private String location;

    /** How often this sensor is expected to report. Drives staleness detection in M4. */
    @Column(name = "expected_interval_seconds", nullable = false)
    private int expectedIntervalSeconds;

    /** Decommissioned sensors stay for their foreign keys but stop being alerted on. */
    @Column(name = "active", nullable = false)
    private boolean active = true;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected Sensor() {
        // for JPA
    }

    public Sensor(String externalId, String name, String location, int expectedIntervalSeconds) {
        this.externalId = Objects.requireNonNull(externalId, "externalId");
        this.name = name;
        this.location = location;
        this.expectedIntervalSeconds = expectedIntervalSeconds;
        this.active = true;
        this.createdAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public String getExternalId() {
        return externalId;
    }

    public String getName() {
        return name;
    }

    public String getLocation() {
        return location;
    }

    public int getExpectedIntervalSeconds() {
        return expectedIntervalSeconds;
    }

    public Duration getExpectedInterval() {
        return Duration.ofSeconds(expectedIntervalSeconds);
    }

    public boolean isActive() {
        return active;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Sensor sensor)) {
            return false;
        }
        // Identity by external id: it is the stable, externally meaningful key, and unlike the
        // surrogate id it exists before the row is persisted.
        return Objects.equals(externalId, sensor.externalId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(externalId);
    }

    @Override
    public String toString() {
        return "Sensor[" + externalId + ", every " + expectedIntervalSeconds + "s"
                + (active ? "" : ", INACTIVE") + "]";
    }
}
