package com.weatherstation;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts JDBC statements, so "one query, not N" can be asserted rather than asserted-in-a-comment.
 *
 * <p>A {@link org.springframework.beans.factory.config.BeanPostProcessor} wraps the autoconfigured
 * {@code DataSource}, and every connection it hands out is a dynamic proxy that tallies
 * {@code prepareStatement} and {@code createStatement}. This is the only level at which the
 * question can honestly be answered: PostgreSQL's own scan counters cannot distinguish one
 * statement that probes an index 500 times from 500 statements that probe it once each, and those
 * are exactly the two cases being told apart.
 */
@TestConfiguration
public class StatementCountingConfig {

    private static final AtomicInteger STATEMENTS = new AtomicInteger();

    public static void reset() {
        STATEMENTS.set(0);
    }

    public static int count() {
        return STATEMENTS.get();
    }

    @Bean
    static org.springframework.beans.factory.config.BeanPostProcessor countingDataSourceWrapper() {
        return new org.springframework.beans.factory.config.BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                return bean instanceof DataSource dataSource && !(bean instanceof CountingDataSource)
                        ? new CountingDataSource(dataSource)
                        : bean;
            }
        };
    }

    private static final class CountingDataSource extends DelegatingDataSource {

        CountingDataSource(DataSource target) {
            super(target);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return countingProxy(super.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return countingProxy(super.getConnection(username, password));
        }

        private Connection countingProxy(Connection delegate) {
            InvocationHandler handler = (proxy, method, args) -> {
                if (method.getName().startsWith("prepareStatement")
                        || method.getName().startsWith("createStatement")) {
                    STATEMENTS.incrementAndGet();
                }
                try {
                    return method.invoke(delegate, args);
                } catch (InvocationTargetException ex) {
                    // Unwrap, or every SQLException would reach the caller as a reflection error.
                    throw ex.getCause();
                }
            };
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, handler);
        }
    }
}
