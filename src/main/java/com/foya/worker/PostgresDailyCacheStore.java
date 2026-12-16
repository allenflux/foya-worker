package com.foya.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** PostgreSQL is authoritative. An optional upload is a best-effort copy of a successful pull. */
public final class PostgresDailyCacheStore implements DailyCacheStore {
    private static final Logger LOG = LoggerFactory.getLogger(PostgresDailyCacheStore.class);
    private final JdbcTemplate jdbc;
    private final RemoteDailyCacheStore mirror;

    public PostgresDailyCacheStore(JdbcTemplate jdbc) { this(jdbc, null); }

    public PostgresDailyCacheStore(JdbcTemplate jdbc, RemoteDailyCacheStore mirror) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.mirror = mirror;
    }

    @Override public void write(AppConfig config, DailyStats day) throws IOException {
        if (!insert(config, day, null, null, null)) throw new IOException("PostgreSQL 每日统计版本冲突");
        if (mirror != null) {
            try { mirror.write(config, day); }
            catch (IOException | RuntimeException e) {
                LOG.warn("{} 的统计已保存到 PostgreSQL，但远程副本上传失败", day.date);
            }
        }
    }

    boolean hasRemoteFile(String filename) throws IOException {
        return database(() -> jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM daily_stats WHERE remote_file = ?)",
                Boolean.class, filename));
    }

    boolean importRemote(AppConfig config, DailyStats day, RemoteDailyCacheStore.Revision revision) throws IOException {
        return insert(config, day, revision.filename(), revision.version(), null);
    }

    boolean importLocal(AppConfig config, DailyStats day, String digest) throws IOException {
        return insert(config, day, null, null, digest);
    }

    private boolean insert(AppConfig config, DailyStats day, String remoteFile, Long remoteVersion,
                           String localDigest) throws IOException {
        day.validate();
        if (!config.timezone.equals(day.timezone)) throw new IOException("每日缓存与数据源时区不匹配");
        String payload = Json.MAPPER.writerFor(DailyStats.class).writeValueAsString(day);
        return database(() -> jdbc.update("""
                INSERT INTO daily_stats (source_fingerprint, stat_date, fetched_at, remote_file,
                                         remote_version, local_digest, payload)
                VALUES (?, ?, ?, ?, ?, ?, CAST(? AS json))
                ON CONFLICT DO NOTHING
                """, statement -> {
            statement.setString(1, day.sourceFingerprint);
            statement.setObject(2, LocalDate.parse(day.date));
            statement.setObject(3, Instant.parse(day.fetchedAt).atOffset(ZoneOffset.UTC));
            statement.setString(4, remoteFile);
            statement.setObject(5, remoteVersion, Types.BIGINT);
            statement.setString(6, localDigest);
            statement.setString(7, payload);
        })) == 1;
    }

    @Override public DailyStats read(AppConfig config, LocalDate date, String fingerprint) throws IOException {
        List<byte[]> values = database(() -> jdbc.query("""
                SELECT payload FROM current_daily_stats WHERE source_fingerprint = ? AND stat_date = ?
                """, (rs, row) -> rs.getBytes(1), fingerprint, date));
        return values.isEmpty() ? null : DailyStats.decode(values.getFirst(), date, fingerprint);
    }

    @Override public List<DailyStats> list(AppConfig config, String fingerprint) throws IOException {
        var rows = database(() -> jdbc.query("""
                SELECT stat_date, payload FROM current_daily_stats WHERE source_fingerprint = ? ORDER BY stat_date DESC
                """, (rs, row) -> Map.entry(rs.getObject(1, LocalDate.class), rs.getBytes(2)), fingerprint));
        List<DailyStats> days = new ArrayList<>(rows.size());
        for (var row : rows) days.add(DailyStats.decode(row.getValue(), row.getKey(), fingerprint));
        return days;
    }

    @Override public Map<LocalDate, String> versions(AppConfig config, String fingerprint) throws IOException {
        return database(() -> jdbc.query("""
                SELECT stat_date, revision FROM current_daily_stats WHERE source_fingerprint = ? ORDER BY stat_date DESC
                """, rs -> {
            Map<LocalDate, String> versions = new LinkedHashMap<>();
            while (rs.next()) versions.put(rs.getObject(1, LocalDate.class), rs.getString(2));
            return versions;
        }, fingerprint));
    }

    @Override public List<LocalDate> dates(AppConfig config, String fingerprint) throws IOException {
        return List.copyOf(versions(config, fingerprint).keySet());
    }

    private static <T> T database(Supplier<T> operation) throws IOException {
        try { return operation.get(); }
        catch (DataAccessException e) {
            // Driver errors can contain the row, and job messages are visible in the API.
            throw new IOException("PostgreSQL 每日统计读写失败");
        }
    }
}
