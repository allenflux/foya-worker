package com.foya.worker;

import java.io.IOException;
import java.time.*;
import java.util.*;

/** A read-only projection of complete daily summaries, independent of report aliases and prices. */
final class TaskWorkflows {
    record Entry(String taskType, String workflowName, String lastSeenDate) {}
    record Unresolved(String taskType, String lastSeenDate) {}
    record Snapshot(String throughDate, List<Entry> entries, List<Unresolved> unresolved) {
        Map<String, String> names() {
            Map<String, String> names = new LinkedHashMap<>();
            for (Entry entry : entries) names.put(entry.taskType, entry.workflowName);
            return names;
        }
    }

    private record Revision(String fingerprint, String version) {}
    private record Day(Revision revision, Map<String, String> names) {}
    private final DailyCacheStore store;
    private final NavigableMap<LocalDate, Day> days = new TreeMap<>();
    private String source;
    private Snapshot snapshot;

    TaskWorkflows(DailyCacheStore store) { this.store = store; }

    synchronized Snapshot read(AppConfig config) throws IOException {
        // Pre-billing fingerprints contain no workflow names.
        String apiKey = P0Client.resolveApiKey(config);
        String fingerprint = StatsService.fingerprint(config, apiKey);
        String billing = StatsService.billingFingerprint(config, apiKey);
        String key = config.cacheUploadUrl + "|" + fingerprint;
        if (!key.equals(source)) {
            days.clear();
            snapshot = null;
            source = key;
        }
        ZoneId zone = ZoneId.of(config.timezone);
        LocalDate today = LocalDate.now(zone);
        Map<LocalDate, Revision> versions = new HashMap<>();
        store.versions(config, billing).forEach((date, version) -> versions.put(date, new Revision(billing, version)));
        store.versions(config, fingerprint).forEach((date, version) -> versions.put(date, new Revision(fingerprint, version)));
        if (days.keySet().removeIf(date -> !date.isBefore(today) || !versions.containsKey(date))) snapshot = null;
        for (var file : versions.entrySet()) {
            LocalDate date = file.getKey();
            if (!date.isBefore(today)) continue;
            Day cached = days.get(date);
            Revision revision = file.getValue();
            if (cached != null && !revision.version.isEmpty() && revision.equals(cached.revision)) continue;
            snapshot = null;
            DailyStats day = store.read(config, date, revision.fingerprint);
            if (day == null) throw new IOException("无法读取 " + date + " 的工作流汇总，请刷新重试。");
            if (!revision.fingerprint.equals(day.sourceFingerprint) || !date.toString().equals(day.date)
                    || !config.timezone.equals(day.timezone) || day.schemaVersion != DailyStats.BILLING_SCHEMA) {
                days.remove(date);
                continue;
            }
            days.put(date, new Day(revision, fingerprint.equals(day.sourceFingerprint)
                    ? allStatusNames(day, zone) : billingNames(day, zone)));
        }
        if (snapshot == null) snapshot = mergeDays();
        return snapshot;
    }

    private Snapshot mergeDays() {
        // Merge by source date, never download time. A re-pulled day replaces its whole projection.
        Map<String, Entry> latest = new TreeMap<>();
        days.descendingMap().forEach((date, day) -> day.names.forEach((type, name) ->
                latest.computeIfAbsent(type, ignored -> new Entry(type, name, date.toString()))));
        List<Entry> entries = new ArrayList<>();
        List<Unresolved> unresolved = new ArrayList<>();
        for (Entry entry : latest.values()) {
            if (entry.workflowName.isEmpty()) unresolved.add(new Unresolved(entry.taskType, entry.lastSeenDate));
            else entries.add(entry);
        }
        return new Snapshot(days.isEmpty() ? null : days.lastKey().toString(), List.copyOf(entries), List.copyOf(unresolved));
    }

    private static Map<String, String> allStatusNames(DailyStats day, ZoneId zone) throws IOException {
        // Non-successful observations legitimately have no corresponding billing bucket.
        if (day.latestWorkflows == null) throw new IOException(day.date + " 的工作流记录缺失，请重新拉取该日。");
        Map<String, String> names = new HashMap<>();
        for (var pair : day.latestWorkflows.entrySet()) {
            var observation = pair.getValue();
            if (pair.getKey().isBlank() || observation == null || observation.workflowName() == null
                    || observation.workflowName().isBlank() || !matchesDate(observation.createdAt(), day.date, zone))
                throw new IOException(day.date + " 的工作流记录无效，请重新拉取该日。");
            names.put(pair.getKey(), observation.workflowName());
        }
        return names;
    }

    private static Map<String, String> billingNames(DailyStats day, ZoneId zone) throws IOException {
        Map<String, Set<String>> candidates = new HashMap<>();
        for (var bucket : day.buckets) {
            String name = bucket.billing().workflowName();
            if (!bucket.taskType().isBlank() && !name.isBlank())
                candidates.computeIfAbsent(bucket.taskType(), ignored -> new HashSet<>()).add(name);
        }
        Map<String, String> names = new HashMap<>();
        for (var pair : candidates.entrySet()) {
            String type = pair.getKey();
            Set<String> values = pair.getValue();
            var observation = day.latestWorkflows == null ? null : day.latestWorkflows.get(type);
            if (observation == null) {
                // Older aggregates have no ordering within a day. Do not guess from counts or sort order.
                names.put(type, values.size() == 1 ? values.iterator().next() : "");
            } else {
                if (!values.contains(observation.workflowName()) || !matchesDate(observation.createdAt(), day.date, zone))
                    throw new IOException(day.date + " 的工作流记录与每日汇总不符，请重新拉取该日。");
                names.put(type, observation.workflowName());
            }
        }
        return names;
    }

    private static boolean matchesDate(String time, String date, ZoneId zone) {
        if (time == null) return false;
        try { return Instant.parse(time).atZone(zone).toLocalDate().toString().equals(date); }
        catch (DateTimeException e) { return false; }
    }
}
