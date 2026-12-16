package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.foya.worker.ai.AiSummaries;
import com.foya.worker.delivery.DeliveryTargets;
import com.foya.worker.delivery.DeliveryTargets.DeliveryTarget;
import com.foya.worker.persistence.FileStateStore;
import com.foya.worker.persistence.StateStore;
import com.foya.worker.reporting.DailyReports;
import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

/** Application facade. Coordinates the report queue, daily schedule and delivery state. */
public final class WorkerService implements AutoCloseable {
    public final ConfigStore configs;
    public final JobManager jobs;
    private final StatsService stats;
    private final TaskWorkflows taskWorkflows;
    private volatile String completedWorkflowDay;
    private final DailyReports reports;
    private final TelegramClient telegram;
    private final TelegramDirectory directory;
    private final DeliveryTargets recipients;
    private final StateStore documents;
    private final AiSummaries ai;
    private final HourlyMonitoring hourly;
    private final Map<String,Map<String,Object>> deliveries;
    private final Map<String,Integer> failedPullAttempts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String,Instant> nextScheduleAttempts = new java.util.concurrent.ConcurrentHashMap<>();

    public WorkerService(Path dataDir) throws IOException { this(dataDir, new TelegramClient()); }
    WorkerService(Path dataDir, TelegramClient telegram) throws IOException {
        this(dataDir, telegram, new TelegramDirectory(dataDir));
    }
    WorkerService(Path dataDir, TelegramClient telegram, TelegramDirectory directory) throws IOException {
        this(dataDir, telegram, directory, new RemoteDailyCacheStore());
    }
    WorkerService(Path dataDir, TelegramClient telegram, TelegramDirectory directory, DailyCacheStore cacheStore) throws IOException {
        this(new FileStateStore(dataDir), new ConfigStore(dataDir), telegram, directory,
                new StatsService(cacheStore), new TaskWorkflows(cacheStore), new JobManager(), new LlmClient());
    }

    WorkerService(StateStore documents, ConfigStore configs, TelegramClient telegram, TelegramDirectory directory,
                  StatsService stats, TaskWorkflows workflows, JobManager jobs, LlmClient llm) throws IOException {
        this(documents, configs, telegram, directory, stats, workflows, jobs,
                new DailyReports(stats, configs), new DeliveryTargets(directory), llm);
    }

    WorkerService(StateStore documents, ConfigStore configs, TelegramClient telegram, TelegramDirectory directory,
                  StatsService stats, TaskWorkflows workflows, JobManager jobs, DailyReports reports,
                  DeliveryTargets recipients, LlmClient llm) throws IOException {
        this.documents = documents;
        this.configs = configs;
        this.telegram = telegram;
        this.directory = directory;
        this.stats = stats;
        this.taskWorkflows = workflows;
        this.jobs = jobs;
        this.reports = reports;
        this.recipients = recipients;
        jobs.setRedactor(configs::redactSecrets);
        byte[] saved = documents.read(StateStore.DAILY);
        deliveries = saved == null ? new LinkedHashMap<>() :
                Json.MAPPER.readValue(saved, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        this.ai = new AiSummaries(configs, jobs, reports, llm);
        this.hourly = new HourlyMonitoring(documents, jobs, configs, telegram, recipients, llm);
    }

    void pollTelegram() {
        try { directory.poll(configs.snapshot().telegramBots, message -> jobs.log("info", message)); }
        catch (Exception e) { jobs.log("warn", "Telegram 接收会话登记失败：" + JobManager.safeError(e)); }
    }

    public LocalDate endDate(String value) { return reports.endDate(value); }
    public Map<String,Object> reportResponse(LocalDate date) throws IOException { return reports.reportResponse(date); }
    static Map<String,Object> response(ReportService.Report report) { return DailyReports.response(report); }

    public Map<String,Object> pull(LocalDate endDate, boolean force) {
        AppConfig config = configs.snapshot(); config.validate();
        return jobs.submit("拉取统计", () -> pullRange(config, endDate, force));
    }
    TaskWorkflows.Snapshot taskWorkflows() throws IOException {
        return taskWorkflows.read(configs.snapshot());
    }
    private DailyStats pullDay(AppConfig config, LocalDate day, boolean force) throws Exception {
        return stats.pullDay(config, day, force, p -> jobs.progress(
                p.date() + " 已完成 " + p.completedHours() + "/" + p.totalHours() + " 小时，" + p.requests() + " 次请求", p));
    }
    private static String workflowDayKey(AppConfig config, LocalDate day, String fingerprint) {
        return "workflows:" + day + ":" + fingerprint + ":" + config.cacheUploadUrl;
    }
    private void pullRange(AppConfig config, LocalDate endDate, boolean force) throws Exception {
        for (int i = 0; i < config.reportDays; i++) {
            LocalDate day = endDate.minusDays(i);
            jobs.progress("正在检查 " + day + " 缓存（" + (i + 1) + "/" + config.reportDays + "）", Map.of("date", day.toString()));
            DailyStats result = pullDay(config, day, force && i == 0);
            if (i == 0 && day.equals(LocalDate.now(ZoneId.of(config.timezone)).minusDays(1)))
                completedWorkflowDay = workflowDayKey(config, day, result.sourceFingerprint);
        }
        reports.report(config, endDate);
        jobs.log("info", "统计缓存已就绪：" + endDate.minusDays(config.reportDays - 1L) + " 至 " + endDate);
    }
    public Map<String,Object> send(LocalDate endDate) throws IOException {
        return send(endDate, "");
    }
    public Map<String,Object> send(LocalDate endDate, String botId) throws IOException {
        AppConfig config = configs.snapshot(); config.validate();
        ReportService.Report report = reports.report(config, endDate);
        if (botId != null && !botId.isBlank() && config.telegramBots.stream().noneMatch(bot -> bot.id.equals(botId) && bot.enabled))
            throw new IllegalArgumentException("所选机器人不存在或未启用。");
        List<DeliveryTarget> targets = recipients.targets(config).stream().filter(t -> botId == null || botId.isBlank() || t.bot().id.equals(botId)).toList();
        if (targets.isEmpty()) throw new IllegalArgumentException("尚无可发送的接收会话。请配置并启用机器人，将其加入群组或私聊发送 /start；也可填写手动 Chat ID。");
        return jobs.submit("发送报表", () -> deliverAll(config, endDate, report, targets, "manual"));
    }
    private void deliverAll(AppConfig config, LocalDate endDate, ReportService.Report report, List<DeliveryTarget> targets, String source) throws IOException {
        if (config.llmEnabled && !config.llmApiKey.isBlank()) jobs.progress("正在生成 AI 附加总结，失败仍发送原始日报", Map.of());
        Map<String,Object> enriched = ai.summaryResponse(config, report);
        List<String> failures = new ArrayList<>();
        for (DeliveryTarget target : targets) {
            try { deliver(target, endDate, enriched.get("text").toString(), source); }
            catch (Exception e) {
                String message = target.bot().name + "（" + target.config().telegramChatId + "）：" + JobManager.safeError(e);
                failures.add(message); jobs.log("error", message);
            }
        }
        if (!failures.isEmpty()) throw new IOException("共有 " + failures.size() + "/" + targets.size() + " 个接收目标发送失败，其他目标已继续处理。" + String.join("；", failures));
    }
    private Map<String,Object> deliveryState(DeliveryTarget target, LocalDate endDate, String status, String source) {
        return Map.of("date", endDate.toString(), "status", status, "time", Instant.now().toString(), "source", source,
                "botId", target.bot().id, "botName", target.bot().name, "chatId", target.config().telegramChatId);
    }
    private void deliver(DeliveryTarget target, LocalDate endDate, String text, String source) throws IOException {
        AppConfig config = target.config();
        String key = deliveryKey(config, endDate);
        saveDelivery(key, deliveryState(target, endDate, "sending", source));
        jobs.progress("正在发送：" + target.bot().name, Map.of("botId", target.bot().id, "chatId", config.telegramChatId));
        try {
            Map<String,Object> result = telegram.sendReport(config, text);
            saveDelivery(key, deliveryState(target, endDate, "sent", source));
            jobs.log("info", target.bot().name + " → " + config.telegramChatId + "：" + Objects.toString(result.get("message"), "Telegram 报表发送成功"));
        } catch (Exception e) {
            saveDelivery(key, deliveryState(target, endDate, "needs_review", source));
            throw new IOException("Telegram 发送失败或投递状态待确认，定时任务不会自动重发；请核对聊天记录后手动发送。" + JobManager.safeError(e));
        }
    }
    private synchronized void saveDelivery(String key, Map<String,Object> state) throws IOException {
        Map<String, Map<String, Object>> next = new LinkedHashMap<>(deliveries);
        next.put(key, state);
        documents.write(StateStore.DAILY, next);
        deliveries.put(key, state);
    }
    private synchronized boolean alreadyAttempted(String key) { return deliveries.containsKey(key); }
    private static String deliveryKey(AppConfig config, LocalDate endDate) {
        return endDate + ":" + DeliveryTargets.recipientKey(config, config.timezone);
    }
    // Keep collecting even without a Telegram recipient. Normal report pulls already cover this day.
    private void scheduleWorkflowDay(AppConfig config, ZonedDateTime now, LocalDate day) throws IOException {
        if (now.toLocalTime().isBefore(LocalTime.parse(config.sendTime))) return;
        String fingerprint = StatsService.fingerprint(config, P0Client.resolveApiKey(config));
        String key = workflowDayKey(config, day, fingerprint);
        if (key.equals(completedWorkflowDay) || failedPullAttempts.getOrDefault(key, 0) >= 3
                || now.toInstant().isBefore(nextScheduleAttempts.getOrDefault(key, Instant.MIN))) return;
        jobs.submit("更新工作流对应表", () -> {
            try {
                // Older caches only have success counts and, at most, names for successful tasks.
                DailyStats cached = pullDay(config, day, false);
                if (!fingerprint.equals(cached.sourceFingerprint)) pullDay(config, day, true);
                completedWorkflowDay = key;
            } catch (Exception e) {
                failedPullAttempts.merge(key, 1, Integer::sum);
                nextScheduleAttempts.put(key, Instant.now().plusSeconds(300));
                throw e;
            }
        });
    }
    void scheduledTick() {
        try {
            AppConfig config = configs.snapshot();
            if (jobs.isRunning()) return;
            ZonedDateTime now = ZonedDateTime.now(ZoneId.of(config.timezone));
            LocalDate endDate = now.toLocalDate().minusDays(1);
            List<DeliveryTarget> due = config.scheduleEnabled ? recipients.targets(config).stream().filter(target -> {
                String time = target.bot().sendTime.isBlank() ? config.sendTime : target.bot().sendTime;
                String key = deliveryKey(target.config(), endDate);
                return !now.toLocalTime().isBefore(LocalTime.parse(time)) && !alreadyAttempted(key)
                        && failedPullAttempts.getOrDefault(key, 0) < 3 && !Instant.now().isBefore(nextScheduleAttempts.getOrDefault(key, Instant.MIN));
            }).toList() : List.of();
            if (due.isEmpty()) {
                scheduleWorkflowDay(config, now, endDate);
                return;
            }
            due.forEach(t -> nextScheduleAttempts.put(deliveryKey(t.config(), endDate), Instant.now().plusSeconds(300)));
            jobs.submit("定时报表", () -> {
                try {
                    pullRange(config, endDate, false);
                } catch (Exception e) {
                    due.forEach(t -> failedPullAttempts.merge(deliveryKey(t.config(), endDate), 1, Integer::sum));
                    throw e;
                }
                deliverAll(config, endDate, reports.report(config, endDate), due, "scheduled");
            });
        } catch (Exception e) { jobs.log("error", "定时任务检查失败：" + JobManager.safeError(e)); }
    }
    public Map<String,Object> status() {
        Map<String,Object> result = jobs.status();
        AppConfig config = configs.snapshot();
        try {
            var index = stats.cacheIndex(config);
            result.put("cacheDays", index.stream().map(r -> r.get("date")).toList());
        } catch (IOException e) { result.put("cacheDays", List.of()); result.put("cacheError", JobManager.safeError(e)); }
        synchronized (this) {
            result.put("lastSentDate", deliveries.values().stream().filter(d -> "sent".equals(d.get("status")))
                    .map(d -> d.get("date").toString()).max(String::compareTo).orElse(null));
            result.put("deliveries", deliveries.values().stream().sorted(Comparator.comparing(d -> d.get("time").toString(), Comparator.reverseOrder())).limit(20).toList());
        }
        result.put("subscriptions", directory.subscriptions(config.telegramBots));
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of(config.timezone));
        List<ZonedDateTime> nextRuns = new ArrayList<>();
        if (config.scheduleEnabled) for (DeliveryTarget target : recipients.targets(config)) {
            String time = target.bot().sendTime.isBlank() ? config.sendTime : target.bot().sendTime;
            ZonedDateTime next = now.toLocalDate().atTime(LocalTime.parse(time)).atZone(now.getZone());
            String key = deliveryKey(target.config(), now.toLocalDate().minusDays(1));
            if (!next.isAfter(now) && (alreadyAttempted(key) || failedPullAttempts.getOrDefault(key, 0) >= 3)) next = next.plusDays(1);
            else if (!next.isAfter(now)) {
                Instant retryAt = nextScheduleAttempts.getOrDefault(key, Instant.now());
                next = (retryAt.isAfter(Instant.now()) ? retryAt : Instant.now().plusSeconds(30)).atZone(now.getZone());
            }
            nextRuns.add(next);
        }
        result.put("nextRun", nextRuns.stream().min(Comparator.naturalOrder()).map(t -> t.toOffsetDateTime().toString()).orElse(null));
        return result;
    }
    private Map<String,Object> connectionTest(String name, java.util.concurrent.Callable<Map<String,Object>> check) throws Exception {
        try {
            Map<String,Object> result = check.call();
            jobs.log("info", name + "连接测试完成：" + Objects.toString(result.get("message"), "成功"));
            return result;
        } catch (Exception e) { jobs.log("error", name + "连接测试失败：" + JobManager.safeError(e)); throw e; }
    }
    public Map<String,Object> testP0() throws Exception { return connectionTest("p0 ", () -> new P0Client().testConnection(configs.snapshot())); }
    public Map<String,Object> testTelegram() throws Exception { return connectionTest("Telegram ", () -> telegram.testConnection(configs.snapshot())); }
    public Map<String,Object> testP0(com.fasterxml.jackson.databind.JsonNode draft) throws Exception { return connectionTest("p0 ", () -> new P0Client().testConnection(configs.preview(draft))); }
    public Map<String,Object> testTelegram(com.fasterxml.jackson.databind.JsonNode draft) throws Exception {
        if (!draft.has("bot") && !draft.has("botId")) return connectionTest("Telegram ", () -> telegram.testConnection(configs.preview(draft)));
        TelegramBotConfig bot = configs.previewBot(draft);
        AppConfig config = configs.snapshot();
        config.telegramBotToken = bot.token; config.telegramChatId = bot.chatId; config.telegramThreadId = bot.threadId;
        return connectionTest("Telegram ", () -> telegram.testConnection(config));
    }

    public String redactSecrets(String message) { return configs.redactSecrets(message); }
    public Map<String,Object> testLlm(JsonNode draft) throws Exception { return ai.testLlm(draft); }
    public Map<String,Object> summaryResponse(LocalDate date) throws IOException { return ai.summaryResponse(date); }
    public Map<String,Object> startAiTask(JsonNode input) { return ai.startAiTask(input); }
    public Map<String,Object> aiTaskStatus(String id) { return ai.aiTaskStatus(id); }
    public Map<String,Object> cancelAiTask(JsonNode input) { return ai.cancelAiTask(input); }
    public Map<String,Object> taskSummaryResponse(JsonNode input) { return ai.taskSummaryResponse(input); }

    public Map<String,Object> hourlyErrorTargets() { return hourly.hourlyErrorTargets(); }
    public Map<String,Object> previewHourlyErrors(JsonNode input) throws Exception { return hourly.previewHourlyErrors(input); }
    public Map<String,Object> previewHourlyPending(JsonNode input) throws Exception { return hourly.previewHourlyPending(input); }
    public Map<String,Object> sendHourlyErrorTest(JsonNode input) throws IOException { return hourly.sendHourlyErrorTest(input); }
    public Map<String,Object> sendHourlyPendingTest(JsonNode input) throws IOException { return hourly.sendHourlyPendingTest(input); }
    void hourlyErrorTick(Instant now) { hourly.hourlyErrorTick(now); }
    void hourlyPendingTick(Instant now) { hourly.hourlyPendingTick(now); }

    @Override public void close() {
        jobs.close();
        ai.close();
    }
}
