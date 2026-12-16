package com.foya.worker;

import com.foya.worker.persistence.PostgresStateStore;
import com.foya.worker.persistence.WorkerLock;
import java.nio.file.Path;
import java.sql.SQLException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
class StorageModule {
    @Bean(destroyMethod = "close")
    WorkerLock workerLock(DataSourceProperties properties) throws SQLException {
        return new WorkerLock(properties);
    }

    @Bean
    FlywayMigrationStrategy flywayMigrationStrategy(WorkerLock owner) {
        return flyway -> flyway.migrate();
    }

    @Bean
    PostgresStateStore stateStore(JdbcTemplate jdbc, WorkerLock owner) {
        return new PostgresStateStore(jdbc, owner::valid);
    }

    @Bean
    PostgresDailyCacheStore dailyStore(JdbcTemplate jdbc, @Value("${foya.remote-mirror}") boolean mirror) {
        return new PostgresDailyCacheStore(jdbc, mirror ? new RemoteDailyCacheStore() : null);
    }

    @Bean
    LegacyMigration migration(JdbcTemplate jdbc, PostgresStateStore state, PostgresDailyCacheStore days,
                              @Value("${foya.data-dir}") String directory) {
        return new LegacyMigration(jdbc, state, days, Path.of(directory).toAbsolutePath());
    }
}
