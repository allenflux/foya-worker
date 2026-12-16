package com.foya.worker;

import com.foya.worker.persistence.WorkerLock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class WorkerSchedules {
    private static final Logger LOG = LoggerFactory.getLogger(WorkerSchedules.class);
    private final ConfigurableApplicationContext context;
    private final WorkerLock owner;

    WorkerSchedules(ConfigurableApplicationContext context, WorkerLock owner) {
        this.context = context;
        this.owner = owner;
    }

    @Scheduled(fixedDelay = 5000)
    void verifyOwner() {
        if (!owner.valid() && context.isActive()) {
            LOG.error("数据库所有权连接中断，关闭应用，等待重启并重新读取投递记录。");
            Thread.ofPlatform().name("worker-lock-lost").start(context::close);
        }
    }

    @Bean
    @ConditionalOnProperty(name = "foya.scheduling.enabled", havingValue = "true", matchIfMissing = true)
    Timers timers(WorkerService worker) { return new Timers(worker); }

    record Timers(WorkerService worker) {
        @Scheduled(initialDelay = 5000, fixedDelay = 30000)
        void daily() { worker.scheduledTick(); }

        @Scheduled(initialDelay = 1000, fixedDelay = 15000)
        void telegram() { worker.pollTelegram(); }

        // In-memory checks only between hour boundaries and scheduled five-minute retries.
        @Scheduled(fixedDelay = 1000)
        void errors() { worker.hourlyErrorTick(Instant.now()); }

        @Scheduled(fixedDelay = 1000)
        void pending() { worker.hourlyPendingTick(Instant.now()); }
    }
}
