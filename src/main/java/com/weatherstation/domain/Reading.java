package com.weatherstation.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;

/**
 * One metric value from one sensor at one instant. Storage is narrow: a station reporting four
 * metrics produces four rows, not one row with four nullable columns.
 *
 * <p>Nothing reads or writes through this entity -- ingestion is a batched
 * {@code INSERT ... ON CONFLICT DO NOTHING} and aggregates are native SQL. Its one job is
 * {@code ddl-auto=validate}: if a migration and this model drift apart, startup fails rather
 * than some later query.
 */
@Entity
@Table(name = "reading")
public class Reading {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "sensor_id", nullable = false, updatable = false)
    private Sensor sensor;

    @Enumerated(EnumType.STRING)
    @Column(name = "metric", nullable = false, length = 32, updatable = false)
    private MetricType metric;

    @Column(name = "value", nullable = false)
    private double value;

    /**
     * When the sensor measured it. This is the deduplication key and the query key, and it is
     * what sensor health is judged on.
     */
    @Column(name = "recorded_at", nullable = false, updatable = false)
    private Instant recordedAt;

    /**
     * When we stored it. Separate from {@link #recordedAt} so a backfill from a sensor that was
     * offline is distinguishable from a late duplicate; without the split, a station dumping
     * six-hour-old data would look healthy because bytes arrived.
     */
    @Column(name = "received_at", nullable = false, updatable = false)
    private Instant receivedAt;

    protected Reading() {
        // for JPA
    }

    public Reading(Sensor sensor, MetricType metric, double value,
                   Instant recordedAt, Instant receivedAt) {
        this.sensor = Objects.requireNonNull(sensor, "sensor");
        this.metric = Objects.requireNonNull(metric, "metric");
        this.value = value;
        this.recordedAt = Objects.requireNonNull(recordedAt, "recordedAt");
        this.receivedAt = Objects.requireNonNull(receivedAt, "receivedAt");
    }

    public Long getId() {
        return id;
    }

    public Sensor getSensor() {
        return sensor;
    }

    public MetricType getMetric() {
        return metric;
    }

    public double getValue() {
        return value;
    }

    public Instant getRecordedAt() {
        return recordedAt;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }

    @Override
    public String toString() {
        return "Reading[" + (sensor == null ? "?" : sensor.getExternalId())
                + " " + metric + "=" + value + " at " + recordedAt + "]";
    }
}
