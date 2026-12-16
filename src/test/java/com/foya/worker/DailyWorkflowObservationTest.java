package com.foya.worker;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DailyWorkflowObservationTest {
    @TempDir Path directory;

    @Test void unknownStatusOnLaterPageRechecksOnlySuccessTotalsForThatHour() throws Exception {
        AtomicInteger filtered = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/tasks", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            String json;
            if (!query.contains("start_time=2025-01-02T08")) json = "{\"total\":0,\"tasks\":[]}";
            else if (query.contains("status=2")) {
                filtered.incrementAndGet();
                json = """
                        {"total":1,"tasks":[{"created_at":"2025-01-02T08:01:00","task_type":"img","fee":"1.25"}]}
                        """;
            } else if (query.contains("page=1&")) {
                json = """
                        {"total":4,"tasks":[
                          {"created_at":"2025-01-02T08:01:00","task_type":"img","workflow_name":"old","taskStatus":"2","fee":"99"},
                          {"created_at":"2025-01-02T08:02:00","task_type":"img","workflow_name":"new","task_status":0}]}
                        """;
            } else {
                json = """
                        {"total":4,"tasks":[
                          {"created_at":"2025-01-02T08:03:00","task_type":"audio","workflow_name":"other","fee":"99"},
                          {"created_at":"2025-01-02T08:04:00","task_type":"video","workflow_name":"conflict","status":2,"task_status":-1}]}
                        """;
            }
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        upstream.start();
        try {
            var config = new AppConfig();
            config.p0Endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/tasks";
            config.p0MaxAttempts = 1;
            var store = new LocalTestDailyCacheStore(directory);
            var day = new StatsService(store).pullDay(config, LocalDate.of(2025, 1, 2), false, null);
            assertEquals(1, filtered.get());
            assertEquals(26, day.requestCount);
            assertEquals(1, day.totalCount);
            assertEquals("1.25", day.totalFee.toPlainString());
            assertEquals(0, day.missingFeeCount);
            assertTrue(day.feeWarnings.isEmpty());
            assertEquals(Map.of("img", "new", "audio", "other", "video", "conflict"), new TaskWorkflows(store).read(config).names());
        } finally { upstream.stop(0); }
    }

    @Test
    void latestRawNameUsesCreationTimeAcrossChannelsAndHonorsDailyFilters() throws Exception {
        // Every hourly request sees the same out-of-order records, including adjacent-day data.
        byte[] body = """
                {"has_more":false,"tasks":[
                  {"uuid":"private-id","created_at":"2025-01-02T10:00:00.000001","task_type":"img","workflow_name":"a-new","hash_key":"a"},
                  {"uuid":"private-id","created_at":"2025-01-02T10:55:00","task_type":"img","workflow_name":"duplicate"},
                  {"created_at":"2025-01-02T10:00:00","task_type":"img","workflow_name":"z-old","hash_key":"z"},
                  {"created_at":"2025-01-02T09:59:59","task_type":"img","workflow_name":"previous-hour"},
                  {"created_at":"2025-01-02T11:00:00","task_type":"img","workflow_name":"  "},
                  {"created_at":"2025-01-02T11:30:00","task_type":"   ","workflow_name":"untyped"},
                  {"created_at":"2025-01-02T12:00:00","task_type":"unnamed"},
                  {"created_at":"2025-01-02T13:00:00","taskType":"video","workflow":{"name":"z-tie"}},
                  {"created_at":"2025-01-02T13:00:00","task_type":"video","workflowName":"a-tie"},
                  {"created_at":"2025-01-03T00:00:00","task_type":"img","workflow_name":"next-day"}
                ]}
                """.getBytes(StandardCharsets.UTF_8);
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/api/tasks/list", exchange -> {
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        AppConfig config = new AppConfig();
        config.p0Endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/api/tasks/list";
        config.p0MaxAttempts = 1;
        config.timezone = "Asia/Shanghai";
        config.workflowNames = Map.of("img", "manual", "unnamed", "manual");
        LocalDate date = LocalDate.of(2025, 1, 2);
        var stats = new StatsService(new LocalTestDailyCacheStore(directory));
        Map<String, DailyStats.WorkflowObservation> expected = Map.of(
                "img", new DailyStats.WorkflowObservation("a-new", "2025-01-02T02:00:00.000001Z"),
                "video", new DailyStats.WorkflowObservation("z-tie", "2025-01-02T05:00:00Z"));
        upstream.start();
        try {
            DailyStats day = stats.pullDay(config, date, false, null);
            assertEquals(8, day.totalCount);
            assertEquals(29, day.requestCount, "only the five hours with in-range statusless rows require a filtered read");
            assertEquals(expected, day.latestWorkflows);
        } finally {
            upstream.stop(0);
        }

        assertEquals(expected, stats.cachedDays(config, date, 1).getFirst().latestWorkflows);
        Path file = directory.resolve("cache").resolve(date + ".json");
        String json = Files.readString(file);
        assertFalse(json.contains("private-id"));
        ObjectNode old = (ObjectNode) Json.MAPPER.readTree(json);
        old.remove("latestWorkflows");
        FilesSupport.writeJson(file, old);
        DailyStats cached = stats.cachedDays(config, date, 1).getFirst();
        assertTrue(cached.latestWorkflows.isEmpty());
        assertEquals(8, cached.totalCount);
    }
}
