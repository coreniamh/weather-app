package com.weatherstation.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Time is injected, never read from {@code Instant.now()} directly in business code.
 *
 * <p>Staleness detection and retention both turn on "how long ago", and a test that has to sleep
 * to exercise them is slow and flaky. With a fixed Clock a 72-hour-silent sensor is a value, not
 * a wait.
 */
@Configuration
public class ClockConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public Clock systemClock() {
        return Clock.systemUTC();
    }
}
