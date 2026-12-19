package com.weatherstation.config;

import com.weatherstation.domain.SensorStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The staleness rule, as arithmetic.
 *
 * <p>Both sensor cadences are exercised against the same rule, which is the point of expressing
 * the thresholds as multiples: a test that only covered the 5-minute sensor would pass just as
 * happily against a hardcoded 15-minute threshold.
 */
class SensorStatusTest {

    private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");
    private static final int FIVE_MINUTES = 300;
    private static final int ONE_DAY = 86_400;

    private static SensorStatus after(Duration silence, int interval) {
        return SensorStatus.of(NOW.minus(silence), interval, NOW);
    }

    @Test
    @DisplayName("a 5-minute sensor: 4 min OK, 10 min LATE, 20 min DOWN")
    void fastSensor() {
        assertThat(after(Duration.ofMinutes(4), FIVE_MINUTES)).isEqualTo(SensorStatus.OK);
        assertThat(after(Duration.ofMinutes(10), FIVE_MINUTES)).isEqualTo(SensorStatus.LATE);
        assertThat(after(Duration.ofMinutes(20), FIVE_MINUTES)).isEqualTo(SensorStatus.DOWN);
    }

    @Test
    @DisplayName("a 24-hour sensor: 30 h OK, 48 h LATE, 80 h DOWN — the same rule")
    void dailySensor() {
        assertThat(after(Duration.ofHours(30), ONE_DAY)).isEqualTo(SensorStatus.OK);
        assertThat(after(Duration.ofHours(48), ONE_DAY)).isEqualTo(SensorStatus.LATE);
        assertThat(after(Duration.ofHours(80), ONE_DAY)).isEqualTo(SensorStatus.DOWN);
    }

    @Test
    @DisplayName("BREAK: a sensor that has never reported is DOWN, and does not NPE")
    void neverReported() {
        assertThat(SensorStatus.of(null, FIVE_MINUTES, NOW))
                .as("a null last-reading is the worst case, not the quietest one")
                .isEqualTo(SensorStatus.DOWN);
    }

    @Test
    @DisplayName("BREAK: both thresholds are exact, and exactly-on is not yet over")
    void boundariesAreExact() {
        // 1.5x = 450s and 3x = 900s. The comparison is strictly greater-than, so a sensor landing
        // exactly on a threshold is still in the better state -- otherwise a sensor reporting
        // precisely on schedule would flicker at its own boundary.
        assertThat(after(Duration.ofSeconds(450), FIVE_MINUTES)).isEqualTo(SensorStatus.OK);
        assertThat(after(Duration.ofSeconds(451), FIVE_MINUTES)).isEqualTo(SensorStatus.LATE);
        assertThat(after(Duration.ofSeconds(900), FIVE_MINUTES)).isEqualTo(SensorStatus.LATE);
        assertThat(after(Duration.ofSeconds(901), FIVE_MINUTES)).isEqualTo(SensorStatus.DOWN);
    }

    @Test
    @DisplayName("BREAK: a reading timestamped in the future does not read as stale")
    void futureReadingIsOk() {
        // Ingestion permits a small clock skew, so a reading can legitimately sit slightly ahead
        // of our clock. The silence then computes negative, which must not wrap into DOWN.
        assertThat(SensorStatus.of(NOW.plusSeconds(60), FIVE_MINUTES, NOW))
                .isEqualTo(SensorStatus.OK);
    }
}
