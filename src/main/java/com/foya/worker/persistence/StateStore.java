package com.foya.worker.persistence;

import java.io.IOException;
import java.util.List;

/** A worker owns one snapshot of each document. Write after reading the initial snapshot. */
public interface StateStore {
    String CONFIG = "config.json";
    String DIRECTORY = "telegram-directory.json";
    String DAILY = "deliveries.json";
    String HOURLY_ERROR = "hourly-error-deliveries.json";
    String HOURLY_PENDING = "hourly-pending-deliveries.json";
    List<String> DOCUMENTS = List.of(CONFIG, DIRECTORY, DAILY, HOURLY_ERROR, HOURLY_PENDING);

    /** Returns null only when this document has never been saved. */
    byte[] read(String name) throws IOException;
    void write(String name, Object value) throws IOException;

    static void checkName(String name) {
        if (!DOCUMENTS.contains(name)) throw new IllegalArgumentException("未知的状态文档");
    }
}
