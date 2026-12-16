package com.foya.worker;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.util.UUID;

/** Always start a fresh local cluster. Never pick up a developer's application datasource. */
public final class PostgresTestSupport {
    private static EmbeddedPostgres postgres;

    private PostgresTestSupport() {}

    static synchronized String freshUrl() throws IOException {
        if (postgres == null) {
            postgres = EmbeddedPostgres.builder().setPort(0).setServerConfig("listen_addresses", "127.0.0.1").start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { postgres.close(); }
                catch (IOException e) { throw new IllegalStateException(e); }
            }));
        }
        String name = "worker_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(postgres.getPostgresDatabase()).execute("CREATE DATABASE " + name);
        return "jdbc:postgresql://127.0.0.1:" + postgres.getPort() + "/" + name;
    }

    public static JdbcTemplate database() throws Exception {
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(freshUrl(), "postgres", "");
        Flyway.configure().dataSource(source).load().migrate();
        return new JdbcTemplate(source);
    }
}
