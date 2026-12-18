package com.weatherstation.repository;

import com.weatherstation.domain.Sensor;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SensorRepository extends JpaRepository<Sensor, Long> {

    Optional<Sensor> findByExternalId(String externalId);

    List<Sensor> findAllByExternalIdIn(Collection<String> externalIds);

    List<Sensor> findAllByActiveTrue();

    long countByActiveTrue();
}
