package com.foya.worker;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;

public final class StatsService {
    private final DailyCacheStore cacheStore;
    private final P0Client client;
    public record Progress(String date, int completedHours, int totalHours, int requests, long count) {}
    private record WorkflowSample(String name, Instant createdAt) {
        // Hour and page completion order cannot break ties.
        static final BinaryOperator<WorkflowSample> LATEST = BinaryOperator.maxBy(
                Comparator.comparing(WorkflowSample::createdAt).thenComparing(WorkflowSample::name));
    }

    private static final class Aggregate {
        long count;
        long missingFeeCount;
        BigDecimal fee = BigDecimal.ZERO;
        BigDecimal imageUnits = BigDecimal.ZERO;
        long imageKnownCount;
        BigDecimal outputSeconds = BigDecimal.ZERO;
        long outputKnownCount;
        BigDecimal inputAudioSeconds = BigDecimal.ZERO;
        long inputAudioKnownCount;

        void add(P0Client.Task task) {
            count++;
            if (task.fee() == null) missingFeeCount++;
            else fee = fee.add(task.fee());
            DailyStats.Billing billing = task.billing();
            if (billing == null) return;
            imageUnits = imageUnits.add(billing.imageUnits());
            imageKnownCount += billing.imageKnownCount();
            outputSeconds = outputSeconds.add(billing.outputSeconds());
            outputKnownCount += billing.outputKnownCount();
            inputAudioSeconds = inputAudioSeconds.add(billing.inputAudioSeconds());
            inputAudioKnownCount += billing.inputAudioKnownCount();
        }

        DailyStats.Bucket bucket(DailyStats.BucketKey key) {
            var billing = new DailyStats.Billing(key.workflowName(), key.imageTier(), key.videoTier(),
                    imageUnits, imageKnownCount, outputSeconds, outputKnownCount, inputAudioSeconds, inputAudioKnownCount);
            return new DailyStats.Bucket(key.hashKey(), key.taskType(), count, fee, missingFeeCount, billing);
        }
    }

    public StatsService(Path dataDir) { this(new RemoteDailyCacheStore()); }
    StatsService(Path dataDir, P0Client client) { this(new RemoteDailyCacheStore(), client); }
    StatsService(DailyCacheStore cacheStore) { this(cacheStore, new P0Client()); }
    StatsService(DailyCacheStore cacheStore, P0Client client) {
        this.cacheStore = Objects.requireNonNull(cacheStore);
        this.client = Objects.requireNonNull(client);
    }

    public DailyStats pullDay(AppConfig config, LocalDate day, boolean force, Consumer<Progress> progress) throws Exception {
        ZoneId zone = ZoneId.of(config.timezone);
        if (!day.isBefore(LocalDate.now(zone))) throw new IllegalArgumentException("只能拉取已结束的完整日期");
        String apiKey = P0Client.resolveApiKey(config);
        String fingerprint = fingerprint(config, apiKey);
        if (!force) {
            DailyStats cached = readDay(config, day, fingerprint, billingFingerprint(config, apiKey), legacyFingerprint(config, apiKey));
            if (cached != null) return cached;
        }
        ZonedDateTime start = day.atStartOfDay(zone);
        ZonedDateTime finish = day.plusDays(1).atStartOfDay(zone);
        List<ZonedDateTime[]> slices = new ArrayList<>();
        for (ZonedDateTime cursor = start; cursor.isBefore(finish); cursor = cursor.plusHours(1)) {
            ZonedDateTime end = cursor.plusHours(1);
            if ("datetime".equals(config.p0TimeFormat) && !end.toLocalDateTime().isAfter(cursor.toLocalDateTime()))
                throw new IllegalArgumentException("该日期包含夏令时回拨，请将 p0 时间参数格式改为 Unix 秒或毫秒以避免重复时段");
            slices.add(new ZonedDateTime[]{cursor, end.isAfter(finish) ? finish : end});
        }
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        AtomicLong count = new AtomicLong();
        Map<DailyStats.BucketKey, Aggregate> totals = new HashMap<>();
        Map<String, WorkflowSample> latest = new HashMap<>();
        Set<String> feeWarnings = new LinkedHashSet<>();
        Set<String> seenIds = ConcurrentHashMap.newKeySet();
        Set<String> seenWorkflows = ConcurrentHashMap.newKeySet();
        Consumer<Progress> observer = progress == null ? p -> {} : progress;
        Runnable notifyProgress = () -> observer.accept(new Progress(day.toString(), completed.get(), slices.size(), requests.get(), count.get()));
        notifyProgress.run();
        ExecutorService pool = Executors.newFixedThreadPool(6, Thread.ofPlatform().name("p0-hour-", 0).factory());
        CompletionService<Void> completions = new ExecutorCompletionService<>(pool);
        List<Future<Void>> futures = new ArrayList<>();
        try {
            for (ZonedDateTime[] slice : slices) futures.add(completions.submit(() -> {
                Runnable requested = () -> { requests.incrementAndGet(); notifyProgress.run(); };
                Consumer<List<P0Client.Task>> aggregateSuccess = rows -> {
                    for (P0Client.Task task : rows) {
                        if (!inSlice(task, slice)) continue;
                        if (task.id() != null && !seenIds.add(task.id())) continue;
                        synchronized (totals) {
                            var key = DailyStats.BucketKey.from(task.hashKey(), task.taskType(), task.billing());
                            totals.computeIfAbsent(key, ignored -> new Aggregate()).add(task);
                            if (task.feeWarning() != null && feeWarnings.size() < 10) feeWarnings.add(task.feeWarning());
                        }
                        count.incrementAndGet();
                    }
                };
                // A compatible source can omit status. In that case use its filtered result for
                // the entire hour, so no successes from earlier pages are counted twice.
                List<P0Client.Task> successes = new ArrayList<>();
                AtomicBoolean needFiltered = new AtomicBoolean();
                client.pullAllStatusesHour(config, apiKey, slice[0], slice[1], rows -> {
                    for (P0Client.Task task : rows) {
                        if (!inSlice(task, slice)) continue;
                        if (task.status().isEmpty()) needFiltered.set(true);
                        if ("2".equals(task.status())) successes.add(task);
                        String name = task.billing().workflowName();
                        if (task.taskType().isBlank() || name.isBlank()) continue;
                        if (task.id() != null && !seenWorkflows.add(task.id())) continue;
                        synchronized (latest) {
                            latest.merge(task.taskType(), new WorkflowSample(name, task.createdAt()), WorkflowSample.LATEST);
                        }
                    }
                }, requested);
                if (needFiltered.get()) client.pullHour(config, apiKey, slice[0], slice[1], aggregateSuccess, requested);
                else aggregateSuccess.accept(successes);
                completed.incrementAndGet();
                notifyProgress.run();
                return null;
            }));
            for (int i = 0; i < slices.size(); i++) {
                try { completions.take().get(); }
                catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof Exception exception) throw exception;
                    throw new IOException("p0 拉取失败，未更新当天缓存");
                }
            }
            DailyStats result = new DailyStats();
            result.schemaVersion = DailyStats.BILLING_SCHEMA;
            result.date = day.toString();
            result.timezone = config.timezone;
            result.fetchedAt = Instant.now().toString();
            result.sourceFingerprint = fingerprint;
            result.requestCount = requests.get();
            latest.forEach((type, sample) -> result.latestWorkflows.put(type,
                    new DailyStats.WorkflowObservation(sample.name(), sample.createdAt().toString())));
            Comparator<DailyStats.BucketKey> order = Comparator.comparing(DailyStats.BucketKey::hashKey)
                    .thenComparing(DailyStats.BucketKey::taskType)
                    .thenComparing(DailyStats.BucketKey::workflowName)
                    .thenComparing(DailyStats.BucketKey::imageTier)
                    .thenComparing(DailyStats.BucketKey::videoTier);
            totals.entrySet().stream().sorted(Map.Entry.comparingByKey(order)).forEach(entry -> {
                Aggregate a = entry.getValue();
                result.buckets.add(a.bucket(entry.getKey()));
                result.totalCount += a.count;
                result.missingFeeCount += a.missingFeeCount;
                result.totalFee = result.totalFee.add(a.fee);
            });
            result.feeWarnings = new ArrayList<>(feeWarnings);
            cacheStore.write(config, result);
            return result;
        } finally {
            futures.forEach(f -> f.cancel(true));
            pool.shutdownNow();
            try { pool.awaitTermination(5, TimeUnit.SECONDS); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
    }

    private static boolean inSlice(P0Client.Task task, ZonedDateTime[] slice) {
        if (task.createdAt() == null)
            throw new IllegalArgumentException("p0 任务缺少创建时间，无法安全校验统计日期和小时边界，未写入当天缓存");
        return !task.createdAt().isBefore(slice[0].toInstant()) && task.createdAt().isBefore(slice[1].toInstant());
    }

    /** Returns a complete contiguous range, refusing to label a partial report as complete. */
    public List<DailyStats> cachedDays(AppConfig config, LocalDate endDate, int days) throws IOException {
        List<DailyStats> result = availableCachedDays(config, endDate, days);
        if (result.size() != days) {
            Set<String> found = new HashSet<>();
            result.forEach(d -> found.add(d.date));
            List<String> missing = new ArrayList<>();
            for (int i = 0; i < days; i++) if (!found.contains(endDate.minusDays(i).toString())) missing.add(endDate.minusDays(i).toString());
            throw new IOException("报表缺少完整缓存：" + String.join("、", missing) + "。请先补拉统计数据。");
        }
        return result;
    }

    /** Available complete days for cache inventory; incompatible or missing days are omitted. */
    public List<DailyStats> availableCachedDays(AppConfig config, LocalDate endDate, int days) throws IOException {
        if (days < 1 || days > 366) throw new IllegalArgumentException("缓存查询天数必须在 1–366 之间");
        String apiKey = P0Client.resolveApiKey(config);
        String fingerprint = fingerprint(config, apiKey);
        String billing = billingFingerprint(config, apiKey);
        String legacy = legacyFingerprint(config, apiKey);
        List<DailyStats> result = new ArrayList<>();
        for (int i = 0; i < days; i++) {
            DailyStats stats = readDay(config, endDate.minusDays(i), fingerprint, billing, legacy);
            if (stats != null) result.add(stats);
        }
        return result;
    }

    public List<Map<String, Object>> cacheIndex(AppConfig config) throws IOException {
        String apiKey = P0Client.resolveApiKey(config);
        Set<LocalDate> dates = new TreeSet<>(Comparator.reverseOrder());
        dates.addAll(cacheStore.dates(config, fingerprint(config, apiKey)));
        dates.addAll(cacheStore.dates(config, billingFingerprint(config, apiKey)));
        dates.addAll(cacheStore.dates(config, legacyFingerprint(config, apiKey)));
        return dates.stream().map(date -> Map.<String, Object>of("date", date.toString(), "remote", true)).toList();
    }

    private DailyStats readDay(AppConfig config, LocalDate day, String fingerprint, String billing, String legacy) throws IOException {
        DailyStats result = readDay(config, day, fingerprint);
        if (result == null) result = readDay(config, day, billing);
        return result == null ? readDay(config, day, legacy) : result;
    }

    private DailyStats readDay(AppConfig config, LocalDate day, String fingerprint) throws IOException {
        DailyStats result = cacheStore.read(config, day, fingerprint);
        if (result == null) return null;
        if ((result.schemaVersion != DailyStats.LEGACY_SCHEMA && result.schemaVersion != DailyStats.BILLING_SCHEMA)
                || !day.toString().equals(result.date) || !fingerprint.equals(result.sourceFingerprint)
                || result.fetchedAt == null || result.timezone == null || result.buckets == null || result.totalFee == null) return null;
        long totalCount = 0;
        long missingFeeCount = 0;
        BigDecimal totalFee = BigDecimal.ZERO;
        Set<DailyStats.BucketKey> keys = new HashSet<>();
        for (DailyStats.Bucket bucket : result.buckets) {
            if (bucket == null || !bucket.validFor(result.schemaVersion) || !keys.add(bucket.key())) return null;
            totalCount += bucket.count();
            missingFeeCount += bucket.missingFeeCount();
            totalFee = totalFee.add(bucket.fee());
        }
        if (totalCount != result.totalCount || totalFee.compareTo(result.totalFee) != 0 || missingFeeCount != result.missingFeeCount) return null;
        return result;
    }

    static String fingerprint(AppConfig config, String apiKey) {
        return fingerprint(config, apiKey, "iso-microseconds-uuid-billing-all-workflows-v4");
    }

    static String billingFingerprint(AppConfig config, String apiKey) {
        return fingerprint(config, apiKey, "iso-microseconds-uuid-billing-v3");
    }

    static String legacyFingerprint(AppConfig config, String apiKey) {
        return fingerprint(config, apiKey, "iso-microseconds-uuid-v2");
    }

    private static String fingerprint(AppConfig config, String apiKey, String countingContract) {
        try {
            // Counting-contract changes must not reuse aggregates produced by the old query/identity rules.
            String source = "counting=" + countingContract + "\n" + config.p0Endpoint + "\n" + config.timezone
                    + "\n" + config.p0TimeFormat + "\nstatus=2\n" + apiKey;
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException("无法计算缓存数据源标识", e); }
    }
}
