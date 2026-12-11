package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TelegramClientTest {
    private HttpServer server;
    private static final String TOKEN = "123456:PRIVATE_TEST_TOKEN";

    @AfterEach
    void stopServer() { if (server != null) server.stop(0); }

    private AppConfig config() {
        AppConfig config = new AppConfig();
        config.telegramBotToken = TOKEN;
        config.telegramChatId = "-100123456789";
        config.telegramThreadId = "12";
        return config;
    }

    private TelegramClient start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return new TelegramClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void testConnectionUsesReadOnlyGetMe() throws Exception {
        List<String> paths = new ArrayList<>();
        TelegramClient client = start(exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            reply(exchange, 200, "{\"ok\":true,\"result\":{\"id\":123456,\"is_bot\":true,\"username\":\"stats_bot\"}}");
        });
        var result = client.testConnection(config());
        assertEquals("stats_bot", result.get("username"));
        assertEquals(List.of("/bot" + TOKEN + "/getMe"), paths);
    }

    @Test
    void sendPlainTextIncludesTargetAndThreadWithoutParseMode() throws Exception {
        List<JsonNode> bodies = new ArrayList<>();
        TelegramClient client = start(exchange -> {
            bodies.add(Json.MAPPER.readTree(exchange.getRequestBody()));
            reply(exchange, 200, "{\"ok\":true,\"result\":{\"message_id\":78}}");
        });
        String text = "AIAPI 日统计｜10/20–10/29（10天）\n1. New_HappyAIAI｜1,900｜18,980｜2.0%";
        var result = client.sendReport(config(), text);
        assertEquals(1, result.get("count"));
        assertEquals(List.of(78L), result.get("messageIds"));
        assertEquals(text, bodies.getFirst().path("text").asText());
        assertEquals("-100123456789", bodies.getFirst().path("chat_id").asText());
        assertEquals(12, bodies.getFirst().path("message_thread_id").asInt());
        assertFalse(bodies.getFirst().has("parse_mode"));
    }

    @Test
    void hourlyReportStylesHeadingsAndUuidWhileEscapingTaskData() throws Exception {
        List<JsonNode> bodies = new ArrayList<>();
        TelegramClient client = start(exchange -> {
            bodies.add(Json.MAPPER.readTree(exchange.getRequestBody()));
            reply(exchange, 200, "{\"ok\":true,\"result\":{\"message_id\":79}}");
        });
        String uuid = "b9432bc5-a989-4f03-8623-9d7b8252c262";
        String text = "【小时错误监控 · 试发】\n\nAIAPI 数据异常监控｜最近 1 小时\n\n"
                + "失败总数: 1 / 错误签名数: 1\n\n【错误样本】\n" + uuid + " / 异常任务\n错误原文\n"
                + "  <a href=\"https://invalid.example\">stack frame</a> & get <node>\n&lt;literal&gt;";

        assertEquals(1, client.sendHourlyReport(config(), text).get("count"));
        JsonNode body = bodies.getFirst();
        String html = body.path("text").asText();
        assertEquals("HTML", body.path("parse_mode").asText());
        assertTrue(html.contains("<b>【小时错误监控 · 试发】</b>"));
        assertTrue(html.contains("<b>AIAPI 数据异常监控｜最近 1 小时</b>"));
        assertTrue(html.contains("<b>失败总数: 1 / 错误签名数: 1</b>"));
        assertTrue(html.contains("<b>【错误样本】</b>\n<code>" + uuid + "</code> / 异常任务"));
        assertTrue(html.contains("<b>错误原文</b>\n  &lt;a href="));
        assertFalse(html.contains("<a href="));
        assertEquals(text, visibleText(html));
    }

    @Test
    void hourlyReportSplitsByVisibleLengthBeforeEscapingWithoutLosingLineBreaks() throws Exception {
        List<String> parts = new ArrayList<>();
        TelegramClient client = start(exchange -> {
            var body = Json.MAPPER.readTree(exchange.getRequestBody());
            assertEquals("HTML", body.path("parse_mode").asText());
            parts.add(body.path("text").asText());
            reply(exchange, 200, "{\"ok\":true,\"result\":{\"message_id\":80}}");
        });
        String text = "【错误样本】\n错误原文\n\n" + "😀" + "<&😀>".repeat(1300) + "\n\n末行";

        assertTrue((Integer) client.sendHourlyReport(config(), text).get("count") > 1);
        List<String> visible = parts.stream().map(TelegramClientTest::visibleText).toList();
        for (String part : visible) {
            assertTrue(part.length() <= 4096);
            assertFalse(Character.isLowSurrogate(part.charAt(0)));
            assertFalse(Character.isHighSurrogate(part.charAt(part.length() - 1)));
        }
        assertEquals(text, String.join("", visible));
    }

    @Test
    void hourlyReportKeepsAnOriginalUrlInOneMessageWhenItFits() throws Exception {
        List<String> parts = new ArrayList<>();
        TelegramClient client = start(exchange -> {
            var body = Json.MAPPER.readTree(exchange.getRequestBody());
            assertTrue(body.path("disable_web_page_preview").asBoolean());
            parts.add(body.path("text").asText());
            reply(exchange, 200, "{\"ok\":true,\"result\":{\"message_id\":80}}");
        });
        String url = "https://files.invalid/file.mp4?signature=test&expires=123";
        String text = "错误原文\n" + "x".repeat(4080) + " " + url + " stack";

        client.sendHourlyReport(config(), text);

        assertTrue(parts.stream().anyMatch(part -> part.contains(url.replace("&", "&amp;"))));
        assertEquals(text, parts.stream().map(TelegramClientTest::visibleText).collect(java.util.stream.Collectors.joining()));
    }

    @Test
    void hourlyPendingReportStylesTheHeadingsAndTotalAndKeepsEveryTypeAcrossParts() throws Exception {
        List<JsonNode> bodies = new ArrayList<>();
        TelegramClient client = start(exchange -> {
            bodies.add(Json.MAPPER.readTree(exchange.getRequestBody()));
            reply(exchange, 200, "{\"ok\":true,\"result\":{\"message_id\":81}}");
        });
        Map<String, Long> counts = new HashMap<>();
        for (int i = 0; i < 130; i++) counts.put("generate_subtitle_render_" + i, 1L);
        counts.put("<&render>", 2L);
        var report = HourlyPendingReport.build(Instant.parse("2026-12-09T16:03:27Z"), counts);
        String text = "【小时 Pending · 试发】\n\n" + report.text();
        assertTrue((Integer) client.sendHourlyReport(config(), text).get("count") > 1);
        String html = bodies.getFirst().path("text").asText();
        assertTrue(html.contains("<b>【小时 Pending · 试发】</b>"));
        assertTrue(html.contains("<b>AIAPI 当前 Pending 任务统计</b>"));
        assertTrue(html.contains("<b>Pending 总数: 132</b>"));
        assertTrue(html.contains("<b>【按 task_type】</b>\n&lt;&amp;render&gt;: 2"));
        List<String> visible = bodies.stream().map(body -> visibleText(body.path("text").asText())).toList();
        assertTrue(visible.stream().allMatch(part -> part.length() <= 4096));
        assertEquals(text, String.join("", visible));
    }

    private static String visibleText(String html) {
        return html.replaceAll("</?(b|code)>", "").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    @Test
    void splitRespectsNewlineAndNeverBreaksSurrogatePair() {
        String text = "首行\n" + "😀".repeat(4100) + "\n末行";
        List<String> parts = TelegramClient.splitMessage(text);
        assertEquals("首行", parts.getFirst());
        for (String part : parts) {
            assertTrue(part.length() <= 4096);
            assertFalse(Character.isLowSurrogate(part.charAt(0)));
            assertFalse(Character.isHighSurrogate(part.charAt(part.length() - 1)));
        }
        assertEquals(text.replace("\n", ""), String.join("", parts).replace("\n", ""));
    }

    @Test
    void explicitRateLimitRetriesBoundedly() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        TelegramClient client = start(exchange -> {
            if (attempts.incrementAndGet() < 2) {
                reply(exchange, 429, "{\"ok\":false,\"error_code\":429,\"parameters\":{\"retry_after\":1}}");
            } else reply(exchange, 200, "{\"ok\":true,\"result\":{\"message_id\":99}}");
        });
        assertEquals(1, client.sendReport(config(), "日报").get("count"));
        assertEquals(2, attempts.get());
    }

    @Test
    void ambiguousServerFailureDoesNotRetryOrExposeSecret() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        TelegramClient client = start(exchange -> {
            attempts.incrementAndGet();
            reply(exchange, 503, "{\"ok\":false,\"error_code\":503,\"description\":\"secret " + TOKEN + "\"}");
        });
        var failure = assertThrows(TelegramClient.DeliveryException.class,
                () -> client.sendReport(config(), "日报"));
        assertTrue(failure.deliveryUncertain);
        assertEquals(0, failure.sentParts);
        assertEquals(1, attempts.get());
        assertFalse(failure.getMessage().contains(TOKEN));
        assertNull(failure.getCause());
    }

    @Test
    void partialDeliveryReportsConfirmedPartsAndNeverResends() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        TelegramClient client = start(exchange -> {
            if (attempts.incrementAndGet() == 1) reply(exchange, 200, "{\"ok\":true,\"result\":{\"message_id\":1}}");
            else reply(exchange, 403, "{\"ok\":false,\"error_code\":403,\"description\":\"" + TOKEN + "\"}");
        });
        var failure = assertThrows(TelegramClient.DeliveryException.class,
                () -> client.sendReport(config(), "首段\n" + "尾".repeat(4096)));
        assertEquals(1, failure.sentParts);
        assertEquals(2, failure.totalParts);
        assertFalse(failure.deliveryUncertain);
        assertEquals(2, attempts.get());
        assertFalse(failure.getMessage().contains(TOKEN));
    }

    @Test
    void transportFailureRedactsRequestUrl() throws Exception {
        TelegramClient client = start(exchange -> reply(exchange, 200, "{}"));
        server.stop(0);
        var failure = assertThrows(TelegramClient.DeliveryException.class,
                () -> client.sendReport(config(), "日报"));
        assertTrue(failure.deliveryUncertain);
        assertFalse(failure.getMessage().contains(TOKEN));
        assertNull(failure.getCause());
    }

    @Test
    void rejectsInvalidCredentialsBeforeNetwork() {
        AppConfig config = config();
        config.telegramBotToken = "https://malicious.example/key";
        assertThrows(IllegalArgumentException.class,
                () -> new TelegramClient().sendReport(config, "日报"));
        config.telegramBotToken = TOKEN;
        config.telegramThreadId = "-10";
        assertThrows(IllegalArgumentException.class,
                () -> new TelegramClient().sendReport(config, "日报"));
    }
}
