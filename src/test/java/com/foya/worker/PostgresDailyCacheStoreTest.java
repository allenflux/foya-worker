package com.foya.worker;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PostgresDailyCacheStoreTest {
    private static final LocalDate DATE = LocalDate.of(2025, 10, 29);
    private final AppConfig config = new AppConfig();
    private JdbcTemplate jdbc;
    private PostgresDailyCacheStore store;
    private String v4, v3, v2;

    @BeforeEach void setup() throws Exception {
        jdbc = PostgresTestSupport.database();
        store = new PostgresDailyCacheStore(jdbc);
        config.p0ApiKey = UUID.randomUUID().toString();
        config.cacheUploadUrl = "invalid";
        v4 = StatsService.fingerprint(config, config.p0ApiKey);
        v3 = StatsService.billingFingerprint(config, config.p0ApiKey);
        v2 = StatsService.legacyFingerprint(config, config.p0ApiKey);
    }

    private DailyStats day(LocalDate date, String fingerprint, long count) {
        DailyStats day = new DailyStats();
        day.date = date.toString();
        day.timezone = config.timezone;
        day.sourceFingerprint = fingerprint;
        day.fetchedAt = "2025-10-30T00:00:00Z";
        day.totalCount = count;
        day.totalFee = new BigDecimal("0.123456789012345678900");
        DailyStats.Billing usage = null;
        if (fingerprint.equals(v4) || fingerprint.equals(v3)) {
            day.schemaVersion = DailyStats.BILLING_SCHEMA;
            usage = new DailyStats.Billing("成功", "tier", "", BigDecimal.ONE, 1, BigDecimal.ZERO, 0, BigDecimal.ZERO, 0);
        }
        if (fingerprint.equals(v4)) {
            day.latestWorkflows.put("pending", new DailyStats.WorkflowObservation("处理中" + count, date + "T02:00:00Z"));
            day.latestWorkflows.put("failed", new DailyStats.WorkflowObservation("失败", date + "T03:00:00Z"));
        }
        day.buckets.add(new DailyStats.Bucket("channel", "17", count, day.totalFee, 0, usage));
        return day;
    }

    @Test void revisionsSurviveRestartKeepExactFeesAndRefreshAllStatusWorkflowProjection() throws Exception {
        DailyStats first = day(DATE, v4, 1);
        store.write(config, first);
        var restarted = new PostgresDailyCacheStore(jdbc, new RemoteDailyCacheStore());
        String revision = restarted.versions(config, v4).get(DATE);
        assertEquals(first.totalFee, restarted.read(config, DATE, v4).totalFee);
        assertNull(restarted.read(config, DATE, v3));
        TaskWorkflows projection = new TaskWorkflows(restarted);
        assertEquals(Map.of("pending", "处理中1", "failed", "失败"), projection.read(config).names());

        DailyStats second = day(DATE, v4, 2);
        second.fetchedAt = "2025-10-30T01:00:00Z";
        restarted.write(config, second); // Invalid mirror endpoint cannot roll back the database.
        assertNotEquals(revision, store.versions(config, v4).get(DATE));
        assertEquals("处理中2", projection.read(config).names().get("pending"));
        store.write(config, first); // Stale result arriving late must not replace a newer pull.
        store.write(config, day(DATE.minusDays(1), v4, 3));
        assertEquals(List.of(DATE, DATE.minusDays(1)), store.dates(config, v4));
        assertEquals(List.of(2L, 3L), store.list(config, v4).stream().map(d -> d.totalCount).toList());
        assertEquals(4, jdbc.queryForObject("SELECT count(*) FROM daily_stats", Integer.class));
        assertFalse(jdbc.queryForObject("SELECT string_agg(payload::text, '') FROM daily_stats", String.class)
                .contains(config.p0ApiKey));

        second.totalCount++;
        assertThrows(IOException.class, () -> store.write(config, second));
        first.latestWorkflows.put("bad", new DailyStats.WorkflowObservation("foreign day", DATE.plusDays(1) + "T04:00:00Z"));
        assertThrows(IOException.class, () -> store.write(config, first));
        assertEquals(2, store.read(config, DATE, v4).totalCount);
    }

    @Test void localImportIsIdempotentAndArchivesOriginalCountingContractOnlyUnderItsOwnKey(@TempDir Path cache)
            throws Exception {
        String original = config.p0Endpoint + "\n" + config.timezone + "\n" + config.p0TimeFormat + "\nstatus=2\n" + config.p0ApiKey;
        String v1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original.getBytes(StandardCharsets.UTF_8)));
        Json.MAPPER.writeValue(cache.resolve(DATE + ".json").toFile(), day(DATE, v1, 11));
        Json.MAPPER.writeValue(cache.resolve(DATE.minusDays(1) + ".json").toFile(), day(DATE.minusDays(1), v2, 5));
        Json.MAPPER.writeValue(cache.resolve(DATE.minusDays(2) + ".json").toFile(), day(DATE.minusDays(2), "f".repeat(64), 7));
        Files.writeString(cache.resolve("config.json"), "unrelated");
        var importer = new DailyHistoryImporter(store, new RemoteDailyCacheStore());
        assertEquals(new DailyHistoryImporter.Result(2, 1), importer.importLocal(config, cache));
        assertEquals(new DailyHistoryImporter.Result(0, 3), importer.importLocal(config, cache));
        assertEquals(11, store.read(config, DATE, v1).totalCount);
        assertEquals(5, store.read(config, DATE.minusDays(1), v2).totalCount);
        assertNull(store.read(config, DATE, v2));
        assertNull(store.read(config, DATE.minusDays(2), "f".repeat(64)));
        assertTrue(Files.exists(cache.resolve(DATE + ".json")));
    }

    @Test void remoteImportResumesAfterFailureWithoutRedownloadingOrOverridingNewerData() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger downloads = new AtomicInteger();
        Map<String, byte[]> files = new ConcurrentHashMap<>();
        server.createContext("/api/files", exchange -> {
            var metadata = files.keySet().stream().map(name -> Map.of("filename", name, "download_url", "/f/" + name)).toList();
            byte[] result = Json.MAPPER.writeValueAsBytes(Map.of("ok", true, "files", metadata));
            exchange.sendResponseHeaders(200, result.length);
            try (var output = exchange.getResponseBody()) { output.write(result); }
        });
        server.createContext("/f/", exchange -> {
            downloads.incrementAndGet();
            byte[] result = files.get(exchange.getRequestURI().getPath().substring(3));
            exchange.sendResponseHeaders(200, result.length);
            try (var output = exchange.getResponseBody()) { output.write(result); }
        });
        server.start();
        try {
            config.cacheUploadUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/upload";
            put(files, day(DATE, v4, 9), 9);
            put(files, day(DATE, v4, 10), 10);
            put(files, day(DATE, v3, 5), 5);
            put(files, day(DATE, "f".repeat(64), 3), 3);
            DailyStats legacy = day(DATE.minusDays(1), v2, 1);
            String broken = put(files, legacy, 1);
            files.put(broken, "{\"rawTasks\":[\"SENSITIVE\"]}".getBytes(StandardCharsets.UTF_8));
            var importer = new DailyHistoryImporter(store, new RemoteDailyCacheStore());
            IOException failure = assertThrows(IOException.class, () -> importer.importRemote(config, false));
            assertFalse(failure.getMessage().contains("SENSITIVE"));
            assertEquals(3, downloads.get());
            assertEquals(10, store.read(config, DATE, v4).totalCount);
            assertEquals(5, store.read(config, DATE, v3).totalCount);
            assertNull(store.read(config, DATE.minusDays(1), v2));

            files.put(broken, Json.MAPPER.writeValueAsBytes(legacy));
            var resumed = new DailyHistoryImporter(new PostgresDailyCacheStore(jdbc), new RemoteDailyCacheStore());
            assertEquals(new DailyHistoryImporter.Result(1, 2), resumed.importRemote(config, false));
            assertEquals(4, downloads.get());
            assertEquals(new DailyHistoryImporter.Result(1, 3), resumed.importRemote(config, true));
            assertEquals(new DailyHistoryImporter.Result(0, 4), resumed.importRemote(config, true));
            assertEquals(5, downloads.get());
            assertEquals(10, store.read(config, DATE, v4).totalCount);
            assertEquals(1, store.read(config, DATE.minusDays(1), v2).totalCount);
            var report = new StatsService(store).cachedDays(config, DATE, 2);
            assertEquals(List.of(v4, v2), report.stream().map(day -> day.sourceFingerprint).toList());
            assertEquals("处理中10", new TaskWorkflows(store).read(config).names().get("pending"));

            store.write(config, day(DATE, v4, 20));
            put(files, day(DATE, v4, 15), 15);
            assertEquals(new DailyHistoryImporter.Result(1, 2), resumed.importRemote(config, false));
            assertEquals(20, store.read(config, DATE, v4).totalCount);
        } finally { server.stop(0); }
    }

    private static String put(Map<String, byte[]> files, DailyStats day, long version) throws IOException {
        String name = "aiapi-p0-cache-v1-" + day.sourceFingerprint + "-" + day.date + "-" + version
                + "-" + UUID.randomUUID() + ".json";
        files.put(name, Json.MAPPER.writeValueAsBytes(day));
        return name;
    }
}
