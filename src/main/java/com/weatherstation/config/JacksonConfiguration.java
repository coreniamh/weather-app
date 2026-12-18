package com.weatherstation.config;

import com.fasterxml.jackson.core.JsonParser;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JacksonConfiguration {

    /**
     * Reject a JSON object that repeats a key instead of silently keeping the last one.
     *
     * <p>{@code {"TEMPERATURE": 8.4, "TEMPERATURE": 22.1}} has no correct interpretation. The
     * default behaviour — take the last — would store one of two contradictory readings with no
     * indication that the other existed. For a payload whose whole purpose is measurement, a
     * silent arbitrary choice is worse than an error.
     *
     * <p>Uses {@code JsonParser.Feature} rather than the newer {@code StreamReadFeature}:
     * Spring's {@code Jackson2ObjectMapperBuilder} only maps the former, and handing it the
     * latter fails at context startup with "Unknown feature class".
     */
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer strictDuplicateDetection() {
        return builder -> builder.featuresToEnable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }
}
