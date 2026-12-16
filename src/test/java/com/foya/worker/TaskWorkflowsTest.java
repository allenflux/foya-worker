package com.foya.worker;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TaskWorkflowsTest {
    @TempDir Path directory;
    private final AppConfig config = new AppConfig();
    private final LocalDate yesterday = LocalDate.now(ZoneId.of(config.timezone)).minusDays(1);

    private DailyStats day(LocalDate date, String... pairs) throws IOException {
        DailyStats day = new DailyStats();
        day.schemaVersion = DailyStats.BILLING_SCHEMA;
        day.date = date.toString();
        day.timezone = config.timezone;
        day.sourceFingerprint = StatsService.billingFingerprint(config, P0Client.resolveApiKey(config));
        day.fetchedAt = Instant.now().toString();
        for (int i = 0; i < pairs.length; i += 2) {
            var billing = P0BillingUsage.read(Json.MAPPER.valueToTree(Map.of("workflow_name", pairs[i + 1])));
            day.buckets.add(new DailyStats.Bucket("channel-" + i, pairs[i], 1, BigDecimal.ZERO, 0, billing));
            day.totalCount++;
        }
        return day;
    }

    @Test void mergesAllCompleteSourceDaysAndDistinguishesConflictsFromAbsentNames() throws Exception {
        var store = new LocalTestDailyCacheStore(directory);
        var workflows = new TaskWorkflows(store);
        config.reportDays = 1;
        config.workflowNames = Map.of("video", "手工显示名", "absent", "仅配置");
        assertEquals(Map.of(), workflows.read(config).names());
        assertNull(workflows.read(config).throughDate());

        store.write(config, day(yesterday, "video", "a-new", "video", "a-new", "", "missing-type",
                "image", "  ", "split", "a", "split", "b"));
        var oldDate = yesterday.minusDays(90);
        store.write(config, day(oldDate, "video", "z-old", "image", "retained", "split", "also-old"));
        store.write(config, day(yesterday.plusDays(1), "image", "partial"));
        var snapshot = workflows.read(config);
        assertEquals(yesterday.toString(), snapshot.throughDate());
        assertEquals(Map.of("video", "a-new", "image", "retained"), snapshot.names());
        assertEquals(List.of(new TaskWorkflows.Entry("image", "retained", oldDate.toString()),
                new TaskWorkflows.Entry("video", "a-new", yesterday.toString())), snapshot.entries());
        assertEquals(List.of(new TaskWorkflows.Unresolved("split", yesterday.toString())), snapshot.unresolved());

        var refreshed = day(yesterday, "split", "a", "split", "b");
        var last = yesterday.atStartOfDay(ZoneId.of(config.timezone)).plusMinutes(5).toInstant();
        refreshed.latestWorkflows.put("split", new DailyStats.WorkflowObservation("a", last.toString()));
        store.write(config, refreshed);
        var resolved = workflows.read(config);
        assertTrue(resolved.unresolved().isEmpty());
        assertEquals(Map.of("split", "a", "video", "z-old", "image", "retained"), resolved.names());
        assertEquals("手工显示名", config.workflowNames.get("video"));

        config.p0Endpoint = "http://localhost:9000/another-source";
        assertTrue(workflows.read(config).entries().isEmpty());
    }

    @Test void doesNotPublishInconsistentSummaryMetadata() throws Exception {
        var store = new LocalTestDailyCacheStore(directory);
        var workflows = new TaskWorkflows(store);
        var day = day(yesterday, "edit", "real");
        var start = yesterday.atStartOfDay(ZoneId.of(config.timezone)).toInstant();
        for (var invalid : List.of(new DailyStats.WorkflowObservation("foreign", start.toString()),
                new DailyStats.WorkflowObservation("real", start.minusNanos(1).toString()))) {
            day.latestWorkflows.put("edit", invalid);
            store.write(config, day);
            assertThrows(IOException.class, () -> workflows.read(config));
        }
    }

    @Test void allStatusDaysTakePrecedenceOverOlderSuccessOnlyRevisionsAndKeepInactiveTypes() throws Exception {
        var first = day(yesterday.minusDays(10), "quiet", "historic", "changed", "very-old");
        var old = day(yesterday, "changed", "success-only");
        var current = day(yesterday);
        current.sourceFingerprint = StatsService.fingerprint(config, P0Client.resolveApiKey(config));
        var time = yesterday.atStartOfDay(ZoneId.of(config.timezone)).toInstant().toString();
        current.latestWorkflows.put("changed", new DailyStats.WorkflowObservation("newer-failure", time));
        current.latestWorkflows.put("pending-only", new DailyStats.WorkflowObservation("waiting", time));
        var store = new DailyCacheStore() {
            final List<DailyStats> revisions = new java.util.ArrayList<>(List.of(first, old));
            public DailyStats read(AppConfig config, LocalDate date, String key) {
                return list(config, key).stream().filter(x -> x.date.equals(date.toString())).findFirst().orElse(null);
            }
            public void write(AppConfig config, DailyStats day) { revisions.add(day); }
            public List<DailyStats> list(AppConfig config, String key) {
                return revisions.stream().filter(x -> x.sourceFingerprint.equals(key)).toList();
            }
        };
        var workflows = new TaskWorkflows(store);
        assertEquals(Map.of("changed", "success-only", "quiet", "historic"), workflows.read(config).names());
        store.write(config, current);
        assertEquals(Map.of("changed", "newer-failure", "quiet", "historic", "pending-only", "waiting"),
                workflows.read(config).names());
        var stats = new StatsService(store);
        assertSame(current, stats.cachedDays(config, yesterday, 1).getFirst());
        assertEquals(2, stats.cacheIndex(config).size());
        current.latestWorkflows.put("pending-only", new DailyStats.WorkflowObservation("bad", "not-a-time"));
        assertThrows(IOException.class, () -> workflows.read(config));
    }

    @Test void dailyCollectionWithoutTelegramPullsOnlyYesterdayAndReusesItAfterRestart() throws Exception {
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        byte[] response = Json.MAPPER.writeValueAsBytes(Map.of("has_more", false, "tasks", List.of(Map.of(
                "created_at", yesterday.atTime(14, 0).toString(), "status", 0, "task_type", "edit", "workflow_name", "raw-v2"))));
        upstream.createContext("/tasks", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        upstream.start();
        try {
            for (int i = 0; i < 2; i++) try (WorkerService worker = TestWorkers.create(directory)) {
                worker.configs.update(Json.MAPPER.valueToTree(Map.of(
                        "p0Endpoint", "http://127.0.0.1:" + upstream.getAddress().getPort() + "/tasks",
                        "p0MaxAttempts", 1, "sendTime", "00:00", "scheduleEnabled", false, "telegramBots", List.of())));
                if (i == 0) {
                    var source = worker.configs.snapshot();
                    var legacy = day(yesterday);
                    legacy.sourceFingerprint = StatsService.billingFingerprint(source, P0Client.resolveApiKey(source));
                    new LocalTestDailyCacheStore(directory).write(source, legacy);
                }
                worker.scheduledTick();
                long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (worker.jobs.isRunning() && System.nanoTime() < deadline) Thread.sleep(10);
                var job = Json.MAPPER.valueToTree(worker.jobs.status()).path("job");
                assertEquals("completed", job.path("state").asText(), job.toPrettyString());
                assertEquals(Map.of("edit", "raw-v2"), worker.taskWorkflows().names());
                worker.scheduledTick();
                assertEquals(job.path("id"), Json.MAPPER.valueToTree(worker.jobs.status()).at("/job/id"));
                assertEquals(24, requests.get());
            }
        } finally { upstream.stop(0); }
    }
}
