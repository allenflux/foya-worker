package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class P0BillingUsageTest {
    @Test void readsImageCountAndExactTierWithoutOpeningOutputUrls() throws Exception {
        var data = usage("""
                {"workflow_name":"gpt-image","resolution":"M","width":2700,"height":2700,
                 "out_data":["https://example.invalid/encrypted-a","https://example.invalid/encrypted-b"],
                 "duration":120,"meta":{"watermark_fallback":{"source_out_data":["https://example.invalid/unrelated"]}}}
                """);
        assertEquals("gpt-image", data.workflowName());
        assertEquals("M", data.imageTier());
        assertEquals(BigDecimal.valueOf(2), data.imageUnits());
        assertEquals(1, data.imageKnownCount());
        assertEquals(0, data.outputKnownCount());
        assertEquals(0, data.inputAudioKnownCount());
        assertEquals("S", usage(""" 
                {"width":1000,"height":1000}
                """).imageTier());
        assertEquals("L", usage("""
                {"image_dimensions":{"width":2000,"height":2000}}
                """).imageTier());
        assertEquals(0, usage("""
                {"out_data":["https://example.invalid/input.wav"]}
                """).imageKnownCount());
        assertEquals(0, usage("""
                {"meta":{"watermark_fallback":{"source_out_data":["https://example.invalid/unrelated.png"]}}}
                """).imageKnownCount());
    }

    @Test void usesOnlyCompleteExplicitVideoAndInputAudioUsage() throws Exception {
        var data = usage("""
                {"workflow":{"name":"video"},"resolution":"480P","input_audio_duration_ms":1500,
                 "out_data":{"videos":[{"media_metadata":{"duration_seconds":"2.25"}},{"duration_seconds":"3"}]}}
                """);
        assertEquals("video", data.workflowName());
        assertEquals("480p", data.videoTier());
        assertEquals(new BigDecimal("5.25"), data.outputSeconds());
        assertEquals(1, data.outputKnownCount());
        assertEquals(0, data.inputAudioSeconds().compareTo(new BigDecimal("1.5")));
        assertEquals(1, data.inputAudioKnownCount());
        assertEquals("480p", usage("""
                {"video_dimensions":{"width":1000,"height":600}}
                """).videoTier());
        assertEquals("720p", usage("""
                {"video_dimensions":{"width":1000,"height":601}}
                """).videoTier());
        assertEquals(0, usage("""
                {"out_data":[{"duration_seconds":2},"https://example.invalid/video.mp4"]}
                """).outputKnownCount());
    }

    @Test void prefersRichCacheAndKeepsLegacyCountsUntilExplicitRefresh() throws Exception {
        AppConfig config = new AppConfig();
        LocalDate date = LocalDate.now(ZoneId.of(config.timezone)).minusDays(1);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/p0", exchange -> {
            requests.incrementAndGet();
            String rawStart = exchange.getRequestURI().getRawQuery().replaceFirst("^.*[?&]?start_time=([^&]+).*$", "$1");
            var hour = LocalDateTime.parse(URLDecoder.decode(rawStart, StandardCharsets.UTF_8));
            var rows = List.of(
                    Map.of("uuid", hour + "-a", "created_at", hour.toString(), "task_type", "shared", "workflow_name", "first",
                            "image_tier", "S", "out_data", List.of("https://example.invalid/a", "https://example.invalid/b")),
                    Map.of("uuid", hour + "-b", "created_at", hour.toString(), "task_type", "shared", "workflow_name", "first",
                            "image_tier", "S"),
                    Map.of("uuid", hour + "-c", "created_at", hour.toString(), "task_type", "shared", "workflow_name", "second",
                            "image_tier", "M", "image_count", 3));
            byte[] response = Json.MAPPER.writeValueAsBytes(Map.of("data", Map.of("list", rows, "total", rows.size())));
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        config.p0Endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/p0";
        config.p0MaxAttempts = 1;
        Records cache = new Records();
        StatsService service = new StatsService(cache);
        DailyStats old = new DailyStats();
        old.date = date.toString();
        old.timezone = config.timezone;
        old.fetchedAt = Instant.now().toString();
        old.sourceFingerprint = StatsService.legacyFingerprint(config, P0Client.resolveApiKey(config));
        old.totalCount = 19;
        old.buckets.add(new DailyStats.Bucket("", "shared", 19, BigDecimal.ZERO));
        cache.write(config, old);
        try {
            assertSame(old, service.pullDay(config, date, false, null));
            assertEquals(0, requests.get());
            DailyStats rich = service.pullDay(config, date, true, null);
            assertNotEquals(old.sourceFingerprint, rich.sourceFingerprint);
            assertEquals(72, rich.totalCount);
            assertEquals(DailyStats.BILLING_SCHEMA, rich.schemaVersion);
            Map<String, DailyStats.Bucket> workflows = rich.buckets.stream()
                    .collect(Collectors.toMap(bucket -> bucket.billing().workflowName(), Function.identity()));
            assertEquals(48, workflows.get("first").count());
            assertEquals(24, workflows.get("first").billing().imageKnownCount());
            assertEquals(BigDecimal.valueOf(48), workflows.get("first").billing().imageUnits());
            assertEquals(BigDecimal.valueOf(72), workflows.get("second").billing().imageUnits());
            assertSame(rich, service.availableCachedDays(config, date, 1).getFirst());
            assertEquals(1, service.cacheIndex(config).size());
            assertSame(old, cache.read(config, date, old.sourceFingerprint));
        } finally { server.stop(0); }
    }

    private static DailyStats.Billing usage(String raw) throws Exception {
        JsonNode row = Json.MAPPER.readTree(raw);
        return P0BillingUsage.read(row);
    }

    private static final class Records implements DailyCacheStore {
        final Map<String, DailyStats> days = new HashMap<>();
        public DailyStats read(AppConfig config, LocalDate date, String fingerprint) { return days.get(fingerprint); }
        public void write(AppConfig config, DailyStats stats) { days.put(stats.sourceFingerprint, stats); }
        public List<DailyStats> list(AppConfig config, String fingerprint) {
            return days.containsKey(fingerprint) ? List.of(days.get(fingerprint)) : List.of();
        }
    }
}
