package com.foya.worker.persistence;

import com.foya.worker.Json;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** One instance per worker. Revisions prevent an old process from replacing a newer delivery ledger. */
public final class PostgresStateStore implements StateStore {
    private final JdbcTemplate jdbc;
    private final Map<String, Long> revisions = new HashMap<>();

    private final BooleanSupplier ownsDatabase;

    public PostgresStateStore(JdbcTemplate jdbc) {
        this(jdbc, () -> true);
    }

    public PostgresStateStore(JdbcTemplate jdbc, BooleanSupplier ownsDatabase) {
        this.jdbc = jdbc;
        this.ownsDatabase = ownsDatabase;
    }

    @Override public synchronized byte[] read(String name) throws IOException {
        StateStore.checkName(name);
        try {
            record Snapshot(String payload, long revision) {}
            Snapshot saved = jdbc.query("SELECT payload, revision FROM worker_state WHERE name = ?",
                    rows -> rows.next() ? new Snapshot(rows.getString(1), rows.getLong(2)) : null, name);
            // An incidental read must not re-authorize a stale writer after a conflict.
            if (saved == null) {
                revisions.putIfAbsent(name, 0L);
                return null;
            }
            StateDocuments.validate(name, saved.payload());
            revisions.putIfAbsent(name, saved.revision());
            return saved.payload().getBytes(StandardCharsets.UTF_8);
        } catch (DataAccessException ignored) {
            throw new IOException("数据库状态读取失败：" + name);
        }
    }

    @Override public synchronized void write(String name, Object value) throws IOException {
        StateStore.checkName(name);
        // Do not attempt Telegram delivery if this instance has already lost its database session.
        if (!ownsDatabase.getAsBoolean()) throw new IOException("数据库锁已断开，暂停状态写入和投递。");
        long expected = revisions.getOrDefault(name, 0L);
        int changed;
        try {
            String json = Json.MAPPER.writeValueAsString(value);
            changed = expected == 0 ? insert(name, json) : jdbc.update("""
                    UPDATE worker_state SET payload = CAST(? AS json), revision = revision + 1, updated_at = CURRENT_TIMESTAMP
                    WHERE name = ? AND revision = ?
                    """, statement -> {
                statement.setString(1, json);
                statement.setString(2, name);
                statement.setLong(3, expected);
            });
        } catch (DataAccessException | IOException ignored) {
            throw new IOException("数据库状态保存失败：" + name);
        }
        if (changed != 1) throw new IOException("数据库状态已变更，拒绝覆盖，请重启服务：" + name);
        revisions.put(name, expected + 1);
    }

    // Bind JSON directly to avoid including secrets in Spring JDBC argument trace logs.
    private int insert(String name, String json) {
        return jdbc.update("""
                INSERT INTO worker_state (name, payload) VALUES (?, CAST(? AS json)) ON CONFLICT (name) DO NOTHING
                """, statement -> {
            statement.setString(1, name);
            statement.setString(2, json);
        });
    }

    /** Run before constructing worker components. Existing PostgreSQL documents always win. */
    public synchronized int importLegacy(Path directory) throws IOException {
        return importLegacy(directory, null);
    }

    public synchronized int importLegacy(Path directory, String sourceDigest) throws IOException {
        var source = new FileStateStore(directory);
        Map<String, String> documents = new LinkedHashMap<>();
        for (String name : DOCUMENTS) {
            byte[] bytes = source.read(name);
            if (bytes == null) continue;
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            StateDocuments.validate(name, json);
            documents.put(name, json);
        }
        if (documents.isEmpty()) throw new IOException("迁移目录中没有找到旧版状态文档。");

        var transaction = new TransactionTemplate(new JdbcTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        try {
            return transaction.execute(status -> {
                int inserted = 0;
                for (var document : documents.entrySet()) inserted += insert(document.getKey(), document.getValue());
                if (sourceDigest != null && jdbc.update(
                        "UPDATE legacy_import SET source_digest = ? WHERE singleton", sourceDigest) != 1)
                    throw new IllegalStateException("找不到导入记录，拒绝导入。");
                return inserted;
            });
        } catch (DataAccessException | TransactionException ignored) {
            throw new IOException("旧版状态迁移事务失败，请核对数据库后重新执行迁移。");
        }
    }
}
