package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class WorkerHourlyPendingTest {
    private static final Instant BOUNDARY = Instant.parse("2026-12-09T21:00:00Z");
    private static final String UUID = "d066b38c-8d85-43da-93eb-a227ace89101";
    private static final String TOKEN = "123456:HOURLY_PENDING_BOT";

    @TempDir Path directory;
    private HttpServer server;
    private URI base;
    private volatile boolean pendingUnavailable;
    private volatile boolean includeMorePendingTypes;
    private final List<String> p0Queries = new CopyOnWriteArrayList<>();
    private final List<JsonNode> messages = new CopyOnWriteArrayList<>();

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/p0", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            p0Queries.add(query);
            int status = Integer.parseInt(parameter(query, "status"));
            if (status == 0 && pendingUnavailable) {
                reply(exchange, 400, Map.of("error", "RAW_UPSTREAM_FAILURE"));
                return;
            }
            LocalDateTime start = LocalDateTime.parse(parameter(query, "start_time"));
            String created = (status == 0 ? start : start.plusMinutes(15)).toInstant(ZoneOffset.UTC).toString();
            var row = Map.of("uuid", UUID, "status", status, "created_at", created,
                    "task_type", "generate_subtitle_render", "workflow_name", "字幕渲染", "prompt", "PRIVATE_TASK_TEXT");
            var rows = includeMorePendingTypes && status == 0 ? List.of(row, Map.of(
                    "uuid", "adbcd533-7670-441a-9a45-4e33c88f848c", "status", status, "created_at", created,
                    "task_type", "video_remove_watermark_bernini")) : List.of(row);
            reply(exchange, 200, Map.of("data", Map.of("list", rows, "total", rows.size())));
        });
        server.createContext("/bot", exchange -> {
            messages.add(Json.MAPPER.readTree(exchange.getRequestBody()));
            reply(exchange, 200, Map.of("ok", true, "result", Map.of("message_id", 1)));
        });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach void stop() { server.stop(0); }

    @Test void sameRecipientCanReceiveBothReportsAndPendingDoesNotSendOnRestart() throws Exception {
        try (WorkerService worker = worker()) {
            configure(worker, true, true);
            worker.hourlyErrorTick(BOUNDARY.minusSeconds(1800));
            worker.hourlyPendingTick(BOUNDARY.minusSeconds(1800));
            worker.hourlyPendingTick(BOUNDARY.minusSeconds(1));
            assertTrue(p0Queries.isEmpty());
            assertTrue(messages.isEmpty());

            worker.hourlyErrorTick(BOUNDARY);
            worker.hourlyPendingTick(BOUNDARY);
            worker.hourlyPendingTick(BOUNDARY.plusSeconds(90));
        }
        assertEquals(2, p0Queries.size());
        assertEquals("-1", parameter(p0Queries.getFirst(), "status"));
        assertEquals("2026-12-09T20:00:00.000000", parameter(p0Queries.getFirst(), "start_time"));
        assertEquals("2026-12-09T20:59:59.999999", parameter(p0Queries.getFirst(), "end_time"));
        assertEquals("0", parameter(p0Queries.getLast(), "status"));
        assertEquals("2026-12-09T16:00:00.000000", parameter(p0Queries.getLast(), "start_time"));
        assertEquals("2026-12-09T21:00:00.000000", parameter(p0Queries.getLast(), "end_time"));
        assertEquals(2, messages.size());
        assertEquals("-100111", messages.getLast().path("chat_id").asText());
        assertEquals("HTML", messages.getLast().path("parse_mode").asText());
        assertTrue(text(0).contains("失败总数: 1"), text(0));
        assertTrue(text(1).contains("Pending 总数: 1"), text(1));
        assertTrue(text(1).contains("generate_subtitle_render: 1"), text(1));
        assertFalse(text(1).contains(UUID) || text(1).contains("PRIVATE_TASK_TEXT"), text(1));

        JsonNode pending = ledger("hourly-pending-deliveries.json");
        assertEquals(BOUNDARY.getEpochSecond(), pending.path("windowEnd").asLong());
        assertEquals(pending, ledger("hourly-error-deliveries.json"));
        assertFalse(Files.exists(directory.resolve("deliveries.json")));

        try (WorkerService restarted = worker()) {
            restarted.hourlyPendingTick(BOUNDARY.plusSeconds(120));
            assertEquals(2, messages.size());
            assertEquals(2, p0Queries.size());
            restarted.hourlyPendingTick(BOUNDARY.plusSeconds(3600));
        }
        assertEquals(3, messages.size());
        assertEquals("0", parameter(p0Queries.getLast(), "status"));
        assertEquals("2026-12-09T16:00:00.000000", parameter(p0Queries.getLast(), "start_time"));
        assertEquals("2026-12-09T22:00:00.000000", parameter(p0Queries.getLast(), "end_time"));
    }

    @Test void beijingMidnightStartsANewPendingDay() throws Exception {
        Instant midnight = Instant.parse("2026-12-10T16:00:00Z");
        try (WorkerService worker = worker()) {
            configure(worker, false, true);
            worker.hourlyPendingTick(midnight.minusSeconds(90));
            worker.hourlyPendingTick(midnight);
        }
        assertEquals(1, p0Queries.size());
        String query = p0Queries.getFirst();
        assertEquals("2026-12-10T16:00:00.000000", parameter(query, "start_time"));
        assertEquals("2026-12-10T16:00:00.000000", parameter(query, "end_time"));
        assertEquals(1, messages.size());
        assertTrue(text(0).contains("2026-12-11 00:00:00"));
    }

    @Test void enablingMidHourAndTogglingBetweenPendingRetriesDoNotTriggerCatchUp() throws Exception {
        try (WorkerService worker = worker()) {
            configure(worker, false, false);
            worker.hourlyPendingTick(BOUNDARY.minusSeconds(1800));
            worker.hourlyPendingTick(BOUNDARY);
            configure(worker, false, true);
            worker.hourlyPendingTick(BOUNDARY.plusSeconds(1800));
            assertTrue(p0Queries.isEmpty());

            Instant nextBoundary = BOUNDARY.plusSeconds(3600);
            pendingUnavailable = true;
            worker.hourlyPendingTick(nextBoundary);
            assertEquals(1, p0Queries.size());
            configure(worker, false, false);
            configure(worker, false, true);
            pendingUnavailable = false;
            worker.hourlyPendingTick(nextBoundary.plusSeconds(300));
            assertEquals(1, p0Queries.size());
            assertTrue(messages.isEmpty());

            worker.hourlyPendingTick(nextBoundary.plusSeconds(3600));
            assertEquals(2, p0Queries.size());
            assertEquals(1, messages.size());
            assertTrue(text(0).contains("Pending 总数: 1"));
        }
        assertFalse(Files.exists(directory.resolve("hourly-error-deliveries.json")));
    }

    @Test void pendingPreviewAndTrialSendAreIndependentOfAutomaticDeliveryAndErrorPreviews() throws Exception {
        try (WorkerService worker = worker()) {
            configure(worker, false, false);
            includeMorePendingTypes = true;
            JsonNode empty = Json.MAPPER.createObjectNode();
            Instant before = Instant.now();
            var pending = worker.previewHourlyPending(empty);
            Instant after = Instant.now();
            var errors = worker.previewHourlyErrors(empty);
            assertEquals(2L, pending.get("pendingCount"));
            assertEquals(Map.of("generate_subtitle_render", 1L, "video_remove_watermark_bernini", 1L),
                    pending.get("byTaskType"));
            OffsetDateTime asOf = OffsetDateTime.parse(pending.get("asOf").toString());
            assertEquals(ZoneOffset.ofHours(8), asOf.getOffset());
            assertFalse(asOf.toInstant().isBefore(before) || asOf.toInstant().isAfter(after));
            assertFalse(pending.containsKey("windowStart") || pending.containsKey("windowEnd"));
            assertTrue(errors.containsKey("windowStart") && errors.containsKey("windowEnd"));
            assertThrows(IllegalArgumentException.class,
                    () -> worker.previewHourlyPending(Json.MAPPER.valueToTree(Map.of("includeAi", true))));

            JsonNode targets = Json.MAPPER.valueToTree(worker.hourlyErrorTargets());
            String target = targets.path("targets").get(0).path("id").asText();
            JsonNode pendingTrial = Json.MAPPER.valueToTree(Map.of("previewId", pending.get("id"), "targetId", target));
            JsonNode errorTrial = Json.MAPPER.valueToTree(Map.of("previewId", errors.get("id"), "targetId", target));
            assertThrows(IllegalStateException.class, () -> worker.sendHourlyErrorTest(pendingTrial));
            assertThrows(IllegalStateException.class, () -> worker.sendHourlyPendingTest(errorTrial));
            assertTrue(messages.isEmpty());

            worker.sendHourlyPendingTest(pendingTrial);
            assertThrows(IllegalStateException.class, () -> worker.sendHourlyPendingTest(pendingTrial));
            assertEquals(1, messages.size());
            assertTrue(text(0).startsWith("<b>【小时 Pending · 试发】</b>"));
            assertTrue(text(0).contains("Pending 总数: 2"));
            assertTrue(text(0).contains("video_remove_watermark_bernini: 1"));
            assertFalse(worker.configs.snapshot().hourlyPendingEnabled);
        }
        assertFalse(Files.exists(directory.resolve("hourly-pending-deliveries.json")));
        assertFalse(Files.exists(directory.resolve("hourly-error-deliveries.json")));
    }

    private WorkerService worker() throws IOException {
        return TestWorkers.create(directory, new TelegramClient(base));
    }

    private void configure(WorkerService worker, boolean errors, boolean pending) throws IOException {
        worker.configs.update(Json.MAPPER.valueToTree(Map.of(
                "p0Endpoint", base.resolve("/p0").toString(), "timezone", "UTC", "llmEnabled", false,
                "hourlyErrorEnabled", errors, "hourlyPendingEnabled", pending,
                "telegramBots", List.of(Map.of("id", "pending-bot", "name", "Pending 测试机器人",
                        "token", TOKEN, "chatId", "-100111", "autoDiscover", false)))));
    }

    private JsonNode ledger(String name) throws IOException {
        return Json.MAPPER.readTree(Files.readAllBytes(directory.resolve(name)));
    }

    private String text(int index) { return messages.get(index).path("text").asText(); }

    private static String parameter(String query, String key) {
        return Arrays.stream(query.split("&")).filter(part -> part.startsWith(key + "="))
                .map(part -> part.substring(key.length() + 1)).findFirst().orElseThrow();
    }

    private static void reply(HttpExchange exchange, int code, Object payload) throws IOException {
        byte[] bytes = Json.MAPPER.writeValueAsBytes(payload);
        exchange.sendResponseHeaders(code, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }
}
