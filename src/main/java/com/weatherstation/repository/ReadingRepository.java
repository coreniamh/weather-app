package com.weatherstation.repository;

import com.weatherstation.domain.Reading;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Read-side access to readings. Ingestion deliberately does not go through this repository —
 * see {@link ReadingUpsertRepository} for why.
 */
public interface ReadingRepository extends JpaRepository<Reading, Long> {
}
