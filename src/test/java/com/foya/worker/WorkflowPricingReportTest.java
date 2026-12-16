package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowPricingReportTest {
    @Test void reportsKnownAmountsAndRangesWithExplicitCoverage() {
        AppConfig config = config();
        config.taskTypePrices.put("task-flat", new BigDecimal("999"));
        DailyStats day = day(
                bucket("direct", "physical-generic", 2, billing("task-flat", "", "", "0", 0, "0", 0, "0", 0)),
                bucket("direct", "physical-generic", 4, billing("images", "M", "", "7", 3, "0", 0, "0", 0)),
                bucket("direct", "physical-generic", 3, billing("video", "", "", "0", 0, "12.5", 3, "0", 0)),
                bucket("direct", "physical-generic", 3, billing("audio", "", "", "0", 0, "0", 0, "2.5", 2)),
                bucket("direct", "physical-generic", 1, billing("video", "", "720p", "0", 0, "100", 1, "0", 0)),
                bucket("direct", "task-flat", 1, billing("unknown", "", "", "0", 0, "0", 0, "0", 0)),
                new DailyStats.Bucket("legacy", "task-flat", 2, new BigDecimal("999"), 0),
                bucket("direct", "physical-generic", 2, billing("images", "M", "", "0", 0, "0", 0, "0", 0)));
        var report = new ReportService().build(config, List.of(day));
        assertAmount("5.80", report.amountEstimate().low());
        assertAmount("8.30", report.amountEstimate().high());
        assertEquals(10, report.amountEstimate().pricedCount());
        assertEquals(18, report.amountEstimate().totalCount());
        assertEquals("count", report.channelsBy());
        assertTrue(report.text().contains("区间预估合计（元）：6–8（覆盖 10/18 单）"));
        assertTrue(report.text().contains("视频生产｜4｜22.2%｜1–4（覆盖 3/4 单）"));
        assertTrue(report.text().contains("8 单缺少适用价格或计费用量"));
        assertTrue(report.workflows().stream().anyMatch(row -> row.name().equals("图片生产") && row.count() == 6));
        assertTrue(report.workflows().stream().anyMatch(row -> row.name().equals("视频生产") && row.count() == 4));

        JsonNode json = Json.MAPPER.valueToTree(WorkerService.response(report));
        assertEquals("workflow_price_rule", json.path("amountSource").asText());
        assertEquals("CNY", json.path("amountCurrency").asText());
        assertEquals("2026-12-11", json.path("amountPriceDate").asText());
        assertTrue(json.path("totalFee").isNull());
        assertTrue(json.path("latestFee").isNull());
        assertTrue(json.path("days").get(0).path("fee").isNull());
        assertFalse(json.path("feeComplete").asBoolean());
        assertEquals(json.path("amountEstimate"), json.path("latestAmountEstimate"));
        assertEquals(json.path("amountEstimate"), json.path("days").get(0).path("amountEstimate"));
        JsonNode legacy = json.path("channels").get(1).path("amountEstimate");
        assertTrue(legacy.path("low").isNull());
        assertEquals(0, legacy.path("pricedCount").asLong());
        assertEquals(2, legacy.path("totalCount").asLong());
        assertAmount("999", day.buckets.getFirst().fee());
    }

    @Test void fullyCoveredExactTotalsPopulateLegacyAmountsIncludingFreeTasks() {
        AppConfig config = config();
        config.workflowPriceRules.put("free", rule("免费项", "per_task", "single", "0"));
        DailyStats day = day(
                bucket("paid", "physical-generic", 2, billing("video", "", "1080p", "0", 0, "2.25", 2, "0", 0)),
                bucket("free", "physical-generic", 3, billing("free", "", "", "0", 0, "0", 0, "0", 0)));
        var report = new ReportService().build(config, List.of(day));
        JsonNode json = Json.MAPPER.valueToTree(WorkerService.response(report));
        assertEquals("fee", report.channelsBy());
        assertTrue(json.path("feeComplete").asBoolean());
        assertAmount("0.675", json.path("totalFee").decimalValue());
        assertAmount("0", json.path("channels").get(1).path("fee").decimalValue());
        assertEquals(3, json.path("channels").get(1).path("amountEstimate").path("pricedCount").asLong());
    }

    @Test void rangeRemainsARangeEvenWithCompletePricingCoverage() {
        var report = new ReportService().build(config(), List.of(day(
                bucket("paid", "physical-generic", 3, billing("video", "", "", "0", 0, "2.25", 3, "0", 0)))));
        JsonNode json = Json.MAPPER.valueToTree(WorkerService.response(report));
        assertEquals(3, json.path("amountEstimate").path("pricedCount").asLong());
        assertEquals(3, json.path("amountEstimate").path("totalCount").asLong());
        assertTrue(json.path("totalFee").isNull());
        assertEquals("count", json.path("channelsBy").asText());
        assertAmount("0.225", json.path("amountEstimate").path("low").decimalValue());
        assertAmount("0.675", json.path("amountEstimate").path("high").decimalValue());
        assertTrue(report.text().contains("区间预估合计（元）：0–1\n"));
    }

    @Test void matchingRoundedBoundsDisplayOnceWithoutChangingUnderlyingRange() {
        var report = new ReportService().build(config(), List.of(day(
                bucket("paid", "physical-generic", 1, billing("video", "", "", "0", 0, "1", 1, "0", 0)))));
        assertAmount("0.10", report.amountEstimate().low());
        assertAmount("0.30", report.amountEstimate().high());
        assertNull(report.amountEstimate().exactFee());
        assertTrue(report.text().contains("区间预估合计（元）：0\n"));
        assertFalse(report.text().contains("0–0"));
    }

    @Test void legacyBucketsDoNotAcquireWorkflowPricesFromTheTaskType() {
        AppConfig config = config();
        config.taskTypePrices.put("task-flat", new BigDecimal("999"));
        DailyStats day = day(new DailyStats.Bucket("legacy", "task-flat", 2, new BigDecimal("999"), 0));
        JsonNode json = Json.MAPPER.valueToTree(WorkerService.response(new ReportService().build(config, List.of(day))));
        assertEquals("workflow_price_rule", json.path("amountSource").asText());
        assertTrue(json.path("amountEstimate").path("low").isNull());
        assertTrue(json.path("amountEstimate").path("high").isNull());
        assertEquals(0, json.path("amountEstimate").path("pricedCount").asLong());
        assertEquals(2, json.path("amountEstimate").path("totalCount").asLong());
        assertTrue(json.path("totalFee").isNull());
    }

    @Test void validatesUnitTierCombinationsAndAllowsFreePricing() throws Exception {
        AppConfig config = config();
        config.workflowPriceRules.put("free", rule("免费项", "per_task", "single", "0"));
        config.validate();
        assertThrows(IllegalArgumentException.class, () -> WorkflowPricing.validateRules(
                Map.of("video", rule("视频", "per_output_second", "L", "1"))));
        assertThrows(IllegalArgumentException.class, () -> WorkflowPricing.validateRules(
                Map.of("images", rule("图片", "per_image", "M", "0.1234567890123"))));
        assertThrows(IllegalArgumentException.class, () -> WorkflowPricing.validateRules(
                Map.of("audio", rule("音频", "per_input_audio_second", "single", "-1"))));
    }

    private static AppConfig config() {
        AppConfig config = new AppConfig();
        config.reportDays = 1;
        config.amountsEnabled = true;
        config.workflowPriceDate = "2026-12-11";
        config.workflowPriceRules.put("task-flat", rule("按任务计费", "per_task", "single", "1.20"));
        config.workflowPriceRules.put("images", rule("图片生产", "per_image", "S", "0.10", "M", "0.20", "L", "0.40"));
        config.workflowPriceRules.put("video", rule("视频生产", "per_output_second", "480p", "0.10", "1080p", "0.30"));
        config.workflowPriceRules.put("audio", rule("音频处理", "per_input_audio_second", "single", "0.30"));
        return config;
    }

    private static WorkflowPricing.Rule rule(String name, String unit, String... prices) {
        var tiers = new java.util.LinkedHashMap<String, BigDecimal>();
        for (int i = 0; i < prices.length; i += 2) tiers.put(prices[i], new BigDecimal(prices[i + 1]));
        return new WorkflowPricing.Rule(name, unit, tiers);
    }

    private static DailyStats.Billing billing(String name, String imageTier, String videoTier,
                                              String images, long imageCount, String output, long outputCount,
                                              String audio, long audioCount) {
        return new DailyStats.Billing(name, imageTier, videoTier, new BigDecimal(images), imageCount,
                new BigDecimal(output), outputCount, new BigDecimal(audio), audioCount);
    }

    private static DailyStats.Bucket bucket(String channel, String type, long count, DailyStats.Billing billing) {
        return new DailyStats.Bucket(channel, type, count, new BigDecimal("999"), 0, billing);
    }

    private static DailyStats day(DailyStats.Bucket... buckets) {
        DailyStats day = new DailyStats();
        day.date = "2026-12-10";
        day.buckets.addAll(List.of(buckets));
        day.totalCount = day.buckets.stream().mapToLong(DailyStats.Bucket::count).sum();
        return day;
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "actual amount: " + actual);
    }
}
