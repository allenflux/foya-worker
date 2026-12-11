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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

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
                List<Map<String, Object>> tasks = query.contains("start_time=2026-12-09T20:00:00.000000")
                        ? List.of(Map.of("uuid", UUID, "status", -1, "created_at", "2026-12-09T20:59:59.999999Z",
                               "task_type", "generate_subtitle_render", "workflow_name", "字幕渲染", "error", RAW_ERROR))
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
            worker.hourlyErrorTick(HOUR_END);
            assertTrue(p0Queries.isEmpty());
            configure(worker, true, false, true);
            worker.hourlyErrorTick(HOUR_END);
            worker.hourlyErrorTick(HOUR_END.plusSeconds(60));
        }
        assertEquals(1, p0Queries.size());
        assertTrue(p0Queries.getFirst().contains("status=-1"));
        assertTrue(p0Queries.getFirst().contains("end_time=2026-12-09T20:59:59.999999"));
        assertEquals(2, telegramMessages.size());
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

    @Test void p0FailureRetriesAndSendsAnIncompleteReportAfterExhaustion() throws Exception {
        p0Unavailable = true;
        try (WorkerService worker = worker()) {
            configure(worker, true, true, false);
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
            worker.hourlyErrorTick(HOUR_END);
        }
        assertEquals(1, aiRequests.size());
        String message = message(0);
        assertTrue(message.contains(UUID), message);
        assertFalse(message.contains("AI 排查建议") || message.contains("RAW_AI_RESPONSE"), message);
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

    private static void reply(HttpExchange exchange, int status, Object response) throws IOException {
        byte[] bytes = Json.MAPPER.writeValueAsBytes(response);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var body = exchange.getResponseBody()) { body.write(bytes); }
    }
}
