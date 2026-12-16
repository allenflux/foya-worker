package com.foya.worker;

import com.foya.worker.delivery.DeliveryTargets;
import com.foya.worker.persistence.StateStore;
import com.foya.worker.reporting.DailyReports;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import({StorageModule.class, WorkerSchedules.class})
class WorkerModule {
    @Bean
    ConfigStore configs(StateStore store, LegacyMigration migration) throws IOException {
        migration.requireReady();
        return new ConfigStore(store);
    }

    @Bean TelegramDirectory directory(StateStore store) throws IOException { return new TelegramDirectory(store); }
    @Bean TelegramClient telegramClient() { return new TelegramClient(); }
    @Bean LlmClient llmClient() { return new LlmClient(); }
    @Bean StatsService stats(DailyCacheStore store) { return new StatsService(store); }
    @Bean TaskWorkflows workflows(DailyCacheStore store) { return new TaskWorkflows(store); }
    @Bean DailyReports reports(StatsService stats, ConfigStore configs) { return new DailyReports(stats, configs); }
    @Bean DeliveryTargets targets(TelegramDirectory directory) { return new DeliveryTargets(directory); }

    @Bean
    MeterBinder workerMetrics(WorkerService worker) {
        return registry -> {
            registry.gauge("foya.job.running", worker.jobs, jobs -> jobs.isRunning() ? 1 : 0);
            FunctionCounter.builder("foya.job.completed", worker.jobs, JobManager::completedJobs).register(registry);
            FunctionCounter.builder("foya.job.failed", worker.jobs, JobManager::failedJobs).register(registry);
            FunctionCounter.builder("foya.worker.errors", worker.jobs, JobManager::errorCount).register(registry);
        };
    }

    @Bean(destroyMethod = "close")
    WorkerService worker(StateStore store, ConfigStore configs, TelegramClient telegram, TelegramDirectory directory,
                         StatsService stats, TaskWorkflows workflows, DailyReports reports,
                         DeliveryTargets targets, LlmClient llm) throws IOException {
        return new WorkerService(store, configs, telegram, directory, stats, workflows, new JobManager(), reports, targets, llm);
    }
}
