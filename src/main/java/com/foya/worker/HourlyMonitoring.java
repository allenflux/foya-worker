package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.foya.worker.delivery.DeliveryTargets;
import com.foya.worker.persistence.StateStore;
import static com.foya.worker.delivery.DeliveryTargets.*;
import java.io.IOException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Independent error and pending windows, each with its own durable delivery ledger. */
final class HourlyMonitoring {
    private final StateStore state;
    private final JobManager jobs;
    private final ConfigStore configs;
    private final TelegramClient telegram;
    private final DeliveryTargets recipients;
    private final LlmClient llm;

    HourlyMonitoring(StateStore state, JobManager jobs, ConfigStore configs, TelegramClient telegram,
                     DeliveryTargets recipients, LlmClient llm) throws IOException {
        this.state = state;
        this.jobs = jobs;
        this.configs = configs;
        this.telegram = telegram;
        this.recipients = recipients;
        this.llm = llm;
        hourlyErrors = new HourlyMonitor(HourlyKind.ERROR);
        hourlyPending = new HourlyMonitor(HourlyKind.PENDING);
    }

    private final HourlyMonitor hourlyErrors;
    private final HourlyMonitor hourlyPending;
    private enum HourlyKind {
        ERROR("error", "小时错误", "小时异常监控", "小时错误监控", "failureCount"),
        PENDING("pending", "小时 Pending", "小时 Pending", "小时 Pending", "pendingCount");

        final String key;
        final String summaryName;
        final String logName;
        final String testName;
        final String countField;

        HourlyKind(String key, String summaryName, String logName, String testName, String countField) {
            this.key = key;
            this.summaryName = summaryName;
            this.logName = logName;
            this.testName = testName;
            this.countField = countField;
        }

        boolean enabled(AppConfig config) {
            return this == ERROR ? config.hourlyErrorEnabled : config.hourlyPendingEnabled;
        }

        long revision(ConfigStore configs) {
            return this == ERROR ? configs.hourlyScheduleRevision() : configs.hourlyPendingScheduleRevision();
        }
    }
    private record HourlyDeliveries(long windowEnd, Map<String,String> recipients) {}
    private record HourlyPreview(Instant expiresAt, String text, Set<String> attemptedTargets) {}
    private record HourlyReportContent(String text, long count, Map<String, Long> byTaskType) {}
    private static final int MAX_HOURLY_PREVIEWS = 20;
    private static final Duration HOURLY_PREVIEW_TTL = Duration.ofMinutes(10);
    private final String hourlyTargetSalt = UUID.randomUUID().toString();
    private static final Duration HOURLY_TRIGGER_TOLERANCE = Duration.ofSeconds(15);
    private static final Duration HOURLY_RETRY_DELAY = Duration.ofMinutes(5);
    private static final class HourlyWindow {
        final ZonedDateTime end;
        final AppConfig sourceConfig;
        final Set<String> recipients;
        final long scheduleRevision;
        Instant retryAt = Instant.MIN;
        int attempts;

        HourlyWindow(ZonedDateTime end, AppConfig sourceConfig, Set<String> recipients, long scheduleRevision) {
            this.end = end;
            this.sourceConfig = sourceConfig;
            this.recipients = recipients;
            this.scheduleRevision = scheduleRevision;
        }
    }
    private final TaskQueryService hourlyTasks = new TaskQueryService(Duration.ofMinutes(2));

    private String hourlyTargetId(DeliveryTarget target) {
        return digest(hourlyTargetSalt + "\n" + recipientKey(target.config(), HourlyErrorReport.SHANGHAI.getId()));
    }
    public Map<String,Object> hourlyErrorTargets() {
        return Map.of("targets", recipients.targets(configs.snapshot()).stream().map(target -> Map.of(
                "id", hourlyTargetId(target), "botName", target.bot().name,
                "chatId", target.config().telegramChatId, "threadId", target.config().telegramThreadId)).toList());
    }
    public Map<String,Object> previewHourlyErrors(JsonNode input) throws Exception {
        if (input == null || !input.isObject()) throw new IllegalArgumentException("预览请求应为 JSON 对象。");
        JsonNode includeAi = input.path("includeAi");
        if (input.size() > 1 || (input.size() == 1 && !includeAi.isBoolean()))
            throw new IllegalArgumentException("预览请求只能包含布尔值 includeAi。");
        return previewHourly(hourlyErrors, includeAi.asBoolean(false));
    }
    public Map<String,Object> previewHourlyPending(JsonNode input) throws Exception {
        if (input == null || !input.isObject() || !input.isEmpty())
            throw new IllegalArgumentException("小时 Pending 预览请求应为空 JSON 对象。");
        return previewHourly(hourlyPending, false);
    }
    private Map<String,Object> previewHourly(HourlyMonitor monitor, boolean includeAi) throws Exception {
        if (!monitor.previewRequests.tryAcquire())
            throw new IllegalStateException("正在生成" + monitor.kind.summaryName + "预览，请稍后再试。");
        try {
            AppConfig config = configs.snapshot();
            Instant asOf = Instant.now();
            ZonedDateTime end = hourlyWindowEnd(asOf);
            HourlyReportContent report = loadHourlyReport(monitor.kind, config, end, asOf, includeAi);
            String id = UUID.randomUUID().toString();
            Instant now = Instant.now();
            synchronized (monitor.previews) {
                monitor.previews.values().removeIf(preview -> !now.isBefore(preview.expiresAt()));
                if (monitor.previews.size() >= MAX_HOURLY_PREVIEWS)
                    monitor.previews.remove(monitor.previews.keySet().iterator().next());
                monitor.previews.put(id, new HourlyPreview(now.plus(HOURLY_PREVIEW_TTL), report.text(), new HashSet<>()));
            }
            if (monitor.kind == HourlyKind.PENDING) {
                return Map.of("id", id, "text", report.text(), monitor.kind.countField, report.count(),
                        "asOf", asOf.atZone(HourlyErrorReport.SHANGHAI).toOffsetDateTime().toString(),
                        "byTaskType", report.byTaskType());
            }
            return Map.of("id", id, "text", report.text(), monitor.kind.countField, report.count(),
                    "windowStart", end.minusHours(1).toOffsetDateTime().toString(), "windowEnd", end.toOffsetDateTime().toString());
        } finally {
            monitor.previewRequests.release();
        }
    }
    public Map<String,Object> sendHourlyErrorTest(JsonNode input) throws IOException {
        return sendHourlyTest(hourlyErrors, input);
    }
    public Map<String,Object> sendHourlyPendingTest(JsonNode input) throws IOException {
        return sendHourlyTest(hourlyPending, input);
    }
    private Map<String,Object> sendHourlyTest(HourlyMonitor monitor, JsonNode input) throws IOException {
        if (input == null || !input.isObject() || input.size() != 2)
            throw new IllegalArgumentException("请提供有效的预览和接收目标。");
        String previewId = input.path("previewId").textValue();
        String targetId = input.path("targetId").textValue();
        if (previewId == null || targetId == null
                || !previewId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                || !targetId.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("请提供有效的预览和接收目标。");
        if (!monitor.testDeliveries.tryAcquire())
            throw new IllegalStateException("正在试发" + monitor.kind.summaryName + "汇总，请稍后再试。");
        try {
            DeliveryTarget target = recipients.targets(configs.snapshot()).stream().filter(item -> hourlyTargetId(item).equals(targetId)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("接收目标已失效，请刷新接收目标列表。"));
            String text;
            synchronized (monitor.previews) {
                Instant now = Instant.now();
                monitor.previews.values().removeIf(preview -> !now.isBefore(preview.expiresAt()));
                HourlyPreview preview = monitor.previews.get(previewId);
                if (preview == null)
                    throw new IllegalStateException(monitor.kind.summaryName + "预览不存在或已过期，请重新生成。");
                // Reserve before calling Telegram because a failed request may already have reached the recipient.
                if (!preview.attemptedTargets().add(targetId))
                    throw new IllegalStateException("此预览已向该目标尝试发送，请先核对 Telegram 聊天记录。");
                text = preview.text();
            }
            String label = monitor.kind.testName + "试发 · " + target.bot().name + " → " + target.config().telegramChatId;
            try {
                Map<String,Object> result = telegram.sendHourlyReport(target.config(), "【" + monitor.kind.testName + " · 试发】\n\n" + text);
                jobs.log("info", label + " 已发送");
                return Map.of("message", monitor.kind.summaryName + "汇总已试发至 Telegram。", "count", result.get("count"));
            } catch (IOException e) {
                jobs.log("error", label + " 试发失败或待确认：" + JobManager.safeError(e));
                throw e;
            }
        } finally {
            monitor.testDeliveries.release();
        }
    }
    private static ZonedDateTime hourlyWindowEnd(Instant now) {
        return now.atZone(HourlyErrorReport.SHANGHAI).truncatedTo(ChronoUnit.HOURS);
    }
    private static Instant nextHourlyBoundaryAfter(Instant now) {
        return hourlyWindowEnd(now).plusHours(1).toInstant();
    }
    private HourlyReportContent loadHourlyReport(HourlyKind kind, AppConfig config, ZonedDateTime end,
                                                 Instant asOf, boolean includeAi) throws Exception {
        if (kind == HourlyKind.PENDING) {
            var report = HourlyPendingReport.build(asOf, hourlyTasks.pendingTaskTypes(config, asOf));
            return new HourlyReportContent(report.text(), report.pendingCount(), report.byTaskType());
        }
        ZonedDateTime start = end.minusHours(1);
        var report = HourlyErrorReport.build(config, start, end, hourlyTasks.failedTasks(config, start, end));
        return new HourlyReportContent(includeAi ? hourlyReportText(config, report) : report.text(), report.failureCount(), Map.of());
    }
    void hourlyErrorTick(Instant now) {
        hourlyErrors.tick(now);
    }
    void hourlyPendingTick(Instant now) {
        hourlyPending.tick(now);
    }
    private static String hourlyRecipientKey(DeliveryTarget target) {
        return recipientKey(target.config(), HourlyErrorReport.SHANGHAI.getId());
    }

    private final class HourlyMonitor {
        final HourlyKind kind;
        final Map<String,HourlyPreview> previews = new LinkedHashMap<>();
        final Semaphore previewRequests = new Semaphore(2);
        final Semaphore testDeliveries = new Semaphore(2);
        private final String deliveryFile;
        private HourlyDeliveries ledger;
        private Instant nextBoundary;
        private HourlyWindow activeWindow;

        HourlyMonitor(HourlyKind kind) throws IOException {
            this.kind = kind;
            deliveryFile = kind == HourlyKind.ERROR ? StateStore.HOURLY_ERROR : StateStore.HOURLY_PENDING;
            byte[] bytes = state.read(deliveryFile);
            ledger = bytes != null ? Json.MAPPER.readValue(bytes, HourlyDeliveries.class)
                    : new HourlyDeliveries(0, Map.of());
            if (ledger == null || ledger.recipients() == null) throw new IOException("小时发送记录格式异常");
        }

        void tick(Instant now) {
            if (nextBoundary == null) {
                nextBoundary = nextHourlyBoundaryAfter(now);
                return;
            }
            try {
                if (!now.isBefore(nextBoundary)) {
                    Instant boundary = nextBoundary;
                    nextBoundary = nextHourlyBoundaryAfter(now);
                    // Only an observed :00 can start a run. Late arrivals and restarts wait for the next one.
                    activeWindow = now.isAfter(boundary.plus(HOURLY_TRIGGER_TOLERANCE)) ? null : openWindow(boundary);
                }
                HourlyWindow window = activeWindow;
                if (window == null || now.isBefore(window.retryAt)) return;
                if (kind.revision(configs) != window.scheduleRevision) {
                    activeWindow = null;
                    return;
                }

                window.attempts++;
                String text;
                try {
                    text = loadHourlyReport(kind, window.sourceConfig, window.end, now, true).text();
                } catch (InterruptedException e) {
                    activeWindow = null;
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    String reason = JobManager.safeError(e);
                    jobs.log("error", kind.logName + "统计读取失败（第 " + window.attempts + "/3 次）：" + reason);
                    if (window.attempts < 3) {
                        window.retryAt = now.plus(HOURLY_RETRY_DELAY);
                        return;
                    }
                    String safeReason = configs.redactSecrets(reason);
                    text = kind == HourlyKind.ERROR ? HourlyErrorReport.unavailable(window.end.minusHours(1), window.end, safeReason)
                            : HourlyPendingReport.unavailable(now, safeReason);
                }
                activeWindow = null;
                AppConfig deliveryConfig = configs.snapshot();
                if (!kind.enabled(deliveryConfig)) return;
                for (DeliveryTarget target : recipients.targets(deliveryConfig)) {
                    if (Thread.currentThread().isInterrupted() || kind.revision(configs) != window.scheduleRevision) return;
                    String recipient = hourlyRecipientKey(target);
                    if (window.recipients.contains(recipient)) deliver(target, window.end.toEpochSecond(), recipient, text);
                }
            } catch (IOException e) {
                activeWindow = null;
                jobs.log("error", kind.logName + "无法保存投递记录：" + JobManager.safeError(e));
            } catch (RuntimeException e) {
                activeWindow = null;
                jobs.log("error", kind.logName + "执行失败：" + JobManager.safeError(e));
            }
        }

        private HourlyWindow openWindow(Instant boundary) {
            AppConfig config;
            long revision;
            synchronized (configs) {
                config = configs.snapshot();
                revision = kind.revision(configs);
            }
            long windowEnd = boundary.getEpochSecond();
            if (!kind.enabled(config) || ledger == null || windowEnd < ledger.windowEnd()) return null;
            Set<String> attempted = windowEnd == ledger.windowEnd() ? ledger.recipients().keySet() : Set.of();
            Set<String> recipients = new HashSet<>();
            for (DeliveryTarget target : HourlyMonitoring.this.recipients.targets(config)) {
                String recipient = hourlyRecipientKey(target);
                if (!attempted.contains(recipient)) recipients.add(recipient);
            }
            return recipients.isEmpty() ? null : new HourlyWindow(boundary.atZone(HourlyErrorReport.SHANGHAI), config, recipients, revision);
        }

        private void deliver(DeliveryTarget target, long windowEnd, String key, String text) throws IOException {
            String logLabel = kind.logName + " · " + target.bot().name + " → " + target.config().telegramChatId;
            saveDelivery(windowEnd, key, "sending");
            try {
                telegram.sendHourlyReport(target.config(), text);
            } catch (Exception e) {
                jobs.log("error", logLabel + " 投递失败或待确认：" + JobManager.safeError(e));
                if (!Thread.currentThread().isInterrupted()) saveDelivery(windowEnd, key, "needs_review");
                return;
            }
            saveDelivery(windowEnd, key, "sent");
            jobs.log("info", logLabel + " 已发送");
        }

        private void saveDelivery(long windowEnd, String key, String status) throws IOException {
            Map<String,String> recipients = new LinkedHashMap<>();
            if (windowEnd == ledger.windowEnd()) recipients.putAll(ledger.recipients());
            recipients.put(key, status);
            HourlyDeliveries next = new HourlyDeliveries(windowEnd, recipients);
            state.write(deliveryFile, next);
            ledger = next;
        }

    }
    private String hourlyReportText(AppConfig config, HourlyErrorReport.Report report) {
        if (report.failureCount() == 0 || !config.llmEnabled || config.llmApiKey.isBlank()) return report.text();
        try {
            LlmClient.Summary summary = llm.summarizeHourlyErrors(config, report.metrics());
            if ("success".equals(summary.status()) && !summary.text().isBlank())
                return report.text() + "\n\n【AI 排查建议】\n" + configs.redactSecrets(summary.text());
            if (!Thread.currentThread().isInterrupted()) jobs.log("warn", "小时异常监控的 AI 排查建议不可用：" + summary.message());
        } catch (RuntimeException e) {
            jobs.log("warn", "小时异常监控的 AI 排查建议生成失败，已保留原始统计。");
        }
        return report.text();
    }
}
