package com.foya.worker;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

final class HourlyPendingReport {
    static final String TITLE = "AIAPI 当前 Pending 任务统计";
    static final String TRIAL_HEADING = "【小时 Pending · 试发】";
    static final String TOTAL_LABEL = "Pending 总数: ";
    private static final String TYPE_HEADING = "【按 task_type】";
    private static final String MISSING_TYPE = "未提供类型";
    private static final Pattern CONTROL_CHARACTERS = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]+");
    private static final DateTimeFormatter SNAPSHOT_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withZone(HourlyErrorReport.SHANGHAI);

    record Report(String text, long pendingCount, Map<String, Long> byTaskType) {}

    private HourlyPendingReport() {}

    static Report build(Instant asOf, Map<String, Long> byTaskType) {
        Map<String, Long> counts = new HashMap<>();
        long pendingCount = 0;
        for (var entry : byTaskType.entrySet()) {
            long count = entry.getValue();
            if (count < 0) throw new IllegalArgumentException("Pending 任务数量不能为负数。");
            pendingCount = Math.addExact(pendingCount, count);
            counts.merge(taskTypeLabel(entry.getKey()), count, Math::addExact);
        }

        Map<String, Long> sorted = new LinkedHashMap<>();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));

        StringBuilder text = new StringBuilder(header(asOf)).append("\n\n").append(TOTAL_LABEL).append(pendingCount);
        if (!sorted.isEmpty()) {
            text.append("\n\n").append(TYPE_HEADING);
            sorted.forEach((label, count) -> text.append('\n').append(label).append(": ").append(count));
        }
        return new Report(text.toString(), pendingCount, Collections.unmodifiableMap(sorted));
    }

    static String unavailable(Instant asOf, String safeReason) {
        String message = header(asOf) + "\n\nPending 统计未完成，暂时无法核实当天创建且仍在处理的任务总数。";
        if (safeReason == null || safeReason.isBlank()) return message;
        return message + "\n查询失败原因: " + safeReason.strip();
    }

    private static String taskTypeLabel(String type) {
        if (type == null) return MISSING_TYPE;
        String label = CONTROL_CHARACTERS.matcher(type).replaceAll(" ").strip();
        return label.isBlank() ? MISSING_TYPE : label;
    }

    private static String header(Instant asOf) {
        var start = asOf.atZone(HourlyErrorReport.SHANGHAI).toLocalDate().atStartOfDay(HourlyErrorReport.SHANGHAI);
        return TITLE + "\n\n统计时间: " + SNAPSHOT_TIME.format(asOf) + "｜北京时间"
                + "\n任务创建时间: " + SNAPSHOT_TIME.format(start) + " 起";
    }
}
