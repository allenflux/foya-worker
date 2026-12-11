package com.foya.worker;

import java.time.Instant;
import java.time.format.DateTimeFormatter;

final class HourlyPendingReport {
    static final String TITLE = "AIAPI 当前 Pending 任务统计";
    static final String TRIAL_HEADING = "【小时 Pending · 试发】";
    static final String TOTAL_LABEL = "Pending 总数: ";
    private static final DateTimeFormatter SNAPSHOT_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withZone(HourlyErrorReport.SHANGHAI);

    record Report(String text, long pendingCount) {}

    private HourlyPendingReport() {}

    static Report build(Instant asOf, long pendingCount) {
        return new Report(header(asOf) + "\n\n" + TOTAL_LABEL + pendingCount, pendingCount);
    }

    static String unavailable(Instant asOf, String safeReason) {
        String message = header(asOf) + "\n\nPending 统计未完成，暂时无法核实当前任务总数。";
        if (safeReason == null || safeReason.isBlank()) return message;
        return message + "\n查询失败原因: " + safeReason.strip();
    }

    private static String header(Instant asOf) {
        return TITLE + "\n\n统计时间: " + SNAPSHOT_TIME.format(asOf) + "｜北京时间";
    }
}
