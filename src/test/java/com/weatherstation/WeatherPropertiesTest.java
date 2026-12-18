package com.weatherstation;

import com.weatherstation.config.WeatherProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Plain unit test — no Spring context, so this runs in milliseconds and documents the
 * derivation rule on its own.
 */
class WeatherPropertiesTest {

    private static WeatherProperties props(int maxSpanDays, int bufferDays) {
        return new WeatherProperties(
                new WeatherProperties.Query(maxSpanDays, 1),
                new WeatherProperties.Retention(bufferDays),
                new WeatherProperties.Ingest(1000, 4_194_304L, java.time.Duration.ofMinutes(5), 20, 100));
    }

    @Test
    @DisplayName("retention always exceeds the longest queryable span")
    void retentionAlwaysExceedsMaxSpan() {
        for (int maxSpan = 1; maxSpan <= 90; maxSpan++) {
            for (int buffer = 0; buffer <= 10; buffer++) {
                WeatherProperties p = props(maxSpan, buffer);
                assertThat(p.retentionDays())
                        .as("retention must never be shorter than the max query span")
                        .isGreaterThanOrEqualTo(maxSpan);
            }
        }
    }

    @Test
    @DisplayName("documented defaults produce a 35-day retention window")
    void documentedDefaults() {
        assertThat(props(31, 4).retentionWindow()).isEqualTo(Duration.ofDays(35));
        assertThat(props(31, 4).maxQuerySpan()).isEqualTo(Duration.ofDays(31));
    }
}
