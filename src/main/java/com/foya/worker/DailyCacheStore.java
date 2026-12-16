package com.foya.worker;

import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Persistent source-day storage. Implementations must not store credentials or raw tasks. */
public interface DailyCacheStore {
    DailyStats read(AppConfig config, LocalDate day, String fingerprint) throws IOException;
    void write(AppConfig config, DailyStats day) throws IOException;
    List<DailyStats> list(AppConfig config, String fingerprint) throws IOException;
    default List<LocalDate> dates(AppConfig config, String fingerprint) throws IOException {
        return list(config, fingerprint).stream().map(day -> LocalDate.parse(day.date)).toList();
    }

    /** Opaque identifiers for the current revision of each day. Empty values require a fresh read. */
    default Map<LocalDate, String> versions(AppConfig config, String fingerprint) throws IOException {
        Map<LocalDate, String> versions = new LinkedHashMap<>();
        for (DailyStats day : list(config, fingerprint))
            if (fingerprint.equals(day.sourceFingerprint)) versions.put(LocalDate.parse(day.date), "");
        return versions;
    }
}
