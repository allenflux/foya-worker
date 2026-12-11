package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HourlyErrorReportTest {
    private static final ZonedDateTime START = ZonedDateTime.parse("2026-12-09T20:00:00Z");
    private static final String UUID = "f68af5b2-cd39-4d1e-8a94-49f96bb7d336";
    private static final String SUBTITLE = "generate_subtitle_render";

    @Test void reportsGroupedFailuresAndDistinctSignaturesAndShowsFullUuids() {
        List<JsonNode> rows = List.of(
                row(UUID, SUBTITLE).put("error_message", "RuntimeError: ffprobe exited 1 [hls @ 0xabc123] Invalid data found for " + UUID),
                row("f68af5b2-cd39-4d1e-b4b9-2561e3fff08d", SUBTITLE).put("errorMessage",
                        "RuntimeError: ffprobe exited 1 [hls @ 0xdef456] Invalid data found for f68af5b2-cd39-4d1e-b4b9-2561e3fff08d"),
                row("1", SUBTITLE).put("error", "RuntimeError: ffprobe exited 1: file not found"),
                row("2", SUBTITLE).put("error", "ConnectionError: Max retries exceeded (Connection refused on port 8000)"),
                row("3", SUBTITLE).put("error", "ConnectionError: Connection refused on port 8001"),
                row("4", SUBTITLE).put("error", "ConnectTimeout: HTTPConnectionPool timed out on first host"),
                row("5", SUBTITLE).put("error", "ConnectTimeout: HTTPConnectionPool timed out on second host"),
                row("6", "video_remove_watermark_bernini").put("error", "Maximum retries exceeded"));

        String report = build(new AppConfig(), rows);
        assertTrue(report.startsWith("AIAPI 数据异常监控｜最近 1 小时\n\n窗口: 2026-12-10 04:00 ~ 2026-12-10 05:00 (Shanghai)"));
        assertTrue(report.contains("失败总数: 8 / 错误签名数: 7"));
        assertTrue(report.contains("【按错误类型】\nffprobe 处理音频/视频失败: 3\nHTTP 连接被拒绝: 2\nHTTP 连接超时: 2\n重试次数达上限: 1"));
        assertTrue(report.contains("【按 task_type】\ngenerate_subtitle_render: 7\nvideo_remove_watermark_bernini: 1"));
        String samples = report.split("UUID / task_type / Workflow name / 错误类型 / 错误详情\n", 2)[1];
        assertEquals(5, samples.lines().count());
        assertTrue(samples.startsWith(UUID + " / " + SUBTITLE + " / 未提供名称 / ffprobe 处理音频/视频失败 / RuntimeError: ffprobe"));
        assertTrue(samples.contains("2 / " + SUBTITLE + " / 未提供名称 / HTTP 连接被拒绝"));
        assertTrue(samples.contains("4 / " + SUBTITLE + " / 未提供名称 / HTTP 连接超时"));
        assertTrue(samples.contains("6 / video_remove_watermark_bernini / 未提供名称 / 重试次数达上限"));
    }

    @Test void masksCredentialsLinksPayloadAndFramesInSamples(@TempDir Path directory) throws Exception {
        AppConfig config = new AppConfig();
        Path keyFile = Files.writeString(directory.resolve("p0-key.txt"), "private-file-api-key");
        config.p0ApiKeyFile = keyFile.toString();
        TelegramBotConfig bot = new TelegramBotConfig();
        bot.token = "123:private-configured-bot-token";
        config.telegramBots.add(bot);
        ObjectNode row = row(UUID, SUBTITLE).put("prompt", "private-task-prompt");
        row.putObject("error").put("message", """
                Traceback (most recent call last):
                  File "private-file-name", line 12, in run
                RuntimeError: ffprobe https://private-file.test/signed?sig=private-link-signature private-file-api-key 123:private-configured-bot-token
                Authorization: Bearer private-bearer-token
                Cookie: one=private-cookie-one; two=private-cookie-two
                payload: private-request-payload
                """).put("stack", "private-stack-object");

        String report = build(config, List.of(row));
        assertTrue(report.contains(UUID + " / " + SUBTITLE + " / 未提供名称 / ffprobe 处理音频/视频失败 / RuntimeError: ffprobe [链接已隐藏]"));
        assertFalse(report.contains("private-"), report);
    }

    @Test void reportsZeroFailuresAndCountsRowsWithoutInventingSignatures() {
        String empty = build(new AppConfig(), List.of());
        assertTrue(empty.endsWith("失败总数: 0 / 错误签名数: 0\n\n该窗口没有失败任务。"));

        ObjectNode missingUuid = row("", SUBTITLE);
        ObjectNode noDetail = row(UUID, SUBTITLE).put("error", "none").put("error_code", 0);
        ObjectNode codeOnly = row("1", SUBTITLE).put("error_code", "PROVIDER_ERROR");
        String report = build(new AppConfig(), List.of(missingUuid, noDetail, codeOnly));
        assertTrue(report.contains("失败总数: 3 / 错误签名数: 1"));
        assertEquals(List.of("1", UUID), sampleUuids(report));
        assertTrue(report.contains(UUID + " / " + SUBTITLE + " / 未提供名称 / 未提供错误详情"));
        assertTrue(report.contains("用完整 UUID 在「单条查询」打开任务详情。"));
    }

    @Test void samplesHighCountCategoriesThenFillsFromTheMostFrequentRemainingSignatures() {
        List<JsonNode> rows = List.of(
                row("missing-detail", SUBTITLE),
                row("dns", SUBTITLE).put("error", "NameResolutionError: failed to resolve upstream"),
                row("refused-rare", SUBTITLE).put("error", "Connection refused on port 9001"),
                row("ffprobe-alternative-1", SUBTITLE).put("error", "ffprobe: missing input file"),
                row("tls", SUBTITLE).put("error", "SSLHandshakeException"),
                row(UUID, SUBTITLE).put("error", "ffprobe: invalid media for " + UUID),
                row("refused-common-1", SUBTITLE).put("error", "Connection refused on port 9000"),
                row("34434421-99ab-46fa-a86f-0bde5858169a", SUBTITLE).put("error",
                        "ffprobe: invalid media for 34434421-99ab-46fa-a86f-0bde5858169a"),
                row("549e22a7-8fcf-4ebf-bb96-00b52233b3f8", SUBTITLE).put("error",
                        "ffprobe: invalid media for 549e22a7-8fcf-4ebf-bb96-00b52233b3f8"),
                row("refused-common-2", SUBTITLE).put("error", "Connection refused on port 9000"),
                row("ffprobe-alternative-2", SUBTITLE).put("error", "ffprobe: missing input file"));

        String report = build(new AppConfig(), rows);
        assertEquals(List.of(UUID, "refused-common-1", "dns", "tls", "ffprobe-alternative-1"), sampleUuids(report));
    }

    @Test void keepsTheStartAndCauseOfLongErrorsWithoutBreakingSurrogatePairs() {
        String start = "RuntimeError: ffprobe exited 1: ";
        String cause = "Invalid data found when processing input";
        String error = start + "a".repeat(145 - start.length()) + "🧪" + "m".repeat(300)
                + "🛠" + "b".repeat(72 - cause.length()) + cause;
        String report = build(new AppConfig(), List.of(row(UUID, SUBTITLE).put("error", error)));
        String excerpt = report.substring(report.indexOf(start));
        assertTrue(excerpt.startsWith(start));
        assertTrue(excerpt.contains("…"));
        assertTrue(excerpt.endsWith(cause));
        assertTrue(excerpt.length() <= 220);
        assertFalse(excerpt.codePoints().anyMatch(codePoint -> codePoint >= 0xD800 && codePoint <= 0xDFFF));
    }

    @Test void classifiesObservedNetworkSymptomsAndIncludesTheirChecks() {
        List<JsonNode> rows = List.of(
                row("1", SUBTITLE).put("error", "NameResolutionError: Failed to resolve upstream (Temporary failure in name resolution)"),
                row("2", SUBTITLE).put("error", "SSLCertVerificationError: certificate verify failed"),
                row("3", SUBTITLE).put("error", "OSError: [Errno 113] No route to host"),
                row("4", SUBTITLE).put("error", "ConnectionError: ('Connection aborted.', RemoteDisconnected())"),
                row("5", SUBTITLE).put("error", "ReadTimeout: HTTPConnectionPool: Read timed out"),
                row("6", SUBTITLE).put("error", "429 Client Error: Too Many Requests"),
                row("7", SUBTITLE).put("error", "HTTP/1.1 503 Service Unavailable"),
                row("8", SUBTITLE).put("error", "ProxyError: Tunnel connection failed"),
                row("9", SUBTITLE).put("error", "HTTPConnectionPool timed out"));
        String report = build(new AppConfig(), rows);
        String troubleshooting = report.split("【网络错误排查】\n", 2)[1].split("\n\n", 2)[0];
        List<String> labels = List.of("DNS 解析失败", "TLS 握手或证书失败", "网络或主机不可达", "HTTP 连接重置或断开",
                "HTTP 响应读取超时", "HTTP 429 限流", "HTTP 5xx 上游或网关错误", "代理连接失败", "网络请求超时（阶段未明确）");
        for (String label : labels) {
            assertTrue(report.contains(label + ": 1"), label);
            assertTrue(troubleshooting.contains(label + " · "), label);
        }
        assertFalse(troubleshooting.contains("HTTP 连接超时"));
    }

    @Test void separatesWorkflowNamesAndSuppliesOnlyBoundedAggregatesToAi() {
        AppConfig config = new AppConfig();
        config.workflowNames.put(SUBTITLE, "映射工作流");
        ObjectNode withExplicit = row(UUID, SUBTITLE).put("workflow_name", "字幕渲染（新版）").put("error", "ffprobe private-error-detail");
        ObjectNode withNested = row("1", SUBTITLE).put("error", "OSError: Connection refused");
        withNested.putObject("workflow").put("name", "字幕渲染（新版）");
        List<JsonNode> rows = new ArrayList<>(List.of(withExplicit, withNested,
                row("2", SUBTITLE).put("error", "OSError: no route to host"), row("3", "unknown_type"),
                row("4", "unsafe_type").put("workflow_name", UUID)));
        for (int i = 0; i < 30; i++) rows.add(row("test-" + i, "task_type_" + i).put("workflow_name", "工作流 " + i));

        HourlyErrorReport.Report report = HourlyErrorReport.build(config, START, START.plusHours(1), rows);
        assertTrue(report.text().contains("字幕渲染（新版）: 2"));
        assertTrue(report.text().contains("映射工作流: 1"));
        assertTrue(report.text().contains("未提供名称: 1"));
        assertTrue(report.text().contains(UUID + " / " + SUBTITLE + " / 字幕渲染（新版） / ffprobe"));
        assertTrue(report.text().contains("generate_subtitle_render: 3"));
        assertEquals(rows.size(), report.failureCount());

        Map<String, Object> metrics = report.metrics();
        JsonNode jsonMetrics = Json.MAPPER.valueToTree(metrics);
        assertEquals(20, jsonMetrics.path("taskTypes").size());
        assertEquals(20, jsonMetrics.path("workflowNames").size());
        assertEquals(20, jsonMetrics.path("errorTypesByTaskType").size());
        assertEquals("其余类型", jsonMetrics.path("workflowNames").get(19).path("name").asText());
        assertTrue(metrics.toString().contains("字幕渲染（新版）"));
        assertFalse(metrics.toString().contains(UUID));
        assertFalse(metrics.toString().contains("private-error-detail"));
    }

    @Test void marksUnavailableHourWithoutClaimingZeroFailures() {
        String report = HourlyErrorReport.unavailable(START, START.plusHours(1), "P0 请求超时\nhttps://private.test/path");
        assertTrue(report.contains("2026-12-10 04:00 ~ 2026-12-10 05:00 (Shanghai)"));
        assertTrue(report.contains("P0 读取失败，无法生成该小时的可靠统计。"));
        assertTrue(report.contains("读取失败原因: P0 请求超时"));
        assertFalse(report.contains("失败总数"));
        assertFalse(report.contains("private.test"));
    }

    private static ObjectNode row(String uuid, String taskType) {
        return Json.MAPPER.createObjectNode().put("uuid", uuid).put("task_type", taskType);
    }

    private static List<String> sampleUuids(String report) {
        String rows = report.split("UUID / task_type / Workflow name / 错误类型 / 错误详情\n", 2)[1];
        return rows.lines().map(row -> row.substring(0, row.indexOf(" / "))).toList();
    }

    private static String build(AppConfig config, List<JsonNode> rows) {
        return HourlyErrorReport.build(config, START, START.plusHours(1), rows).text();
    }
}
