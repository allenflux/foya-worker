package com.foya.worker;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

class BerniniExecutionSampleTest {
    private static final String END = "2026-12-14T12:00:00+08:00";
    private static final Instant CREATED = Instant.parse("2026-12-14T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-14T04:03:00Z"), ZoneOffset.UTC);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<String> requested = new CopyOnWriteArrayList<>();
    private final AtomicBoolean credentialsSent = new AtomicBoolean();
    private final AppConfig config = new AppConfig();
    private HttpServer server;
    private URI endpoint;
    private volatile BiConsumer<String,ObjectNode> customize = (id, root) -> {};
    private volatile CountDownLatch gate = new CountDownLatch(0);

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/api/task_execution_stat/", this::serveSample);
        server.createContext("/api/tasks/list", exchange -> {
            try (exchange) {
                String query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
                List<ObjectNode> rows = new ArrayList<>();
                if (query.contains("start_time=2026-12-14T00:")) {
                    for (String id : List.of("prefix-e", "prefix-c", "prefix-a", "prefix-d", "prefix-b"))
                        rows.add(row(id, CREATED));
                    rows.add(row("failed", CREATED).put("status", -1));
                    rows.add(row("wrong-name", CREATED).put("workflow_name", "other"));
                    rows.add(row("invalid", CREATED).put("updated_at", CREATED.minusSeconds(5).toString()));
                    rows.add(row("unsafe/uuid", CREATED.plusSeconds(3600)));
                    rows.add(row("no-uuid", CREATED.plusSeconds(3600)).put("id", "id-only").without("uuid"));
                } else if (query.contains("start_time=2026-12-13T00:")) rows.add(row("one-old", CREATED.minusSeconds(86400)));
                else if (query.contains("start_time=2026-12-10T00:")) rows.add(row("too-old", CREATED.minusSeconds(4 * 86400)));
                send(exchange, Json.MAPPER.writeValueAsBytes(Map.of("tasks", rows, "total_count", rows.size())));
            }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        endpoint = URI.create(base + "/api/task_execution_stat/");
        config.p0Endpoint = base + "/api/tasks/list";
        config.p0ApiKey = "mock-p0-key";
        config.timezone = "UTC";
    }

    private ObjectNode row(String uuid, Instant created) {
        return Json.MAPPER.createObjectNode().put("uuid", uuid).put("status", 2)
                .put("task_type", BerniniMonitor.TASK_TYPE).put("workflow_name", BerniniMonitor.WORKFLOW)
                .put("created_at", created.toString()).put("updated_at", created.plusSeconds(600).toString());
    }

    private void serveSample(HttpExchange exchange) throws IOException {
        try (exchange) {
            String id = exchange.getRequestURI().getPath().substring("/api/task_execution_stat/".length());
            requested.add(id);
            if (exchange.getRequestHeaders().containsKey("apikey") || exchange.getRequestHeaders().containsKey("Authorization")
                    || exchange.getRequestHeaders().containsKey("Cookie")) credentialsSent.set(true);
            try { gate.await(8, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            if (id.equals("redirect")) {
                exchange.getResponseHeaders().set("Location", endpoint.resolve("must-not-follow").toString());
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            if (id.equals("bad-json")) { send(exchange, "{".getBytes(StandardCharsets.UTF_8)); return; }
            ObjectNode root = Json.MAPPER.createObjectNode().put("success", true);
            ObjectNode task = root.putObject("data").put("task_id", id).put("workflow_name", BerniniMonitor.WORKFLOW);
            ObjectNode data = task.putObject("data");
            data.putObject("execution_meta").put("total_execution_time", 400);
            customize.accept(id, root);
            send(exchange, Json.MAPPER.writeValueAsBytes(root));
        }
    }

    private static void send(HttpExchange exchange, byte[] body) throws IOException {
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    @AfterEach void stop() {
        gate.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    private BerniniExecutionSample sample(Duration limit) {
        return new BerniniExecutionSample(URI.create(config.p0Endpoint), endpoint, limit);
    }

    private void publish(BerniniExecutionSample sample, String... ids) {
        var selection = sample.selection(config);
        for (int i = 0; i < ids.length; i++) selection.offer(ids[i], 36 + i, 600_000_000, CREATED);
        sample.publish(selection, StatsService.fingerprint(config, config.p0ApiKey), END, CLOCK);
    }

    @Test void onDemandOnlyDeterministicByHourAndReusedAfterManualRefresh() throws Exception {
        try (var monitor = new BerniniMonitor(new TaskQueryService(), CLOCK, sample(Duration.ofSeconds(10)))) {
            assertThrows(IllegalStateException.class, () -> monitor.execution(config, END));
            var main = assertInstanceOf(BerniniMonitor.Report.class, monitor.get(config, false, false));
            assertEquals(END, main.endTime());
            assertTrue(requested.isEmpty());
            assertThrows(IllegalStateException.class, () -> monitor.execution(config, "old"));
            var report = assertInstanceOf(BerniniExecutionSample.Report.class, monitor.execution(config, END));
            assertEquals(END, report.endTime());
            // SHA-256 ascending order among prefix-a ... prefix-e is b, e, a, d, c.
            assertEquals(List.of("one-old", "prefix-a", "prefix-b", "prefix-e"), requested.stream().sorted().toList());
            assertFalse(credentialsSent.get());
            assertEquals(3, report.last24().count());
            assertEquals(3, report.today().requested());
            assertEquals(1, report.previous24().count());
            assertEquals(1, report.yesterdaySameHours().requested());
            assertNull(report.today().avgVideoSeconds());
            String json = Json.MAPPER.writeValueAsString(report);
            assertFalse(json.contains("prefix-") || json.contains(config.p0ApiKey));
            monitor.get(config, true, false);
            assertSame(report, monitor.execution(config, END));
            assertEquals(4, requested.size());
            config.p0ApiKey = "changed";
            assertThrows(IllegalStateException.class, () -> monitor.execution(config, END));
        }
    }

    @Test void rejectsNonOfficialSourcesAndUnsafeSegmentsBeforeSendingAnything() throws Exception {
        try (var production = new BerniniExecutionSample()) {
            assertNull(production.selection(config));
            assertThrows(IllegalStateException.class, () -> production.get(config, END, CLOCK));
        }
        try (var local = sample(Duration.ofSeconds(5))) {
            publish(local, "..", "a?b", "%2F", "x/y", "#frag", "https://example.org");
            var report = assertInstanceOf(BerniniExecutionSample.Report.class, local.get(config, END, CLOCK));
            assertEquals(0, report.last24().requested());
            assertNull(report.last24().avgElapsedSeconds());
            assertTrue(requested.isEmpty());
        }
    }

    @Test void countsOnlySuccessfulMatchesAndDoesNotFollowRedirects() throws Exception {
        customize = (id, root) -> {
            ObjectNode task = (ObjectNode) root.path("data");
            ObjectNode meta = (ObjectNode) task.path("data").path("execution_meta");
            switch (id) {
                case "wrong-id" -> task.put("task_id", "other");
                case "wrong-workflow" -> task.put("workflow_name", "other");
                case "failure" -> root.put("success", false);
                case "string-flag" -> root.put("success", "true");
                case "too-long" -> meta.put("total_execution_time", 600.001);
                case "zero" -> meta.put("total_execution_time", 0);
                case "ok" -> meta.put("total_execution_time", 300.75);
            }
        };
        try (var sample = sample(Duration.ofSeconds(5))) {
            publish(sample, "wrong-id", "wrong-workflow", "failure", "string-flag", "too-long", "zero", "redirect", "bad-json", "ok");
            var report = assertInstanceOf(BerniniExecutionSample.Report.class, sample.get(config, END, CLOCK));
            assertEquals(9, report.today().requested());
            assertEquals(1, report.today().count());
            assertEquals(300.75, report.today().avgExecutionSeconds());
            assertEquals(299.25, report.today().avgOtherSeconds());
            assertFalse(requested.contains("must-not-follow"));
            assertNull(report.previous24().avgExecutionSeconds());
            assertNull(report.today().avgBeforeSeconds());
            assertEquals(0, report.today().phaseCount());
            assertNull(report.today().avgPreScheduleSeconds());
            assertNull(report.today().avgSchedulingSeconds());
            assertEquals(0, report.today().scheduleCount());
        }
    }

    @Test void scheduleNeedsBothOrderedTimestampsInsideThePreExecutionInterval() throws Exception {
        customize = (id, root) -> {
            ObjectNode data = (ObjectNode) root.path("data").path("data");
            long base = CREATED.getEpochSecond();
            ((ObjectNode) data.path("execution_meta")).put("start_time", base + 100).put("end_time", base + 500);
            if (id.equals("missing")) return;
            double start = switch (id) {
                case "early" -> -2;
                case "too-early" -> -2.5;
                case "reversed" -> 90;
                default -> 60;
            };
            double end = switch (id) {
                case "early" -> 0;
                case "too-late" -> 102.5;
                case "valid" -> 102;
                default -> 80;
            };
            data.putObject("scheduler_meta").put("scheduler_start", base + start).put("scheduler_end", base + end);
        };
        try (var sample = sample(Duration.ofSeconds(5))) {
            publish(sample, "valid", "early", "too-early", "too-late", "reversed", "missing");
            var report = assertInstanceOf(BerniniExecutionSample.Report.class, sample.get(config, END, CLOCK));
            var group = report.today();
            assertEquals(6, group.phaseCount());
            assertEquals(2, group.scheduleCount());
            assertEquals(30.0, group.avgPreScheduleSeconds());
            assertEquals(22.0, group.avgSchedulingSeconds());
        }
    }

    @Test void separatesPhaseVideoAndRetryDenominatorsAndRejectsInconsistentClocks() throws Exception {
        customize = (id, root) -> {
            ObjectNode data = (ObjectNode) root.path("data").path("data");
            ObjectNode meta = (ObjectNode) data.path("execution_meta");
            double start = switch (id) {
                case "early" -> -1;
                case "late" -> 202;
                case "too-early" -> -3;
                case "too-late" -> 203;
                default -> 50;
            };
            meta.put("start_time", CREATED.getEpochSecond() + start)
                    .put("end_time", CREATED.getEpochSecond() + start + (id.equals("wrong-span") ? 403 : 400));
            if (id.equals("valid")) data.putObject("scheduler_meta").put("retry_count", 2);
            if (id.equals("early")) data.putObject("scheduler_meta").put("retry_count", 0);
            if (id.equals("late")) data.putObject("scheduler_meta").put("retry_count", -1);
            var outputs = data.putObject("media_meta").putArray("outputs");
            outputs.addObject().putObject("metadata").put("duration_seconds", id.equals("valid") ? 12.5 : 0);
            if (id.equals("early")) {
                outputs.removeAll();
                outputs.addObject().putObject("metadata").put("duration_seconds", 60);
                outputs.addObject().putObject("metadata").put("duration_seconds", 10);
            }
        };
        try (var sample = sample(Duration.ofSeconds(5))) {
            publish(sample, "valid", "early", "late", "too-early", "too-late", "wrong-span");
            var report = assertInstanceOf(BerniniExecutionSample.Report.class, sample.get(config, END, CLOCK));
            var group = report.today();
            assertEquals(6, group.count());
            assertEquals(3, group.phaseCount());
            assertEquals(84.0, group.avgBeforeSeconds());
            assertEquals(117.0, group.avgAfterSeconds());
            assertEquals(200.0, group.avgOtherSeconds());
            assertEquals(1, group.retryCount());
            assertEquals(2, group.retryKnownCount());
            assertEquals(1, group.videoCount());
            assertEquals(12.5, group.avgVideoSeconds());
        }
    }

    @Test void progressIsBoundedToThreeWorkersAndTheNextPollJoinsTheJob() throws Exception {
        gate = new CountDownLatch(1);
        try (var sample = sample(Duration.ofSeconds(8))) {
            publish(sample, "one", "two", "three", "four");
            var pending = assertInstanceOf(BerniniExecutionSample.Progress.class, sample.get(config, END, CLOCK));
            assertEquals(new BerniniExecutionSample.Progress(true, 0, 4), pending);
            assertEquals(3, requested.size());
            gate.countDown();
            var done = assertInstanceOf(BerniniExecutionSample.Report.class, sample.get(config, END, CLOCK));
            assertEquals(4, done.last24().count());
            assertEquals(4, requested.size());
        }
    }

    @Test void deadlineLeavesUnmatchedCandidatesOutOfTheMeans() throws Exception {
        gate = new CountDownLatch(1);
        try (var sample = sample(Duration.ofMillis(150))) {
            publish(sample, "slow");
            var report = assertInstanceOf(BerniniExecutionSample.Report.class, sample.get(config, END, CLOCK));
            assertEquals(1, report.today().requested());
            assertEquals(0, report.today().count());
            assertNull(report.today().avgOtherSeconds());
            assertNull(report.today().avgAfterSeconds());
        }
    }
}
