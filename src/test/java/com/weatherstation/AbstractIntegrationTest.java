package com.weatherstation;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * One PostgreSQL container, shared by every integration test in the suite.
 *
 * <p>Started once in a static initialiser and never explicitly stopped — Testcontainers' Ryuk
 * sidecar reaps it when the JVM exits. The alternative, a JUnit-managed container per test
 * class, pays a few seconds of startup for every class.
 *
 * <p>Tests run against real PostgreSQL rather than H2 by deliberate choice (DEC-011). The
 * behaviour this design depends on — {@code ON CONFLICT} upserts, covering indexes, unique
 * violations under concurrency, NaN handling — is exactly the behaviour H2 does not reproduce
 * faithfully, so an H2-green suite would prove nothing about the most likely bugs.
 */
@SpringBootTest
public abstract class AbstractIntegrationTest {

    protected static final PostgreSQLContainer<?> POSTGRES;

    static {
        POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }
}
