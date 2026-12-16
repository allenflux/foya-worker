package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class BerniniMonitorTest {
    private static final Map<String,Object> EMPTY = Map.of("total_count", 0, "tasks", List.of());
    private final AppConfig config = new AppConfig();
    private final List<Map<String,String>> requests = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-14T04:38:00Z"));
    private final Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now.get(), zone); }
        @Override public Instant instant() { return now.get(); }
    };
    private final BerniniMonitor monitor = new BerniniMonitor(new TaskQueryService(), clock);
    private HttpServer upstream;

    private void serve(Function<Map<String,String>, Map<String,Object>> reply) throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(executor);
        upstream.createContext("/api/tasks/list", exchange -> {
            try (exchange) {
                Map<String,String> query = new HashMap<>();
                for (String field : exchange.getRequestURI().getRawQuery().split("&")) {
                    String[] pair = field.split("=", 2);
                    query.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
                }
                query.put("canary", exchange.getRequestHeaders().getFirst("canary"));
                requests.add(query);
                byte[] bytes = Json.MAPPER.writeValueAsBytes(reply.apply(query));
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        config.timezone = "UTC";
        config.p0Endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/api/tasks/list";
    }

    @AfterEach void close() {
        monitor.close();
        if (upstream != null) upstream.stop(0);
        executor.shutdownNow();
    }

    private ObjectNode row(String id, String created, String updated) {
        return Json.MAPPER.createObjectNode().put("status", 2).put("uuid", id).put("task_id", "shared-business-id")
                .put("task_type", BerniniMonitor.TASK_TYPE).put("workflow_name", BerniniMonitor.WORKFLOW)
                .put("created_at", created).put("updated_at", updated).put("video_url", "private-video");
    }

    @Test void aggregatesByCompletionAcrossBoundariesWithExactNameDeduplicationAndPagination() throws Exception {
        config.workflowNames.put(BerniniMonitor.TASK_TYPE, BerniniMonitor.WORKFLOW);
        serve(q -> {
            if (q.get("start_time").equals("2026-12-07T00:00:00.000000")) {
                String created = "2026-12-07T03:20:00";
                ObjectNode first = row("uuid-a", created, "2026-12-07T04:00:00");
                ObjectNode unnamed = row("uuid-b", created, "2026-12-07T04:15:00");
                unnamed.remove("workflow_name");
                if (q.get("page").equals("1")) return Map.of("total_count", 7, "page_size", 4, "tasks", List.of(
                        first, first, unnamed, row("uuid-c", created, "2026-12-07T03:59:59.999999")));
                return Map.of("total_count", 7, "page_size", 4, "tasks", List.of(
                        row("uuid-d", created, "2026-12-07T07:30:00").put("completed_at", "2026-12-07T13:30:00+08:00"),
                        row("uuid-e", created, null).put("finished_at", "2026-12-07T05:45:00Z"),
                        row("uuid-f", created, "2026-12-07T04:30:00").put("workflow_name", BerniniMonitor.WORKFLOW + "-old")));
            }
            if (q.get("start_time").equals("2026-12-14T00:00:00.000000")) return Map.of("total_count", 2, "tasks", List.of(
                    row("uuid-g", "2026-12-14T03:00:00", "2026-12-14T03:59:59.999999"),
                    row("uuid-h", "2026-12-14T03:00:00", "2026-12-14T04:00:00")));
            return EMPTY;
        });
        var result = assertInstanceOf(BerniniMonitor.Report.class, monitor.get(config, false, false));
        assertEquals("Asia/Shanghai", result.timezone());
        assertEquals("2026-12-07T12:00:00+08:00", result.startTime());
        assertEquals("2026-12-14T12:00:00+08:00", result.endTime());
        assertEquals("2026-12-14T12:38:00+08:00", result.queriedAt());
        assertEquals(168, result.hours().size());
        assertEquals(4, result.total());
        assertEquals(2, result.updatedAtCount());
        assertEquals(0, result.invalidTimeCount());
        assertEquals(1, result.hours().getFirst().count());
        assertEquals(2, result.hours().get(1).count());
        assertEquals(0, result.hours().get(3).count());
        var last = new BerniniMonitor.DurationStats(1, 3599.999999, 3599.999999, 3599.999999, 1);
        assertEquals(new BerniniMonitor.Hour("2026-12-14T11:00:00+08:00", 1, last, 2, 0), result.hours().getLast());
        assertEquals(2, result.hours().stream().mapToInt(BerniniMonitor.Hour::createdCount).sum());
        assertEquals(last, result.today());
        assertEquals(new BerniniMonitor.DurationStats(0, null, null, null, 0), result.hours().get(3).duration());
        assertEquals(new BerniniMonitor.DurationStats(4, 5624.99999975, 5699.9999995, 8700.0, 4), result.week());
        assertEquals(new BerniniMonitor.DurationStats(3, 6300.0, 7800.0, 8700.0, 3), result.days().getFirst().duration());
        assertTrue(result.hours().stream().allMatch(h -> h.duration().count() == h.count()));
        String json = Json.MAPPER.writeValueAsString(result);
        assertFalse(json.contains("uuid-") || json.contains("shared-business-id") || json.contains("private-video"));
        assertEquals(55, requests.size());
        assertEquals(54, requests.stream().map(q -> q.get("start_time")).distinct().count());
        assertTrue(requests.stream().anyMatch(q -> "2026-12-05T04:00:00.000000".equals(q.get("start_time"))));
        assertTrue(requests.stream().anyMatch(q -> "2026-12-14T03:59:59.999999".equals(q.get("end_time"))));
        assertTrue(requests.stream().allMatch(q -> !q.containsKey("status") && "true".equals(q.get("canary"))
                && "video_remove_watermark_bernini".equals(q.get("task_type"))));
    }

    @Test void incomingAndCurrentFailuresUseCreationHoursAcrossAllStatusesAndPages() throws Exception {
        serve(q -> {
            if (q.get("start_time").equals("2026-12-07T00:00:00.000000")) return Map.of("total_count", 1, "tasks",
                    List.of(row("old-failure", "2026-12-07T03:59:59.999999", null).put("status", -1)));
            if (!q.get("start_time").equals("2026-12-07T04:00:00.000000")) return EMPTY;
            String created = "2026-12-07T04:00:00";
            var failed = row("failure", created, null).put("status", "-1");
            if ("1".equals(q.get("page"))) return Map.of("total_count", 7, "page_size", 4, "tasks", List.of(
                    failed, row("pending", created, "not-a-time").put("status", 0),
                    row("old", created, null).put("status", 1), row("adding-watermark", created, null).put("status", 3)));
            return Map.of("total_count", 7, "page_size", 4, "tasks", List.of(
                    failed, row("success", created, "2026-12-07T05:15:00"),
                    row("other", created, null).put("status", -1).put("workflow_name", "different")));
        });
        var report = assertInstanceOf(BerniniMonitor.Report.class, monitor.get(config, false, false));
        assertEquals(5, report.hours().getFirst().createdCount());
        assertEquals(1, report.hours().getFirst().failedCount());
        assertEquals(5, report.hours().stream().mapToInt(BerniniMonitor.Hour::createdCount).sum());
        assertEquals(1, report.hours().stream().mapToInt(BerniniMonitor.Hour::failedCount).sum());
        assertEquals(0, report.hours().getFirst().count());
        assertEquals(1, report.hours().get(1).count());
        assertEquals(new BerniniMonitor.DurationStats(1, 4500.0, 4500.0, 4500.0, 1), report.week());
        assertEquals(0, report.invalidTimeCount());
    }

    @Test void excludesAndCountsOnlyDistinctInWindowCreationsWithReversedTimes() throws Exception {
        String stale = "2026-10-22T07:00:00";
        serve(q -> switch (q.get("start_time")) {
            case "2026-12-07T00:00:00.000000" -> Map.of("total_count", 1, "tasks", List.of(
                    row("lookback", "2026-12-07T03:59:59.999999", stale)));
            case "2026-12-07T04:00:00.000000" -> Map.of("total_count", 1, "tasks", List.of(
                    row("at-start", "2026-12-07T04:00:00", stale)));
            case "2026-12-11T08:00:00.000000" -> Map.of("total_count", 4, "tasks", List.of(
                    row("repeated", "2026-12-11T09:15:00", stale),
                    row("repeated", "2026-12-11T09:15:00", stale),
                    row("reversed", "2026-12-11T09:30:00", "2026-12-11T09:00:00"),
                    row("valid", "2026-12-11T09:45:00", "2026-12-11T09:45:00")));
            default -> EMPTY;
        });
        var report = assertInstanceOf(BerniniMonitor.Report.class, monitor.get(config, false, false));
        assertEquals(3, report.invalidTimeCount());
        assertEquals(1, report.total());
        assertEquals(1, report.updatedAtCount());
        assertEquals(1, report.hours().get(4 * 24 + 5).count());
        assertEquals(4, report.hours().stream().mapToInt(BerniniMonitor.Hour::createdCount).sum());
        assertEquals(0, report.hours().stream().mapToInt(BerniniMonitor.Hour::failedCount).sum());
        assertEquals(new BerniniMonitor.DurationStats(1, 0.0, 0.0, 0.0, 0), report.week());
    }

    @Test void poolsIndividualTasksForDailyAndRollingDurationsWithNearestRankP95() throws Exception {
        serve(q -> {
            List<ObjectNode> rows = new ArrayList<>();
            switch (q.get("start_time")) {
                case "2026-12-12T08:00:00.000000" -> rows.add(row("a", "2026-12-12T08:00:00", "2026-12-12T08:02:00"));
                case "2026-12-12T16:00:00.000000" -> rows.add(row("b", "2026-12-12T16:00:00", "2026-12-12T16:03:00"));
                case "2026-12-13T00:00:00.000000" -> rows.add(row("c", "2026-12-13T03:00:00", "2026-12-13T03:30:00"));
                case "2026-12-13T04:00:00.000000" -> rows.add(row("d", "2026-12-13T04:00:00", "2026-12-13T04:30:00.000001"));
                case "2026-12-13T12:00:00.000000" -> rows.add(row("e", "2026-12-13T15:00:00", "2026-12-13T16:00:00"));
                case "2026-12-14T00:00:00.000000" -> {
                    for (int i = 1; i <= 19; i++)
                        rows.add(row("f" + i, "2026-12-14T00:00:00", "2026-12-14T00:00:%02d".formatted(i)));
                }
            }
            return Map.of("total_count", rows.size(), "tasks", rows);
        });
        var report = assertInstanceOf(BerniniMonitor.Report.class, monitor.get(config, false, false));
        assertEquals(8, report.days().size());
        assertEquals("2026-12-07", report.days().getFirst().date());
        assertEquals("2026-12-14", report.days().getLast().date());
        assertEquals(24, report.week().count());
        assertEquals(24, report.days().stream().mapToInt(d -> d.duration().count()).sum());
        assertEquals(new BerniniMonitor.DurationStats(20, 189.5, 10.5, 19.0, 1), report.today());
        assertEquals(new BerniniMonitor.DurationStats(2, 990.0, 990.0, 1800.0, 0), report.yesterdaySameHours());
        assertEquals(new BerniniMonitor.DurationStats(3, 700.0, 180.0, 1800.0, 0), report.previous24());
        assertEquals(21, report.last24().count());
        assertEquals(5590.000001 / 21, report.last24().avgSeconds(), 1e-9);
        assertEquals(11.0, report.last24().p50Seconds());
        assertEquals(1800.000001, report.last24().p95Seconds());
        assertEquals(2, report.last24().over30mCount());
    }

    @Test void midnightUsesTheTwoFullDaysThatJustEnded() throws Exception {
        now.set(Instant.parse("2026-12-14T16:17:00Z"));
        serve(q -> switch (q.get("start_time")) {
            case "2026-12-13T00:00:00.000000" -> Map.of("total_count", 1, "tasks", List.of(
                    row("first", "2026-12-13T00:00:00", "2026-12-13T00:10:00")));
            case "2026-12-13T16:00:00.000000" -> Map.of("total_count", 1, "tasks", List.of(
                    row("second", "2026-12-13T16:00:00", "2026-12-13T16:15:00")));
            default -> EMPTY;
        });
        var report = assertInstanceOf(BerniniMonitor.Report.class, monitor.get(config, false, false));
        assertEquals(7, report.days().size());
        assertEquals("2026-12-08", report.days().getFirst().date());
        assertEquals("2026-12-14", report.days().getLast().date());
        assertEquals(900.0, report.today().avgSeconds());
        assertEquals(600.0, report.yesterdaySameHours().avgSeconds());
        assertEquals(report.last24(), report.today());
        assertEquals(report.previous24(), report.yesterdaySameHours());
    }

    @Test void completedReportIsReusedOnlyForTheSameSourceAndHourUnlessRefreshed() throws Exception {
        serve(q -> EMPTY);
        var report = assertInstanceOf(BerniniMonitor.Report.class, monitor.get(config, false, false));
        JsonNode empty = Json.MAPPER.valueToTree(report.week());
        assertTrue(empty.path("avgSeconds").isNull() && empty.path("p50Seconds").isNull() && empty.path("p95Seconds").isNull());
        assertEquals(0, empty.path("count").asInt(-1));
        assertEquals(0, empty.path("over30mCount").asInt(-1));
        assertSame(report, monitor.get(config, false, true));
        assertEquals(54, requests.size());
        assertNotSame(report, monitor.get(config, true, false));
        assertEquals(108, requests.size());
        now.set(Instant.parse("2026-12-14T05:00:00Z"));
        var next = assertInstanceOf(BerniniMonitor.Report.class, monitor.get(config, false, false));
        assertEquals("2026-12-14T13:00:00+08:00", next.endTime());
        config.p0ApiKey = "new-source";
        assertNotSame(next, monitor.get(config, false, false));
        assertEquals(216, requests.size());
    }

    @Test void rejectsMissingCompletionRepeatedPagesAndTruncatedReads() throws Exception {
        var scenario = new AtomicReference<>("missing");
        serve(q -> {
            ObjectNode row = row("uuid-a", q.get("start_time"), q.get("end_time"));
            return switch (scenario.get()) {
                case "missing" -> Map.of("tasks", List.of(row.putNull("updated_at")), "total_count", 1);
                case "missing-status" -> Map.of("tasks", List.of(row.without("status")), "total_count", 1);
                case "short" -> Map.of("tasks", List.of(row), "total_count", 2, "has_more", false);
                default -> Map.of("tasks", List.of(row), "total_count", 2);
            };
        });
        assertTrue(assertThrows(IOException.class, () -> monitor.get(config, false, false)).getMessage().contains("完成时间"));
        scenario.set("missing-status");
        assertTrue(assertThrows(IOException.class, () -> monitor.get(config, false, false)).getMessage().contains("任务状态"));
        scenario.set("short");
        assertTrue(assertThrows(IOException.class, () -> monitor.get(config, false, false)).getMessage().contains("提前结束"));
        scenario.set("repeated");
        assertTrue(assertThrows(IOException.class, () -> monitor.get(config, false, false)).getMessage().contains("重复分页"));
    }

    @Test void pollingReturnsProgressAndSurfacesAnInterveningFailure(@TempDir Path directory) throws Exception {
        var release = new CountDownLatch(1);
        serve(q -> {
            try { release.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return Map.of("total_count", 1, "tasks", List.of());
        });
        try (WorkerService worker = TestWorkers.create(directory);
             WebServer web = new WebServer(worker, "127.0.0.1", 0);
             HttpClient client = HttpClient.newHttpClient()) {
            worker.configs.update(Json.MAPPER.valueToTree(Map.of("p0Endpoint", config.p0Endpoint)));
            web.start();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + "/api/bernini/hourly?poll=1"))
                    .timeout(Duration.ofSeconds(8)).GET().build();
            var pending = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(202, pending.statusCode());
            JsonNode body = Json.MAPPER.readTree(pending.body());
            assertTrue(body.path("pending").asBoolean());
            assertEquals(54, body.path("totalSlices").asInt());
            assertEquals(0, body.path("completedSlices").asInt());
            assertEquals(4, requests.size());
            release.countDown();
            var failed = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(502, failed.statusCode());
            assertTrue(failed.body().contains("总数非零"));
        } finally { release.countDown(); }
    }
}
