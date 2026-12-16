package com.foya.worker;

import com.foya.worker.persistence.WorkerLock;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@Import(StorageModule.class)
class MigrationApplication {
    @Bean
    ApplicationRunner importLegacy(LegacyMigration migration, WorkerLock lock) {
        return args -> {
            boolean remote = !args.containsOption("local-only");
            var required = args.getOptionValues("min-days");
            int minimum = required == null ? (remote ? 1 : 0) : Integer.parseInt(required.getFirst());
            migration.migrate(remote, args.containsOption("all-revisions"), minimum, lock::valid);
        };
    }
}
