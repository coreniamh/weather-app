package com.weatherstation;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * A stopped clock, so that "ten minutes in the future" and "older than retention" are values
 * rather than waits. Tests that turn on elapsed time are otherwise either slow or flaky.
 */
@TestConfiguration
public class FixedClockConfig {

    public static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");

    @Bean
    @Primary
    public Clock fixedClock() {
        return Clock.fixed(NOW, ZoneOffset.UTC);
    }
}
