package com.foya.worker.persistence;

import com.foya.worker.ConfigStore;
import com.foya.worker.Json;
import com.foya.worker.PostgresTestSupport;
import com.foya.worker.TelegramDirectory;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class PostgresStateStoreTest {
    @TempDir Path directory;
    private static final String TOKEN = "123456:IMPORT_TEST_SECRET";
    private static final String RECIPIENT = "a".repeat(64);

    private void legacyData() throws Exception {
        var files = new FileStateStore(directory);
        files.write(StateStore.CONFIG, Map.of("p0ApiKey", "import-api-key", "reportDays", 7,
                "telegramBots", List.of(Map.of("id", "test", "token", TOKEN)),
                "taskTypePrices", Map.of("example", new BigDecimal("0.123456789012"))));
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TOKEN.getBytes(StandardCharsets.UTF_8)));
        files.write(StateStore.DIRECTORY, Map.of("schemaVersion", 1, "offsets", Map.of(hash, 18),
                "chats", Map.of("test:" + hash, Map.of("-2", new TelegramDirectory.Chat("-2", "测试群", "group"))),
                "stopped", Map.of("test:" + hash, List.of("-1"))));
        files.write(StateStore.DAILY, Map.of("2026-01-02:" + RECIPIENT, Map.of("date", "2026-01-02",
                "time", "2026-01-03T01:00:01Z", "status", "needs_review", "botId", "test",
                "botName", "机器人", "chatId", "-2", "source", "scheduled")));
        files.write(StateStore.HOURLY_ERROR, Map.of("windowEnd", 1767402000L, "recipients", Map.of(RECIPIENT, "sending")));
        files.write(StateStore.HOURLY_PENDING, Map.of("windowEnd", 1767402000L, "recipients", Map.of(RECIPIENT, "sent")));
    }

    @Test void importPreservesAllDocumentsAndNeverReplacesNewerState() throws Exception {
        var jdbc = PostgresTestSupport.database();
        var postgres = new PostgresStateStore(jdbc);
        legacyData();
        assertEquals(5, postgres.importLegacy(directory));
        for (String name : StateStore.DOCUMENTS)
            assertArrayEquals(Files.readAllBytes(directory.resolve(name)), postgres.read(name));

        var configs = new ConfigStore(postgres);
        assertEquals(new BigDecimal("0.123456789012"), configs.snapshot().taskTypePrices.get("example"));
        var telegram = new TelegramDirectory(postgres);
        assertEquals(List.of(new TelegramDirectory.Chat("-2", "测试群", "group")),
                telegram.chatsFor(configs.snapshot().telegramBots.getFirst()));
        var safe = configs.update(Json.MAPPER.readTree("{\"reportDays\":9}"));
        assertFalse(safe.toString().contains(TOKEN));
        assertFalse(safe.toString().contains("import-api-key"));

        var restarted = new PostgresStateStore(jdbc);
        assertEquals(0, restarted.importLegacy(directory));
        assertEquals(9, new ConfigStore(restarted).snapshot().reportDays);
        var saved = Json.MAPPER.readTree(restarted.read(StateStore.CONFIG));
        assertEquals(TOKEN, saved.path("telegramBots").get(0).path("token").asText());
        assertEquals("import-api-key", saved.path("p0ApiKey").asText());
        assertEquals(7, new ConfigStore(directory).snapshot().reportDays);
    }

    @Test void invalidOrIncompleteDocumentsBlockAllImportsWithoutDisclosingSecrets() throws Exception {
        var jdbc = PostgresTestSupport.database();
        var postgres = new PostgresStateStore(jdbc);
        assertThrows(IOException.class, () -> postgres.importLegacy(directory));
        for (var invalid : Map.of(
                StateStore.CONFIG, "{\"p0ApiKey\":\"secret\",\"reportDays\":999}",
                StateStore.DAILY, "{\"unusable\":{\"status\":\"sent\"}}",
                StateStore.DIRECTORY, "{\"schemaVersion\":1}",
                StateStore.HOURLY_ERROR, "{\"recipients\":{}}",
                StateStore.HOURLY_PENDING, "{\"windowEnd\":1767402000,\"recipients\":null}"
        ).entrySet()) {
            legacyData();
            Files.writeString(directory.resolve(invalid.getKey()), invalid.getValue());
            IOException error = assertThrows(IOException.class, () -> postgres.importLegacy(directory));
            assertTrue(error.getMessage().contains(invalid.getKey()));
            assertFalse(error.getMessage().contains("secret"));
            assertNull(error.getCause());
            assertNull(postgres.read(StateStore.CONFIG));
        }
        for (String content : List.of("null", "{} {}", "{\"p0ApiKey\":\"secret\",", "{\"reportDays\":1,\"reportDays\":2}")) {
            legacyData();
            Files.writeString(directory.resolve(StateStore.CONFIG), content);
            IOException error = assertThrows(IOException.class, () -> postgres.importLegacy(directory));
            assertFalse(error.getMessage().contains("secret"));
            assertNull(error.getCause());
        }
    }

    @Test void databaseFailureOnLastInsertRollsBackEntireMigration() throws Exception {
        var jdbc = PostgresTestSupport.database();
        legacyData();
        jdbc.execute("ALTER TABLE worker_state ADD CHECK (name <> 'hourly-pending-deliveries.json')");
        assertThrows(IOException.class, () -> new PostgresStateStore(jdbc).importLegacy(directory));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM worker_state", Integer.class));
    }

    @Test void staleInsertAndUpdateCannotOverwriteWinnerEvenOnRetry() throws Exception {
        var jdbc = PostgresTestSupport.database();
        var active = new ConfigStore(new PostgresStateStore(jdbc));
        var early = new ConfigStore(new PostgresStateStore(jdbc));
        active.update(Json.MAPPER.readTree("{\"reportDays\":3}"));
        var lateStore = new PostgresStateStore(jdbc);
        var late = new ConfigStore(lateStore);
        active.update(Json.MAPPER.readTree("{\"reportDays\":4}"));
        for (ConfigStore stale : List.of(early, late)) {
            assertThrows(IOException.class, () -> stale.update(Json.MAPPER.readTree("{\"reportDays\":5}")));
            lateStore.read(StateStore.CONFIG);
            assertThrows(IOException.class, () -> stale.update(Json.MAPPER.readTree("{\"reportDays\":6}")));
        }
        assertEquals(3, late.snapshot().reportDays);
        assertEquals(4, new ConfigStore(new PostgresStateStore(jdbc)).snapshot().reportDays);
        assertEquals(2, jdbc.queryForObject("SELECT revision FROM worker_state WHERE name = 'config.json'", Long.class));
    }

    @Test void unreadableDatabaseStateCannotSilentlyResetPollingOrDelivery() throws Exception {
        var jdbc = PostgresTestSupport.database();
        jdbc.update("INSERT INTO worker_state (name, payload) VALUES (?, '{}'), (?, '{}')",
                StateStore.DIRECTORY, StateStore.HOURLY_PENDING);
        var state = new PostgresStateStore(jdbc);
        assertThrows(IOException.class, () -> new TelegramDirectory(state));
        assertThrows(IOException.class, () -> state.read(StateStore.HOURLY_PENDING));
        assertThrows(IOException.class, () -> state.write(StateStore.HOURLY_PENDING,
                Map.of("windowEnd", 0, "recipients", Map.of())));
    }
}
