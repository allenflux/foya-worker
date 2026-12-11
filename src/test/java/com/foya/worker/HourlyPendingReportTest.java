package com.foya.worker;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class HourlyPendingReportTest {
    private static final Instant AS_OF = Instant.parse("2026-12-10T00:03:27Z");

    @Test void showsOnlyTheCurrentTotalAndBeijingSnapshotTime() {
        var report = HourlyPendingReport.build(AS_OF, 42);
        assertEquals(42, report.pendingCount());
        assertEquals("""
                AIAPI 当前 Pending 任务统计

                统计时间: 2026-12-10 08:03:27｜北京时间

                Pending 总数: 42""", report.text());
    }

    @Test void zeroAndUnavailableHaveDifferentMeanings() {
        var empty = HourlyPendingReport.build(AS_OF, 0);
        assertEquals(0, empty.pendingCount());
        assertTrue(empty.text().contains("Pending 总数: 0"));
        String unavailable = HourlyPendingReport.unavailable(AS_OF, "P0 建立连接超时");
        assertTrue(unavailable.contains("Pending 统计未完成"));
        assertTrue(unavailable.contains("查询失败原因: P0 建立连接超时"));
        assertFalse(unavailable.contains("Pending 总数: "));
    }
}
