package com.foya.worker.persistence;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;

/**
 * One live owner per database, including offline imports. The delivery queue and Telegram
 * offsets are process-local snapshots. A job-level timer lock would allow two stale readers.
 * Use a dedicated session: returning a session lock to a pool would leak it on context close.
 */
public final class WorkerLock implements AutoCloseable {
    private final Connection session;

    public WorkerLock(DataSourceProperties properties) throws SQLException {
        session = DriverManager.getConnection(properties.determineUrl(),
                properties.determineUsername(), properties.determinePassword());
        try (var statement = session.createStatement();
             var result = statement.executeQuery("SELECT pg_try_advisory_lock(1619112273, 1)")) {
            if (!result.next() || !result.getBoolean(1))
                throw new IllegalStateException("该数据库已有运行中的 worker 或迁移进程。");
        } catch (SQLException | RuntimeException e) {
            session.close();
            throw e;
        }
    }

    public synchronized boolean valid() {
        try { return session.isValid(3); }
        catch (SQLException e) { return false; }
    }

    @Override public void close() throws SQLException {
        session.close();
    }
}
