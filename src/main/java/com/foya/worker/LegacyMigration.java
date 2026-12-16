package com.foya.worker;

import com.foya.worker.persistence.PostgresStateStore;
import com.foya.worker.persistence.StateStore;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.function.BooleanSupplier;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** Offline, restartable migration. No HTTP listener, Telegram polling or delivery jobs. */
record LegacyMigration(JdbcTemplate jdbc, PostgresStateStore state, PostgresDailyCacheStore days, Path source) {
    private static final Logger LOG = LoggerFactory.getLogger(LegacyMigration.class);

    void requireReady() {
        var runs = jdbc.queryForList("SELECT completed_at IS NOT NULL FROM legacy_import", Boolean.class);
        if (!runs.isEmpty()) {
            if (!runs.getFirst()) throw new IllegalStateException("旧数据迁移尚未完成，请重新运行 --migrate。");
            return;
        }
        if (StateStore.DOCUMENTS.stream().anyMatch(name -> !Files.notExists(source.resolve(name)))
                || hasLocalHistory()) {
            throw new IllegalStateException("检测到旧版数据，请先停止旧服务并运行 --migrate。");
        }
    }

    private boolean hasLocalHistory() {
        Path cache = source.resolve("cache");
        if (Files.notExists(cache)) return false;
        try (var files = Files.newDirectoryStream(cache, "*.json")) {
            return files.iterator().hasNext();
        } catch (IOException e) { throw new IllegalStateException("旧版缓存目录无法读取。"); }
    }

    private String sourceDigest() throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String name : StateStore.DOCUMENTS) {
                var file = source.resolve(name);
                if (Files.notExists(file)) continue;
                digest.update(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update(Files.readAllBytes(file));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    void migrate(boolean remote, boolean allRevisions, int minimumDays, BooleanSupplier lockValid) throws IOException {
        if (minimumDays < 0) throw new IllegalArgumentException("--min-days 必须是非负整数。");
        String snapshot = sourceDigest();
        String previous = jdbc.query("SELECT source_digest FROM legacy_import", rs -> rs.next() ? rs.getString(1) : null);
        if (previous != null && !snapshot.equals(previous))
            throw new IOException("旧版状态文件与上次迁移不同，禁止覆盖或跳过新投递记录。请用独立空库迁移最终快照。");
        if (allRevisions && !remote) throw new IllegalArgumentException("--local-only 和 --all-revisions 不能同时使用。");
        jdbc.update("""
                INSERT INTO legacy_import(remote_enabled) VALUES (?)
                ON CONFLICT (singleton) DO UPDATE SET started_at = now(), completed_at = NULL,
                remote_enabled = EXCLUDED.remote_enabled
                """, remote);
        boolean hasState = StateStore.DOCUMENTS.stream().anyMatch(name -> Files.exists(source.resolve(name)));
        if (!hasState && !hasLocalHistory()) throw new IOException("迁移目录中没有旧版状态文档或日统计文件。");
        int documents = hasState ? state.importLegacy(source, snapshot) : 0;
        if (!hasState) jdbc.update("UPDATE legacy_import SET source_digest = ? WHERE singleton", snapshot);
        var config = new ConfigStore(state).snapshot();
        var importer = new DailyHistoryImporter(days, new RemoteDailyCacheStore());
        var local = importer.importLocal(config, source.resolve("cache"));
        LOG.info("新增状态文档 {}，本地日统计新增 {}、跳过 {}", documents, local.inserted(), local.skipped());
        if (remote) {
            var history = importer.importRemote(config, allRevisions);
            LOG.info("远程日统计新增 {}、跳过 {}", history.inserted(), history.skipped());
        }
        var dates = new StatsService(days).cacheIndex(config);
        var workflows = new TaskWorkflows(days).read(config);
        if (dates.size() < minimumDays)
            throw new IOException("可用统计日期仅 " + dates.size() + " 天，低于要求的 " + minimumDays + " 天。");
        if (!snapshot.equals(sourceDigest())) throw new IOException("迁移期间旧版数据发生变化，请停止旧服务后使用空库重试。");
        if (!lockValid.getAsBoolean()) throw new IOException("迁移期间数据库锁已断开，请重新运行迁移。");
        jdbc.update("UPDATE legacy_import SET completed_at = now() WHERE singleton");
        LOG.info("迁移完成，可用统计日期 {} 天，工作流映射 {} 条，待确认 {} 条",
                dates.size(), workflows.entries().size(), workflows.unresolved().size());
    }
}
