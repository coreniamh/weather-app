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
 * One metric value from one sensor at one instant.
 *
 * <p>Storage is narrow — a station reporting four metrics produces four rows, not one row with
 * four columns (DEC-002). Queries select individual metrics and bundles are frequently partial,
 * both of which the narrow shape handles without nullable columns or per-metric SQL.
 *
 * <p><b>Nothing reads or writes through this entity.</b> Ingestion uses a batched
 * {@code INSERT ... ON CONFLICT DO NOTHING} so duplicates are absorbed by the database rather
 * than by a read-then-write race, and aggregates are native SQL because grouping five metrics
 * across 500 sensors is not work JPA should be asked to do.
 *
 * <p>Its one job is {@code ddl-auto=validate}: if a migration and this model drift apart, startup
 * fails instead of some later query. That is a small job, and stating it plainly is the point —
 * an earlier version of this comment claimed the entity "exists for reads", which stopped being
 * true the moment the query path became native SQL. Its companion {@code ReadingRepository} was
 * deleted for having no job at all (DEC-033).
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
     * When we stored it. Separate from {@link #recordedAt} so that a backfill from a sensor that
     * was offline is distinguishable from a late-arriving duplicate (DEC-007). Without the
     * split, a station dumping six-hour-old data would look healthy simply because bytes
     * arrived.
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
