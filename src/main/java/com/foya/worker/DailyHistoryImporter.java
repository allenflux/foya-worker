package com.foya.worker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/** Explicit offline migration. Each validated aggregate commits independently, without a transaction across HTTP. */
public final class DailyHistoryImporter {
    public record Result(int inserted, int skipped) {}
    private record SourceDay(String fingerprint, LocalDate date) {}
    private final PostgresDailyCacheStore store;
    private final RemoteDailyCacheStore remote;

    public DailyHistoryImporter(PostgresDailyCacheStore store, RemoteDailyCacheStore remote) {
        this.store = store;
        this.remote = remote;
    }

    /** Without allRevisions, only the newest revision per fingerprint and date is selected and counted. */
    public Result importRemote(AppConfig config, boolean allRevisions) throws IOException {
        Map<String, Integer> sources = sources(config);
        Set<SourceDay> selected = new HashSet<>();
        int inserted = 0, skipped = 0;
        for (var revision : remote.revisions(config, sources.keySet())) {
            if (!allRevisions && !selected.add(new SourceDay(revision.fingerprint(), revision.date()))) continue;
            if (store.hasRemoteFile(revision.filename())) { skipped++; continue; }
            try {
                DailyStats day = revision.download().read();
                checkSchema(day, sources);
                if (store.importRemote(config, day, revision)) inserted++;
                else skipped++;
            } catch (IOException e) {
                throw new IOException("迁移远程每日统计失败（" + revision.date() + "）：" + e.getMessage());
            }
        }
        return new Result(inserted, skipped);
    }

    /** Legacy files are named YYYY-MM-DD.json. Keep the original source fingerprint, including pre-v2. */
    public Result importLocal(AppConfig config, Path cacheDirectory) throws IOException {
        if (Files.notExists(cacheDirectory, LinkOption.NOFOLLOW_LINKS)) return new Result(0, 0);
        if (!Files.isDirectory(cacheDirectory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("旧版缓存目录无效");
        Map<String, Integer> sources = sources(config);
        int inserted = 0, skipped = 0;
        try (var paths = Files.list(cacheDirectory)) {
            for (Path path : paths.filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}\\.json"))
                    .sorted().toList()) {
                String filename = path.getFileName().toString();
                try {
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 16_777_216)
                        throw new IOException();
                    byte[] bytes = Files.readAllBytes(path);
                    DailyStats day = DailyStats.decode(bytes, LocalDate.parse(filename.substring(0, 10)));
                    if (!sources.containsKey(day.sourceFingerprint)) { skipped++; continue; }
                    checkSchema(day, sources);
                    if (store.importLocal(config, day, sha256(bytes))) inserted++;
                    else skipped++;
                } catch (DateTimeException | IOException e) {
                    throw new IOException("迁移本地每日统计失败：" + filename);
                }
            }
        }
        return new Result(inserted, skipped);
    }

    private static void checkSchema(DailyStats day, Map<String, Integer> sources) throws IOException {
        if (day.schemaVersion != sources.get(day.sourceFingerprint)) throw new IOException("汇总版本与统计口径不匹配");
    }

    private static Map<String, Integer> sources(AppConfig config) throws IOException {
        String apiKey = P0Client.resolveApiKey(config);
        String original = config.p0Endpoint + "\n" + config.timezone + "\n" + config.p0TimeFormat + "\nstatus=2\n" + apiKey;
        return Map.of(StatsService.fingerprint(config, apiKey), DailyStats.BILLING_SCHEMA,
                StatsService.billingFingerprint(config, apiKey), DailyStats.BILLING_SCHEMA,
                StatsService.legacyFingerprint(config, apiKey), DailyStats.LEGACY_SCHEMA,
                sha256(original.getBytes(StandardCharsets.UTF_8)), DailyStats.LEGACY_SCHEMA);
    }

    private static String sha256(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("无法计算缓存数据源标识", e); }
    }
}
