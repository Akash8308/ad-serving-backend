package com.adserve.testsupport;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One embedded PostgreSQL 16 per test JVM (zonky, no Docker). Each caller gets its own freshly migrated database,
 * so test classes never see each other's data.
 */
public final class TestPostgres {
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static EmbeddedPostgres server;

    private TestPostgres() { }

    public static synchronized EmbeddedPostgres server() {
        if (server == null) {
            try {
                server = EmbeddedPostgres.builder()
                        .setServerConfig("max_connections", "300")
                        .setServerConfig("timezone", "UTC")
                        .start();
            } catch (IOException e) {
                throw new UncheckedIOException("could not start embedded PostgreSQL", e);
            }
            EmbeddedPostgres started = server;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    started.close();
                } catch (IOException ignored) {
                    // the JVM is exiting anyway
                }
            }));
        }
        return server;
    }

    /** Creates a new empty database, applies the Flyway migrations, and returns its name. */
    public static String createDatabase() {
        String name = "adserve_t" + SEQ.incrementAndGet();
        try (Connection c = server().getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + name);
        } catch (SQLException e) {
            throw new IllegalStateException("could not create test database " + name, e);
        }
        try (HikariDataSource migrate = dataSource(name, 2)) {
            Flyway.configure().dataSource(migrate).locations("classpath:db/migration").load().migrate();
        }
        return name;
    }

    public static String jdbcUrl(String database) {
        return server().getJdbcUrl("postgres", database);
    }

    public static HikariDataSource dataSource(String database, int poolSize) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl(database));
        config.setUsername("postgres");
        config.setPassword("postgres");
        config.setMaximumPoolSize(poolSize);
        config.setMinimumIdle(0);
        return new HikariDataSource(config);
    }

    /** A fresh migrated database with its own pool. */
    public static HikariDataSource newDatabase(int poolSize) {
        return dataSource(createDatabase(), poolSize);
    }

    public static void truncateAll(DataSource ds) {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("TRUNCATE campaigns, ads, budget_accounts, reservations, outbox, processed_events, "
                    + "campaign_daily_stats CASCADE");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
