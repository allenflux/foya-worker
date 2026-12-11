package com.foya.worker;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HourlyPendingReportTest {
    private static final Instant AS_OF = Instant.parse("2026-12-09T16:03:27Z");

    @Test void showsTheBeijingDayCutoffAndAllTaskTypesByCountThenName() {
        var report = HourlyPendingReport.build(AS_OF, Map.of(
                "video_remove_watermark", 18L, "generate_subtitle", 18L, "", 4L, "\t", 2L));
        assertEquals(42, report.pendingCount());
        assertEquals(List.of("generate_subtitle", "video_remove_watermark", "未提供类型"), List.copyOf(report.byTaskType().keySet()));
        assertEquals(Map.of("generate_subtitle", 18L, "video_remove_watermark", 18L, "未提供类型", 6L), report.byTaskType());
        assertEquals("""
                AIAPI 当前 Pending 任务统计

                统计时间: 2026-12-10 00:03:27｜北京时间
                任务创建时间: 2026-12-10 00:00:00 起

                Pending 总数: 42

                【按 task_type】
                generate_subtitle: 18
                video_remove_watermark: 18
                未提供类型: 6""", report.text());
    }

    @Test void zeroAndUnavailableHaveDifferentMeanings() {
        var empty = HourlyPendingReport.build(AS_OF, Map.of());
        assertEquals(0, empty.pendingCount());
        assertTrue(empty.byTaskType().isEmpty());
        assertTrue(empty.text().contains("Pending 总数: 0"));
        assertFalse(empty.text().contains("【按 task_type】"));
        String unavailable = HourlyPendingReport.unavailable(AS_OF, "P0 建立连接超时");
        assertTrue(unavailable.contains("Pending 统计未完成"));
        assertTrue(unavailable.contains("任务创建时间: 2026-12-10 00:00:00 起"));
        assertTrue(unavailable.contains("查询失败原因: P0 建立连接超时"));
        assertFalse(unavailable.contains("Pending 总数: "));
    }
}
