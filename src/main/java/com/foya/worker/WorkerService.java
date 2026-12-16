package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public final class WorkerService implements AutoCloseable {
    public final ConfigStore configs;
    public final JobManager jobs = new JobManager();
    private final StatsService stats;
    private final TaskWorkflows taskWorkflows;
    private volatile String completedWorkflowDay;
    private final ReportService reports = new ReportService();
    private final TelegramClient telegram;
    private final TelegramDirectory directory;
    private record DeliveryTarget(TelegramBotConfig bot, AppConfig config) {}
    private final LlmClient llm = new LlmClient();
    private record CachedSummary(Instant created, LlmClient.Summary value) {}
    private final java.util.concurrent.ConcurrentHashMap<String, CachedSummary> summaryCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<String> summariesInProgress = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ExecutorService aiThreads = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService aiDeadlines = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("ai-deadlines").factory());
    private final java.util.concurrent.ConcurrentHashMap<String, AiTask> aiTasks = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_AI_TASKS = 64;
    private static final class AiTask {
        final String id = UUID.randomUUID().toString();
        final Instant created = Instant.now();
        final int timeoutSeconds;
        String state = "running";
        Map<String,Object> result;
        java.util.concurrent.Future<?> future;
        java.util.concurrent.ScheduledFuture<?> deadline;
        AiTask(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        synchronized boolean running() { return state.equals("running"); }
        synchronized void finish(String next, Map<String,Object> value) {
            if (!running()) return;
            state = next; result = value;
            if (deadline != null) deadline.cancel(false);
        }
        synchronized void stop(String next, String message) {
            if (!running()) return;
            finish(next, Map.of("aiStatus", "failed", "aiText", "", "aiMessage", message));
            if (future != null) future.cancel(true);
        }
        synchronized Map<String,Object> snapshot() {
            Map<String,Object> value = new LinkedHashMap<>();
            value.put("id", id); value.put("state", state); value.put("timeoutSeconds", timeoutSeconds);
            if (result != null) value.put("result", result);
            return value;
        }
    }
    private final Path deliveriesFile;
    private final Map<String,Map<String,Object>> deliveries;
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
    private final Map<String,Integer> failedPullAttempts = new java.util.concurrent.ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("daily-scheduler").factory());
    private final ScheduledExecutorService discoveryScheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("telegram-discovery").factory());
    private final Map<String,Instant> nextScheduleAttempts = new java.util.concurrent.ConcurrentHashMap<>();

    public WorkerService(Path dataDir) throws IOException { this(dataDir, new TelegramClient()); }
    WorkerService(Path dataDir, TelegramClient telegram) throws IOException {
        this(dataDir, telegram, new TelegramDirectory(dataDir));
    }
    WorkerService(Path dataDir, TelegramClient telegram, TelegramDirectory directory) throws IOException {
        this(dataDir, telegram, directory, new RemoteDailyCacheStore());
    }
    WorkerService(Path dataDir, TelegramClient telegram, TelegramDirectory directory, DailyCacheStore cacheStore) throws IOException {
        configs = new ConfigStore(dataDir); stats = new StatsService(cacheStore); this.telegram = telegram;
        taskWorkflows = new TaskWorkflows(cacheStore);
        jobs.setRedactor(this::redactSecrets);
        this.directory = directory;
        deliveriesFile = dataDir.resolve("deliveries.json");
        deliveries = Files.exists(deliveriesFile) ? Json.MAPPER.readValue(Files.readAllBytes(deliveriesFile),
                new com.fasterxml.jackson.core.type.TypeReference<>() {}) : new LinkedHashMap<>();
        hourlyErrors = new HourlyMonitor(dataDir, HourlyKind.ERROR);
        hourlyPending = new HourlyMonitor(dataDir, HourlyKind.PENDING);
    }
    public void startScheduler() {
        scheduler.scheduleWithFixedDelay(this::scheduledTick, 5, 30, TimeUnit.SECONDS);
        hourlyErrors.scheduleNext();
        hourlyPending.scheduleNext();
        discoveryScheduler.scheduleWithFixedDelay(() -> {
            try { directory.poll(configs.snapshot().telegramBots, message -> jobs.log("info", message)); }
            catch (Exception e) { jobs.log("warn", "Telegram 接收会话登记失败：" + JobManager.safeError(e)); }
        }, 1, 15, TimeUnit.SECONDS);
    }
    public LocalDate endDate(String value) {
        AppConfig config = configs.snapshot();
        LocalDate yesterday = LocalDate.now(ZoneId.of(config.timezone)).minusDays(1);
        if (value == null || value.isBlank()) return yesterday;
        try {
            LocalDate result = LocalDate.parse(value);
            if (result.isAfter(yesterday)) throw new IllegalArgumentException("只能统计已结束的完整日期，最晚为昨天。");
            return result;
        } catch (DateTimeException e) { throw new IllegalArgumentException("日期格式应为 YYYY-MM-DD。"); }
    }
    private ReportService.Report report(AppConfig config, LocalDate endDate) throws IOException {
        List<DailyStats> cached = stats.availableCachedDays(config, endDate, config.reportDays);
        if (cached.size() != config.reportDays || !cached.getFirst().date.equals(endDate.toString()))
            throw new MissingCacheException("缺少统计缓存，请先点击“刷新统计”补齐最近 " + config.reportDays + " 天。");
        return reports.build(config, cached);
    }
    public Map<String,Object> reportResponse(LocalDate endDate) throws IOException {
        return response(report(configs.snapshot(), endDate));
    }
    static Map<String,Object> response(ReportService.Report report) {
        Map<String,Object> result = new LinkedHashMap<>();
        boolean workflowPricing = report.amountEstimate() != null;
        result.put("text", report.text()); result.put("startDate", report.startDate()); result.put("endDate", report.endDate());
        result.put("days", report.daily().stream().map(d -> {
            Map<String,Object> day = new LinkedHashMap<>();
            day.put("date", d.date); day.put("count", d.totalCount);
            var estimate = report.dailyAmountEstimates().get(d.date);
            day.put("fee", completeAmount(report.amountsEnabled(), d.totalFee, d.missingFeeCount, estimate));
            if (estimate != null) day.put("amountEstimate", estimate);
            day.put("missingFeeCount", d.missingFeeCount);
            return day;
        }).toList());
        result.put("channels", rankings(report.channels(), report.amountsEnabled())); result.put("workflows", rankings(report.workflows(), report.amountsEnabled()));
        result.put("totalCount", report.daily().stream().mapToLong(d -> d.totalCount).sum());
        var latest = report.daily().getFirst();
        var latestEstimate = report.dailyAmountEstimates().get(latest.date);
        var totalFee = completeAmount(report.amountsEnabled(),
                report.daily().stream().map(d -> d.totalFee).reduce(BigDecimal.ZERO, BigDecimal::add),
                report.missingFeeCount(), report.amountEstimate());
        var latestFee = completeAmount(report.amountsEnabled(), latest.totalFee, latest.missingFeeCount, latestEstimate);
        result.put("totalFee", totalFee);
        result.put("latestCount", latest.totalCount);
        result.put("latestFee", latestFee);
        result.put("feeComplete", totalFee != null);
        result.put("latestFeeComplete", latestFee != null);
        result.put("amountsEnabled", report.amountsEnabled());
        result.put("amountSource", workflowPricing ? WorkflowPricing.AMOUNT_SOURCE : report.amountsEnabled() ? "task_type_price" : "disabled");
        if (workflowPricing) {
            result.put("amountEstimate", report.amountEstimate());
            result.put("latestAmountEstimate", latestEstimate);
            result.put("amountCurrency", WorkflowPricing.CURRENCY);
            result.put("amountPriceDate", report.amountPriceDate());
        }
        result.put("missingFeeCount", report.missingFeeCount());
        result.put("channelsBy", report.channelsBy());
        return result;
    }
    private static BigDecimal completeAmount(boolean amountsEnabled, BigDecimal fee, long missingFeeCount,
                                             WorkflowPricing.Estimate estimate) {
        if (estimate != null) return estimate.exactFee();
        return amountsEnabled && missingFeeCount == 0 ? fee : null;
    }
    private static List<Map<String,Object>> rankings(List<ReportService.Ranking> rows, boolean amountsEnabled) {
        return rows.stream().map(r -> {
            Map<String,Object> row = new LinkedHashMap<>();
            row.put("key", r.name()); row.put("name", r.name()); row.put("count", r.count());
            row.put("fee", completeAmount(amountsEnabled, r.fee(), r.missingFeeCount(), r.amountEstimate()));
            if (r.amountEstimate() != null) row.put("amountEstimate", r.amountEstimate());
            row.put("share", r.percent()); row.put("missingFeeCount", r.missingFeeCount());
            return row;
        }).toList();
    }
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
        report(config, endDate);
        jobs.log("info", "统计缓存已就绪：" + endDate.minusDays(config.reportDays - 1L) + " 至 " + endDate);
    }
    public Map<String,Object> send(LocalDate endDate) throws IOException {
        return send(endDate, "");
    }
    public Map<String,Object> send(LocalDate endDate, String botId) throws IOException {
        AppConfig config = configs.snapshot(); config.validate();
        ReportService.Report report = report(config, endDate);
        if (botId != null && !botId.isBlank() && config.telegramBots.stream().noneMatch(bot -> bot.id.equals(botId) && bot.enabled))
            throw new IllegalArgumentException("所选机器人不存在或未启用。");
        List<DeliveryTarget> targets = targets(config).stream().filter(t -> botId == null || botId.isBlank() || t.bot().id.equals(botId)).toList();
        if (targets.isEmpty()) throw new IllegalArgumentException("尚无可发送的接收会话。请配置并启用机器人，将其加入群组或私聊发送 /start；也可填写手动 Chat ID。");
        return jobs.submit("发送报表", () -> deliverAll(config, endDate, report, targets, "manual"));
    }
    private List<DeliveryTarget> targets(AppConfig config) {
        Map<String,DeliveryTarget> targets = new LinkedHashMap<>();
        for (TelegramBotConfig bot : config.telegramBots) {
            if (!bot.enabled || bot.token.isBlank()) continue;
            Set<String> chats = new LinkedHashSet<>();
            if (!bot.chatId.isBlank()) chats.add(bot.chatId);
            if (bot.autoDiscover) directory.chatsFor(bot).forEach(chat -> chats.add(chat.chatId()));
            for (String chat : chats) {
                AppConfig target = Json.MAPPER.convertValue(config, AppConfig.class);
                target.telegramBotToken = bot.token; target.telegramChatId = chat; target.telegramThreadId = bot.threadId;
                targets.putIfAbsent(recipientKey(target, config.timezone), new DeliveryTarget(bot, target));
            }
        }
        return List.copyOf(targets.values());
    }
    private void deliverAll(AppConfig config, LocalDate endDate, ReportService.Report report, List<DeliveryTarget> targets, String source) throws IOException {
        if (config.llmEnabled && !config.llmApiKey.isBlank()) jobs.progress("正在生成 AI 附加总结，失败仍发送原始日报", Map.of());
        Map<String,Object> enriched = summaryResponse(config, report);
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
        deliveries.put(key, state);
        FilesSupport.writeJson(deliveriesFile, deliveries);
    }
    private synchronized boolean alreadyAttempted(String key) { return deliveries.containsKey(key); }
    private static String deliveryKey(AppConfig config, LocalDate endDate) {
        return endDate + ":" + recipientKey(config, config.timezone);
    }
    private static String recipientKey(AppConfig config, String timezone) {
        return digest(timezone + "\n" + config.telegramChatId + "\n" + config.telegramThreadId + "\n" + config.telegramBotToken);
    }
    private String hourlyTargetId(DeliveryTarget target) {
        return digest(hourlyTargetSalt + "\n" + recipientKey(target.config(), HourlyErrorReport.SHANGHAI.getId()));
    }
    public Map<String,Object> hourlyErrorTargets() {
        return Map.of("targets", targets(configs.snapshot()).stream().map(target -> Map.of(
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
            DeliveryTarget target = targets(configs.snapshot()).stream().filter(item -> hourlyTargetId(item).equals(targetId)).findFirst()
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
        private final Path deliveryFile;
        private final ScheduledExecutorService executor;
        private HourlyDeliveries ledger;
        private Instant nextBoundary;
        private HourlyWindow activeWindow;

        HourlyMonitor(Path dataDir, HourlyKind kind) {
            this.kind = kind;
            deliveryFile = dataDir.resolve("hourly-" + kind.key + "-deliveries.json");
            executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("hourly-" + kind.key + "-scheduler").factory());
            try {
                HourlyDeliveries saved = Files.exists(deliveryFile)
                        ? Json.MAPPER.readValue(Files.readAllBytes(deliveryFile), HourlyDeliveries.class)
                        : new HourlyDeliveries(0, Map.of());
                if (saved == null || saved.recipients() == null) throw new IOException("小时发送记录格式异常");
                ledger = saved;
            } catch (IOException e) {
                jobs.log("error", kind.logName + "的投递记录无法读取，小时推送已暂停。");
            }
        }

        void scheduleNext() {
            if (executor.isShutdown()) return;
            Instant now = Instant.now();
            if (nextBoundary == null) nextBoundary = nextHourlyBoundaryAfter(now);
            Instant nextTick = nextBoundary;
            if (activeWindow != null && activeWindow.retryAt.isBefore(nextTick)) nextTick = activeWindow.retryAt;
            try {
                executor.schedule(() -> {
                    try { tick(Instant.now()); }
                    finally { scheduleNext(); }
                }, Math.max(0, Duration.between(now, nextTick).toNanos()), TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException e) {
                if (!executor.isShutdown()) throw e;
            }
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
                    String safeReason = redactSecrets(reason);
                    text = kind == HourlyKind.ERROR ? HourlyErrorReport.unavailable(window.end.minusHours(1), window.end, safeReason)
                            : HourlyPendingReport.unavailable(now, safeReason);
                }
                activeWindow = null;
                AppConfig deliveryConfig = configs.snapshot();
                if (!kind.enabled(deliveryConfig)) return;
                for (DeliveryTarget target : targets(deliveryConfig)) {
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
            for (DeliveryTarget target : targets(config)) {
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
            FilesSupport.writeJson(deliveryFile, next);
            ledger = next;
        }

        void shutdown() { executor.shutdownNow(); }
    }
    private String hourlyReportText(AppConfig config, HourlyErrorReport.Report report) {
        if (report.failureCount() == 0 || !config.llmEnabled || config.llmApiKey.isBlank()) return report.text();
        try {
            LlmClient.Summary summary = llm.summarizeHourlyErrors(config, report.metrics());
            if ("success".equals(summary.status()) && !summary.text().isBlank())
                return report.text() + "\n\n【AI 排查建议】\n" + redactSecrets(summary.text());
            if (!Thread.currentThread().isInterrupted()) jobs.log("warn", "小时异常监控的 AI 排查建议不可用：" + summary.message());
        } catch (RuntimeException e) {
            jobs.log("warn", "小时异常监控的 AI 排查建议生成失败，已保留原始统计。");
        }
        return report.text();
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
            List<DeliveryTarget> due = config.scheduleEnabled ? targets(config).stream().filter(target -> {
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
                deliverAll(config, endDate, report(config, endDate), due, "scheduled");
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
        if (config.scheduleEnabled) for (DeliveryTarget target : targets(config)) {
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
    public Map<String,Object> testLlm(com.fasterxml.jackson.databind.JsonNode draft) throws Exception {
        Map<String,Object> result = llm.testConnection(configs.preview(draft));
        jobs.log("success".equals(result.get("status")) ? "info" : "warn", "LLM 连接测试：" + result.get("message"));
        return result;
    }

    public String redactSecrets(String message) {
        AppConfig config = configs.snapshot();
        List<String> secrets = new ArrayList<>(List.of(config.p0ApiKey, config.llmApiKey, config.telegramBotToken));
        config.telegramBots.forEach(bot -> secrets.add(bot.token));
        for (String secret : secrets) if (secret != null && !secret.isBlank()) message = message.replace(secret, "[已隐藏]");
        return message;
    }

    public Map<String,Object> summaryResponse(LocalDate endDate) throws IOException {
        AppConfig config = configs.snapshot();
        return summaryResponse(config, report(config, endDate));
    }
    private Map<String,Object> summaryResponse(AppConfig config, ReportService.Report report) {
        LlmClient.Summary summary;
        try {
            // Rounded report text can be identical for different amounts used by the summary.
            Map<String,Object> base = response(report);
            String cacheKey = digest(Json.MAPPER.writeValueAsString(base) + "\n" + config.timezone
                    + "\n" + config.llmEnabled + "\n" + config.llmBaseUrl + "\n" + config.llmModel
                    + "\n" + config.llmApiKey + "\n" + config.llmTimeoutSeconds);
            if (summaryCache.size() >= 100) summaryCache.clear();
            CachedSummary cached = summaryCache.get(cacheKey);
            long ttl = cached != null && "success".equals(cached.value().status()) ? 86400 : 60;
            if (cached == null || !cached.created().plusSeconds(ttl).isAfter(Instant.now())) {
                if (!summariesInProgress.add(cacheKey))
                    return Map.of("text", report.text(), "aiSummary", "", "aiStatus", "failed", "aiMessage", "相同报表的 AI 总结正在生成，请稍后重试。");
                try {
                    Map<String,Object> metrics = new LinkedHashMap<>();
                    for (String field : List.of("startDate", "endDate", "days", "totalCount", "totalFee", "latestCount", "latestFee", "amountsEnabled", "amountSource", "feeComplete", "latestFeeComplete", "missingFeeCount", "channelsBy")) metrics.put(field, base.get(field));
                    for (String field : List.of("amountEstimate", "latestAmountEstimate", "amountCurrency", "amountPriceDate")) {
                        if (base.containsKey(field)) metrics.put(field, base.get(field));
                    }
                    metrics.put("timezone", config.timezone);
                    metrics.put("channelsTop10", rankings(report.channels().stream().limit(10).toList(), report.amountsEnabled()));
                    metrics.put("workflowsTop10", rankings(report.workflows().stream().limit(10).toList(), report.amountsEnabled()));
                    cached = new CachedSummary(Instant.now(), llm.summarize(config, metrics));
                    // Cancellation must allow the next explicit attempt to retry immediately.
                    if (!Thread.currentThread().isInterrupted() && !cached.value().message().contains("超时")) summaryCache.put(cacheKey, cached);
                } finally { summariesInProgress.remove(cacheKey); }
            }
            summary = cached.value();
        } catch (Exception e) {
            summary = new LlmClient.Summary("failed", "", "AI 总结暂不可用，原始报表保持可发送。");
        }
        boolean success = "success".equals(summary.status()) && !summary.text().isBlank();
        if (!success && !"disabled".equals(summary.status())) jobs.log("warn", "AI 总结不可用，继续使用原始报表：" + summary.message());
        return Map.of("text", success ? report.text() + "\n\n【AI 数据总结】\n" + summary.text() : report.text(),
                "aiSummary", success ? summary.text() : "", "aiStatus", success ? "ok" : summary.status(), "aiMessage", summary.message());
    }

    /** Starts a cancellable generation. Its deadline includes report loading and model retries. */
    public synchronized Map<String,Object> startAiTask(com.fasterxml.jackson.databind.JsonNode input) {
        if (input == null || !input.isObject()) throw new IllegalArgumentException("AI 请求应为 JSON 对象。");
        String kind = input.path("kind").asText("");
        if (!Set.of("report", "tasks").contains(kind)) throw new IllegalArgumentException("AI 总结类型无效。");
        AppConfig config = configs.snapshot();
        int seconds = config.llmTimeoutSeconds;
        if (input.has("timeoutSeconds")) {
            if (!input.path("timeoutSeconds").isIntegralNumber() || !input.path("timeoutSeconds").canConvertToInt())
                throw new IllegalArgumentException("AI 超时应为 5–300 秒之间的整数。");
            seconds = input.path("timeoutSeconds").intValue();
        }
        if (seconds < 5 || seconds > 300) throw new IllegalArgumentException("AI 超时应为 5–300 秒之间的整数。");
        config.llmTimeoutSeconds = seconds;
        LocalDate date = kind.equals("report") ? endDate(input.path("endDate").asText("")) : null;
        Map<String,Object> metrics = kind.equals("tasks") ? taskSummaryMetrics(input.path("statistics"), config.timezone) : null;
        aiTasks.entrySet().removeIf(entry -> !entry.getValue().running() && entry.getValue().created.plusSeconds(900).isBefore(Instant.now()));
        if (aiTasks.values().stream().filter(AiTask::running).count() >= 4)
            throw new IllegalStateException("已有 4 个 AI 总结正在生成，请等待完成或取消后再试。");
        while (aiTasks.size() >= MAX_AI_TASKS) {
            var oldest = aiTasks.values().stream().filter(task -> !task.running()).min(Comparator.comparing(task -> task.created));
            if (oldest.isEmpty()) break;
            aiTasks.remove(oldest.get().id, oldest.get());
        }
        AiTask task = new AiTask(seconds);
        aiTasks.put(task.id, task);
        synchronized (task) {
            task.deadline = aiDeadlines.schedule(() -> task.stop("timed_out", "AI 总结达到 " + task.timeoutSeconds + " 秒总超时，已终止请求；原始数据仍可查看。"), seconds, TimeUnit.SECONDS);
            task.future = aiThreads.submit(() -> {
                try {
                    Map<String,Object> result;
                    if (kind.equals("report")) {
                        result = new LinkedHashMap<>(summaryResponse(config, report(config, date)));
                        result.put("aiText", result.getOrDefault("aiSummary", ""));
                    } else result = summarizeTaskDiagnostics(config, metrics);
                    task.finish("complete", result);
                } catch (Exception e) {
                    task.finish("complete", Map.of("aiStatus", "failed", "aiText", "", "aiMessage", redactSecrets(JobManager.safeError(e))));
                }
            });
        }
        return task.snapshot();
    }

    public Map<String,Object> aiTaskStatus(String id) {
        AiTask task = aiTasks.get(Objects.toString(id, ""));
        if (task == null) throw new IllegalArgumentException("AI 任务不存在或已过期，请重新生成。");
        return task.snapshot();
    }

    public Map<String,Object> cancelAiTask(com.fasterxml.jackson.databind.JsonNode input) {
        String id = input == null ? "" : input.path("id").asText("");
        AiTask task = aiTasks.get(id);
        if (task == null) throw new IllegalArgumentException("AI 任务不存在或已过期。");
        task.stop("cancelled", "AI 总结已取消，上游请求已终止；原始数据仍可查看。");
        return task.snapshot();
    }

    public Map<String,Object> taskSummaryResponse(com.fasterxml.jackson.databind.JsonNode input) {
        AppConfig config = configs.snapshot();
        try { return summarizeTaskDiagnostics(config, taskSummaryMetrics(input.path("statistics"), config.timezone)); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("aiStatus", "failed", "aiText", "", "aiMessage", "AI 任务简报已取消，原始统计仍可查看。");
        }
    }

    /** Enrich the brief with bounded, server-generated aggregates, never caller-supplied task content. */
    private Map<String,Object> summarizeTaskDiagnostics(AppConfig config, Map<String,Object> metrics) throws InterruptedException {
        if (!config.llmEnabled || config.llmApiKey.isBlank()) return taskSummaryResult(llm.summarizeTasks(config, metrics));
        Map<String,Object> enriched = new LinkedHashMap<>(metrics);
        var data = Json.MAPPER.valueToTree(metrics);
        Map<String,String> params = new LinkedHashMap<>();
        params.put("start_time", data.path("startTime").asText());
        params.put("end_time", data.path("endTime").asText());
        var filters = data.path("filters");
        for (String field : List.of("task_type", "hash_key", "task_id"))
            if (!filters.path(field).asText("").isBlank()) params.put(field, filters.path(field).asText());
        long nonSuccess = 0;
        for (var entry : data.path("counts").properties())
            if (!entry.getKey().equals("2")) nonSuccess += entry.getValue().longValue();
        Map<String,Object> diagnostics;
        try {
            if (nonSuccess == 0 && data.path("consistent").asBoolean()) {
                Map<String,Object> emptyStatuses = new LinkedHashMap<>();
                for (String status : List.of("-1", "0", "1", "3")) emptyStatuses.put(status,
                        Map.of("complete", true, "fetchedCount", 0, "expectedCount", 0, "truncated", false));
                diagnostics = TaskDiagnostics.summarize(config, List.of(), Instant.now(),
                        Map.of("complete", true, "fetchedCount", 0, "expectedCount", 0, "maxRecords", 2000,
                                "truncated", false, "perStatus", emptyStatuses));
            } else {
                // Preserve most of the user's generation budget for the model itself.
                int diagnosticSeconds = Math.min(10, Math.max(1, config.llmTimeoutSeconds / 3));
                var source = new TaskQueryService(Duration.ofSeconds(diagnosticSeconds)).diagnostics(config, params);
                var node = Json.MAPPER.valueToTree(source).path("diagnostics");
                if (!node.isObject()) throw new IOException("任务诊断汇总不可用。");
                diagnostics = Json.MAPPER.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {});
            }
            diagnostics = new LinkedHashMap<>(diagnostics);
            diagnostics.remove("failureBreakdown");
            diagnostics.put("available", true);
            diagnostics.put("nonSuccessAtStatusQuery", nonSuccess);
            var coverage = Json.MAPPER.valueToTree(diagnostics).path("coverage");
            boolean matches = coverage.path("expectedCount").isIntegralNumber()
                    && coverage.path("expectedCount").asLong() == nonSuccess && data.path("consistent").asBoolean();
            for (String status : List.of("-1", "0", "1", "3")) {
                var expected = coverage.path("perStatus").path(status).path("expectedCount");
                matches &= expected.isIntegralNumber() && data.path("counts").path(status).isIntegralNumber()
                        && expected.asLong() == data.path("counts").path(status).asLong();
            }
            diagnostics.put("matchesStatusSummary", matches);
            if (coverage.path("observedCount").asLong() == 0 && !coverage.path("complete").asBoolean() && nonSuccess > 0) {
                diagnostics.put("available", false);
                diagnostics.put("reason", "本次未读取到可用任务明细，仅依据状态汇总给出核对步骤。");
            }
        } catch (InterruptedException e) { throw e; }
        catch (Exception e) {
            diagnostics = Map.of("available", false, "reason", "未成功任务明细暂未补齐，本次只依据状态汇总，不推断耗时、原因或工作流分布。");
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        enriched.put("diagnostics", diagnostics);
        // Filters still constrain the P0 query, but identifiers do not need to reach the model.
        Map<String,Object> modelFilters = new LinkedHashMap<>();
        if (!filters.path("task_type").asText("").isBlank()) modelFilters.put("task_type", filters.path("task_type").asText());
        if (!filters.path("hash_key").asText("").isBlank()) modelFilters.put("channelSelected", true);
        if (!filters.path("task_id").asText("").isBlank()) modelFilters.put("singleTaskSelected", true);
        enriched.put("filters", modelFilters);
        var result = new LinkedHashMap<>(taskSummaryResult(llm.summarizeTasks(config, enriched)));
        var evidence = Json.MAPPER.valueToTree(diagnostics);
        if (!evidence.path("available").asBoolean()) {
            result.put("analysisNote", "本次基于状态汇总，未成功任务明细暂未补齐。");
        } else {
            long records = evidence.path("coverage").path("observedCount").asLong();
            boolean complete = evidence.path("coverage").path("complete").asBoolean();
            String note = records == 0 && complete ? "诊断取数时未发现未成功记录，可刷新核对最新状态。"
                    : complete ? "已核对 " + records + " 条未成功任务，结合存续时间、更新时间和工作流／渠道分布分析。"
                    : "已读取 " + records + " 条未成功任务样本；诊断尚未覆盖全部记录，结论仅限已读取样本。";
            if (records > 0 && !evidence.path("matchesStatusSummary").asBoolean()) note += " 状态在两次取数间发生变化，明细与卡片计数分别解读。";
            result.put("analysisNote", note);
        }
        return result;
    }

    private static Map<String,Object> taskSummaryResult(LlmClient.Summary summary) {
        boolean success = summary.status().equals("success") && !summary.text().isBlank();
        String message = summary.message().replace("日报统计照常保留", "原始任务统计仍可查看");
        return Map.of("aiStatus", success ? "ok" : summary.status(), "aiText", success ? summary.text() : "", "aiMessage", message);
    }

    /** The endpoint accepts aggregates only; raw tasks and arbitrary client fields never reach the model. */
    private Map<String,Object> taskSummaryMetrics(com.fasterxml.jackson.databind.JsonNode input, String timezone) {
        if (!input.isObject()) throw new IllegalArgumentException("请先查询任务区间统计，再生成 AI 总结。");
        if (input.has("complete") && !input.path("complete").asBoolean())
            throw new IllegalArgumentException("部分状态统计尚未完成，请补齐或缩短查询时间段后再生成 AI 简报。");
        Map<String,Object> metrics = new LinkedHashMap<>();
        LocalDateTime start, end;
        try {
            start = LocalDateTime.parse(input.path("startTime").asText());
            end = LocalDateTime.parse(input.path("endTime").asText());
            if (end.isBefore(start)) throw new DateTimeException("range");
        } catch (DateTimeException e) { throw new IllegalArgumentException("任务统计时间范围无效。"); }
        metrics.put("startTime", start.toString()); metrics.put("endTime", end.toString());
        metrics.put("timezone", timezone); metrics.put("scope", "interval");
        Map<String,String> filters = new LinkedHashMap<>();
        for (var field : Map.of("task_type", "taskType", "hash_key", "hashKey", "task_id", "taskId").entrySet()) {
            var value = input.path("filters").path(field.getKey());
            if (value.isMissingNode()) value = input.path("filters").path(field.getValue());
            if (value.isMissingNode()) continue;
            if (!value.isTextual() || value.textValue().length() > 512 || value.textValue().matches("(?s).*[\\p{Cc}].*"))
                throw new IllegalArgumentException("AI 筛选条件应为最多 512 字符的文本。");
            if (!value.textValue().isBlank()) filters.put(field.getKey(), redactSecrets(value.textValue()));
        }
        metrics.put("filtered", !filters.isEmpty()); metrics.put("filters", filters);
        metrics.put("total", nonNegativeCount(input.path("total")));
        var counts = input.path("counts");
        if (!counts.isObject() || counts.isEmpty() || counts.size() > 32) throw new IllegalArgumentException("任务状态计数无效。");
        Map<String,Long> safeCounts = new LinkedHashMap<>();
        counts.fields().forEachRemaining(entry -> {
            if (!entry.getKey().matches("-?\\d{1,6}")) throw new IllegalArgumentException("任务状态代码无效。");
            safeCounts.put(entry.getKey(), nonNegativeCount(entry.getValue()));
        });
        metrics.put("counts", safeCounts);
        long classified = 0;
        try { for (long count : safeCounts.values()) classified = Math.addExact(classified, count); }
        catch (ArithmeticException e) { throw new IllegalArgumentException("状态统计合计超出有效范围。"); }
        long difference = nonNegativeCount(input.path("total")) - classified;
        metrics.put("snapshotDifference", difference);
        metrics.put("consistent", difference == 0);
        metrics.put("statusMeaning", Map.of("-1", "失败", "0", "处理中", "1", "旧状态（历史处理中，现已少用）", "2", "成功", "3", "加水印中"));
        metrics.put("snapshotNote", "状态与总数分别查询；snapshotDifference 是查询期间的快照差额，不是其他状态。consistent=false 时不计算占比或成功率，只说明独立计数及差额；非端到端成功率。");
        return metrics;
    }

    private static long nonNegativeCount(com.fasterxml.jackson.databind.JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0)
            throw new IllegalArgumentException("任务统计数量应为非负整数。");
        return value.longValue();
    }
    private static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    @Override public void close() {
        aiTasks.values().forEach(task -> task.stop("cancelled", "服务已停止，AI 总结已取消。"));
        aiDeadlines.shutdownNow(); aiThreads.shutdownNow();
        discoveryScheduler.shutdownNow(); hourlyErrors.shutdown(); hourlyPending.shutdown(); scheduler.shutdownNow(); jobs.close();
    }
    public static final class MissingCacheException extends IOException { public MissingCacheException(String message) { super(message); } }
}
