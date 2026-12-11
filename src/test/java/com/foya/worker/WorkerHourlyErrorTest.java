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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.*;

class WorkerHourlyErrorTest {
    private static final Instant HOUR_END = Instant.parse("2026-12-09T21:00:00Z");
    private static final String UUID = "f68af5b2-3654-41fe-b3d1-47e8c59ec059";
    private static final String TOKEN = "123456:HOURLY_PRIMARY_BOT";
    private static final String SECOND_TOKEN = "654321:HOURLY_SECONDARY_BOT";
    private static final String RAW_ERROR = "ConnectionError: connection refused RAW_TASK_DETAILS";

    @TempDir Path directory;
    private HttpServer server;
    private URI base;
    private volatile boolean p0Unavailable;
    private volatile boolean rejectFirstChat;
    private volatile boolean aiUnavailable;
    private volatile boolean sampleAnyHour;
    private volatile String reportError = RAW_ERROR;
    private final HttpClient client = HttpClient.newHttpClient();
    private final List<String> p0Queries = new CopyOnWriteArrayList<>();
    private final List<JsonNode> telegramMessages = new CopyOnWriteArrayList<>();
    private final List<JsonNode> aiRequests = new CopyOnWriteArrayList<>();

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/p0", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            p0Queries.add(query);
            if (p0Unavailable) {
                reply(exchange, 400, Map.of("error", "RAW_P0_RESPONSE"));
            } else {
                String start = Arrays.stream(query.split("&")).filter(param -> param.startsWith("start_time="))
                        .map(param -> param.substring("start_time=".length())).findFirst().orElseThrow();
                String createdAt = sampleAnyHour ? LocalDateTime.parse(start).plusMinutes(15).toInstant(ZoneOffset.UTC).toString()
                        : "2026-12-09T20:59:59.999999Z";
                List<Map<String, Object>> tasks = sampleAnyHour || start.equals("2026-12-09T20:00:00.000000")
                        ? List.of(Map.of("uuid", UUID, "status", -1, "created_at", createdAt,
                               "task_type", "generate_subtitle_render", "workflow_name", "字幕渲染",
                               "error", reportError, "error_code", "FAILED"))
                        : List.of();
                reply(exchange, 200, Map.of("data", Map.of("list", tasks, "total", tasks.size())));
            }
        });
        server.createContext("/bot", exchange -> {
            JsonNode body = Json.MAPPER.readTree(exchange.getRequestBody());
            telegramMessages.add(body);
            if (rejectFirstChat && body.path("chat_id").asText().equals("-100111")) {
                reply(exchange, 403, Map.of("ok", false, "error_code", 403));
            } else {
                reply(exchange, 200, Map.of("ok", true, "result", Map.of("message_id", 1)));
            }
        });
        server.createContext("/llm/chat/completions", exchange -> {
            aiRequests.add(Json.MAPPER.readTree(exchange.getRequestBody()));
            if (aiUnavailable) reply(exchange, 401, Map.of("error", "RAW_AI_RESPONSE"));
            else reply(exchange, 200, Map.of("choices", List.of(Map.of("message", Map.of("content", "先核对字幕渲染服务的监听端口。")))));
        });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach void stop() { server.stop(0); }

    @Test void sendsOneCompletedShanghaiWindowPerEnabledRecipientAndDeduplicatesAfterRestart() throws Exception {
        rejectFirstChat = true;
        try (WorkerService worker = worker()) {
            configure(worker, false, false, true);
            worker.hourlyErrorTick(HOUR_END.minusSeconds(1));
            assertTrue(p0Queries.isEmpty());
            configure(worker, true, false, true);
            worker.hourlyErrorTick(HOUR_END);
            worker.hourlyErrorTick(HOUR_END.plusSeconds(60));
        }
        assertEquals(1, p0Queries.size());
        assertTrue(p0Queries.getFirst().contains("status=-1"));
        assertTrue(p0Queries.getFirst().contains("end_time=2026-12-09T20:59:59.999999"));
        assertEquals(2, telegramMessages.size());
        assertTrue(telegramMessages.stream().allMatch(body -> body.path("parse_mode").asText().equals("HTML")));
        assertEquals("-100111", telegramMessages.getFirst().path("chat_id").asText());
        assertEquals("-100222", telegramMessages.getLast().path("chat_id").asText());
        assertEquals(17, telegramMessages.getLast().path("message_thread_id").asInt());
        String message = message(1);
        assertTrue(message.contains("2026-12-10 04:00 ~ 2026-12-10 05:00 (Shanghai)"), message);
        assertTrue(message.contains(UUID) && message.contains("字幕渲染") && message.contains("generate_subtitle_render"), message);
        assertTrue(message.contains("失败总数: 1 / 错误签名数: 1"), message);
        assertFalse(Files.exists(directory.resolve("deliveries.json")));
        JsonNode recipients = Json.MAPPER.readTree(Files.readAllBytes(directory.resolve("hourly-error-deliveries.json"))).path("recipients");
        assertEquals(2, recipients.size());
        for (JsonNode value : recipients) assertTrue(Set.of("sent", "needs_review").contains(value.asText()));

        rejectFirstChat = false;
        try (WorkerService restarted = worker()) {
            restarted.hourlyErrorTick(HOUR_END.plusSeconds(120));
            assertEquals(2, telegramMessages.size());
            assertEquals(1, p0Queries.size());
            restarted.hourlyErrorTick(HOUR_END.plusSeconds(3600));
        }
        assertEquals(2, p0Queries.size());
        assertEquals(4, telegramMessages.size());
        assertTrue(message(3).contains("失败总数: 0 / 错误签名数: 0"));
    }

    @Test void startupMidHourWaitsForTheUpcomingBoundary() throws Exception {
        Instant nextBoundary = HOUR_END.plus(1, ChronoUnit.HOURS);
        try (WorkerService worker = worker()) {
            configure(worker, true, false, false);
            worker.hourlyErrorTick(HOUR_END.plus(30, ChronoUnit.MINUTES));
            worker.hourlyErrorTick(nextBoundary.minusSeconds(1));
            assertTrue(p0Queries.isEmpty());
            assertTrue(telegramMessages.isEmpty());

            worker.hourlyErrorTick(nextBoundary.plusSeconds(2));
        }
        assertEquals(1, p0Queries.size());
        assertTrue(p0Queries.getFirst().contains("start_time=2026-12-09T21:00:00.000000"));
        assertTrue(p0Queries.getFirst().contains("end_time=2026-12-09T21:59:59.999999"));
        assertEquals(1, telegramMessages.size());
        assertTrue(message(0).contains("2026-12-10 05:00 ~ 2026-12-10 06:00 (Shanghai)"));
    }

    @Test void enablingHourlyDeliveryAfterTheBoundaryWaitsForTheNextHour() throws Exception {
        try (WorkerService worker = worker()) {
            configure(worker, false, false, false);
            worker.hourlyErrorTick(HOUR_END.minusSeconds(1));
            worker.hourlyErrorTick(HOUR_END);
            configure(worker, true, false, false);
            worker.hourlyErrorTick(HOUR_END.plusSeconds(5));
            worker.hourlyErrorTick(HOUR_END.plus(30, ChronoUnit.MINUTES));
            assertTrue(p0Queries.isEmpty());
            assertTrue(telegramMessages.isEmpty());

            worker.hourlyErrorTick(HOUR_END.plus(1, ChronoUnit.HOURS));
        }
        assertEquals(1, p0Queries.size());
        assertEquals(1, telegramMessages.size());
        assertTrue(message(0).contains("2026-12-10 05:00 ~ 2026-12-10 06:00 (Shanghai)"));
    }

    @Test void lateRecipientJoinsTheNextHourEvenWhenThePreviousReportIsRetrying() throws Exception {
        p0Unavailable = true;
        try (WorkerService worker = worker()) {
            configure(worker, true, false, false);
            worker.hourlyErrorTick(HOUR_END.minusSeconds(1));
            worker.hourlyErrorTick(HOUR_END);
            assertEquals(1, p0Queries.size());
            assertTrue(telegramMessages.isEmpty());

            configure(worker, true, false, true);
            p0Unavailable = false;
            worker.hourlyErrorTick(HOUR_END.plus(5, ChronoUnit.MINUTES));
            assertEquals(2, p0Queries.size());
            assertEquals(List.of("-100111"), deliveredChatIds());

            worker.hourlyErrorTick(HOUR_END.plus(1, ChronoUnit.HOURS));
        }
        assertEquals(3, p0Queries.size());
        assertEquals(List.of("-100111", "-100111", "-100222"), deliveredChatIds());
    }

    @Test void resumingTicksLateDoesNotBackfillTheMissedBoundary() throws Exception {
        try (WorkerService worker = worker()) {
            configure(worker, true, false, false);
            worker.hourlyErrorTick(HOUR_END.minusSeconds(1));
            worker.hourlyErrorTick(HOUR_END.plus(30, ChronoUnit.MINUTES));
            assertTrue(p0Queries.isEmpty());
            assertTrue(telegramMessages.isEmpty());

            worker.hourlyErrorTick(HOUR_END.plus(1, ChronoUnit.HOURS));
        }
        assertEquals(1, p0Queries.size());
        assertTrue(message(0).contains("2026-12-10 05:00 ~ 2026-12-10 06:00 (Shanghai)"));
    }

    @Test void turningDeliveryOffAndOnBetweenRetriesCancelsTheStartedWindow() throws Exception {
        p0Unavailable = true;
        try (WorkerService worker = worker()) {
            configure(worker, true, false, false);
            worker.hourlyErrorTick(HOUR_END.minusSeconds(1));
            worker.hourlyErrorTick(HOUR_END);
            assertEquals(1, p0Queries.size());

            configure(worker, false, false, false);
            configure(worker, true, false, false);
            p0Unavailable = false;
            worker.hourlyErrorTick(HOUR_END.plus(5, ChronoUnit.MINUTES));
            worker.hourlyErrorTick(HOUR_END.plus(10, ChronoUnit.MINUTES));
            assertEquals(1, p0Queries.size());
            assertTrue(telegramMessages.isEmpty());

            worker.hourlyErrorTick(HOUR_END.plus(1, ChronoUnit.HOURS));
        }
        assertEquals(2, p0Queries.size());
        assertEquals(1, telegramMessages.size());
        assertTrue(message(0).contains("2026-12-10 05:00 ~ 2026-12-10 06:00 (Shanghai)"));
    }

    @Test void p0FailureRetriesAndSendsAnIncompleteReportAfterExhaustion() throws Exception {
        p0Unavailable = true;
        try (WorkerService worker = worker()) {
            configure(worker, true, true, false);
            worker.hourlyErrorTick(HOUR_END.minusSeconds(1));
            worker.hourlyErrorTick(HOUR_END);
            worker.hourlyErrorTick(HOUR_END.plusSeconds(299));
            worker.hourlyErrorTick(HOUR_END.plusSeconds(300));
            assertEquals(2, p0Queries.size());
            assertTrue(telegramMessages.isEmpty());
            worker.hourlyErrorTick(HOUR_END.plusSeconds(600));
            worker.hourlyErrorTick(HOUR_END.plusSeconds(900));
            assertEquals(3, p0Queries.size());
        }
        assertEquals(1, telegramMessages.size());
        String message = message(0);
        assertTrue(message.contains("P0") && message.contains("未完成"), message);
        assertFalse(message.contains("失败总数: 0") || message.contains("RAW_P0_RESPONSE"), message);
        assertTrue(aiRequests.isEmpty());
    }

    @Test void aiReceivesOnlyAggregateEvidenceAndCanAugmentTheReport() throws Exception {
        try (WorkerService worker = worker()) {
            configure(worker, true, true, false);
            worker.hourlyErrorTick(HOUR_END.minusSeconds(1));
            worker.hourlyErrorTick(HOUR_END);
        }
        String message = message(0);
        assertTrue(message.contains(UUID) && message.contains("AI 排查建议") && message.contains("监听端口"), message);
        assertEquals(1, aiRequests.size());
        String input = aiRequests.getFirst().path("messages").get(1).path("content").asText();
        assertFalse(input.contains(UUID) || input.contains("RAW_TASK_DETAILS"), input);
        assertTrue(input.contains("字幕渲染") && input.contains("generate_subtitle_render"), input);
    }

    @Test void aiFailureStillSendsTheOriginalReport() throws Exception {
        aiUnavailable = true;
        try (WorkerService worker = worker()) {
            configure(worker, true, true, false);
            worker.hourlyErrorTick(HOUR_END.minusSeconds(1));
            worker.hourlyErrorTick(HOUR_END);
        }
        assertEquals(1, aiRequests.size());
        String message = message(0);
        assertTrue(message.contains(UUID), message);
        assertFalse(message.contains("AI 排查建议") || message.contains("RAW_AI_RESPONSE"), message);
    }

    @Test void adminPreviewShowsLastCompletedShanghaiHourWithoutRequiringScheduledDelivery() throws Exception {
        sampleAnyHour = true;
        try (WorkerService worker = worker(); WebServer web = new WebServer(worker, "127.0.0.1", 0)) {
            configure(worker, false, true, true);
            web.start();
            Instant before = Instant.now();
            JsonNode preview = json(send(adminPost(web, "/preview", Map.of("includeAi", false))), 200);
            Instant after = Instant.now();

            OffsetDateTime start = OffsetDateTime.parse(preview.path("windowStart").asText());
            OffsetDateTime end = OffsetDateTime.parse(preview.path("windowEnd").asText());
            assertEquals(ZoneOffset.ofHours(8), end.getOffset());
            assertEquals(end.minusHours(1), start);
            assertFalse(end.toInstant().isBefore(before.truncatedTo(ChronoUnit.HOURS)));
            assertFalse(end.toInstant().isAfter(after.truncatedTo(ChronoUnit.HOURS)));
            assertEquals(end.truncatedTo(ChronoUnit.HOURS), end);
            assertEquals(1, preview.path("failureCount").asInt());
            assertFalse(preview.path("id").asText().isBlank());
            String text = preview.path("text").asText();
            assertTrue(text.contains(UUID) && text.contains("字幕渲染") && text.contains("generate_subtitle_render"), text);
            assertTrue(aiRequests.isEmpty());

            JsonNode enriched = json(send(adminPost(web, "/preview", Map.of("includeAi", true))), 200);
            assertTrue(enriched.path("text").asText().contains("先核对字幕渲染服务的监听端口"));
            assertFalse(aiRequests.getFirst().toString().contains(UUID));
            assertFalse(worker.configs.snapshot().hourlyErrorEnabled);
        }
        assertTrue(telegramMessages.isEmpty());
        assertFalse(Files.exists(directory.resolve("hourly-error-deliveries.json")));
    }

    @Test void protectedTestDeliveryUsesExactPreviewAndOneCurrentTargetWithoutChangingSchedule() throws Exception {
        sampleAnyHour = true;
        reportError = "{\"message\": \"重试次数已达上限(50)\"}";
        try (WorkerService worker = worker(); WebServer web = new WebServer(worker, "127.0.0.1", 0)) {
            configure(worker, false, false, true);
            web.start();
            JsonNode targets = json(send(request(web, "/targets").GET()), 200).path("targets");
            assertEquals(2, targets.size());
            assertFalse(targets.toString().contains(TOKEN));
            assertFalse(targets.toString().contains(SECOND_TOKEN));
            JsonNode target = StreamSupport.stream(targets.spliterator(), false)
                    .filter(row -> row.path("chatId").asText().equals("-100222")).findFirst().orElseThrow();
            assertEquals("17", target.path("threadId").asText());
            String targetId = target.path("id").asText();
            assertTrue(targetId.matches("[a-f0-9]{64}"));

            JsonNode preview = json(send(adminPost(web, "/preview", Map.of("includeAi", false))), 200);
            String previewText = preview.path("text").asText();
            assertTrue(previewText.contains("重试次数达上限: 1"));
            assertTrue(previewText.contains(reportError));
            Map<String, Object> payload = Map.of("previewId", preview.path("id").asText(), "targetId", targetId);
            assertEquals(403, send(post(web, "/send", payload)).statusCode());
            assertEquals(403, send(adminPost(web, "/send", payload).header("Origin", "https://other.example")).statusCode());
            assertEquals(409, send(adminPost(web, "/send", Map.of("previewId", java.util.UUID.randomUUID().toString(),
                    "targetId", targetId))).statusCode());
            assertEquals(400, send(adminPost(web, "/send", Map.of("previewId", preview.path("id").asText(),
                    "targetId", targetId, "text", "ARBITRARY_MESSAGE"))).statusCode());
            configure(worker, false, false, false);
            assertEquals(409, send(adminPost(web, "/send", payload)).statusCode());
            assertTrue(telegramMessages.isEmpty());

            configure(worker, false, false, true);
            var first = client.sendAsync(adminPost(web, "/send", payload).build(), HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(adminPost(web, "/send", payload).build(), HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> firstResult = first.get();
            HttpResponse<String> secondResult = second.get();
            assertEquals(200, Math.min(firstResult.statusCode(), secondResult.statusCode()));
            assertEquals(409, Math.max(firstResult.statusCode(), secondResult.statusCode()));
            JsonNode success = json(firstResult.statusCode() == 200 ? firstResult : secondResult, 200);
            assertEquals(1, success.path("count").asInt());
            assertFalse(success.path("message").asText().isBlank());
            String formatted = message(0);
            assertTrue(formatted.startsWith("<b>【小时错误监控 · 试发】</b>"));
            assertTrue(formatted.contains("<b>【错误样本】</b>") && formatted.contains("<code>" + UUID + "</code>"));
            assertEquals("【小时错误监控 · 试发】\n\n" + previewText, formatted.replaceAll("</?(?:b|code)>", ""));
            assertFalse(worker.configs.snapshot().hourlyErrorEnabled);
        }
        assertEquals(1, p0Queries.size());
        assertEquals(1, telegramMessages.size());
        assertEquals("-100222", telegramMessages.getFirst().path("chat_id").asText());
        assertEquals(17, telegramMessages.getFirst().path("message_thread_id").asInt());
        assertFalse(Files.exists(directory.resolve("hourly-error-deliveries.json")));
        assertFalse(Files.exists(directory.resolve("deliveries.json")));
    }

    private static HttpRequest.Builder request(WebServer web, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + "/api/hourly-errors" + path))
                .timeout(Duration.ofSeconds(10));
    }

    private static HttpRequest.Builder post(WebServer web, String path, Map<String, Object> payload) throws IOException {
        return request(web, path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(payload)));
    }

    private static HttpRequest.Builder adminPost(WebServer web, String path, Map<String, Object> payload) throws IOException {
        return post(web, path, payload).header("X-Requested-With", "foya-admin");
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> response, int status) throws IOException {
        assertEquals(status, response.statusCode(), response.body());
        return Json.MAPPER.readTree(response.body());
    }

    private WorkerService worker() throws IOException {
        return TestWorkers.create(directory, new TelegramClient(base));
    }

    private void configure(WorkerService worker, boolean hourly, boolean ai, boolean secondBot) throws IOException {
        worker.configs.update(Json.MAPPER.valueToTree(Map.of("p0Endpoint", base + "/p0", "timezone", "UTC",
                "hourlyErrorEnabled", hourly, "scheduleEnabled", false, "llmEnabled", ai,
                "llmApiKey", "hourly-llm-test-key", "llmBaseUrl", base + "/llm",
                "telegramBots", List.of(Map.of("id", "hourly-1", "token", TOKEN, "chatId", "-100111", "autoDiscover", false),
                        Map.of("id", "hourly-2", "token", SECOND_TOKEN, "chatId", "-100222", "threadId", "17",
                                "autoDiscover", false, "enabled", secondBot)))));
    }

    private String message(int index) { return telegramMessages.get(index).path("text").asText(); }

    private List<String> deliveredChatIds() {
        return telegramMessages.stream().map(body -> body.path("chat_id").asText()).toList();
    }

    private static void reply(HttpExchange exchange, int status, Object response) throws IOException {
        byte[] bytes = Json.MAPPER.writeValueAsBytes(response);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var body = exchange.getResponseBody()) { body.write(bytes); }
    }
}
