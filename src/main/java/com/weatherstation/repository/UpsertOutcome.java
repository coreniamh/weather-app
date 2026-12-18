package com.weatherstation.repository;

/**
 * What a batch insert actually did. Duplicates are a normal, expected outcome rather than an
 * error: sensors retry, and a replayed payload must be a no-op.
 */
public record UpsertOutcome(int inserted, int duplicates) {

    public static final UpsertOutcome EMPTY = new UpsertOutcome(0, 0);

    public int total() {
        return inserted + duplicates;
    }

    public UpsertOutcome plus(UpsertOutcome other) {
        return new UpsertOutcome(inserted + other.inserted, duplicates + other.duplicates);
    }
}
