package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/** Optional scheduler lookup. The P0 scan only selects candidates and never waits for the scheduler. */
final class BerniniExecutionSample implements AutoCloseable {
    private static final URI P0 = URI.create("https://p0-function.inaiai.com/api/tasks/list");
    private static final URI STATS = URI.create("https://sch-dashboard.aiaipool.com/api/task_execution_stat/");
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._~-]{0,255}");
    private static final int PER_HOUR = 3;
    static final int HOURS = 48;

    sealed interface Response permits Progress, Report {}
    record Progress(boolean pending, int completed, int total) implements Response {}
    record Stats(int requested, int count, Double avgElapsedSeconds, Double avgExecutionSeconds,
                 Double avgOtherSeconds, Double avgVideoSeconds, int videoCount,
                 Double avgBeforeSeconds, Double avgAfterSeconds, int phaseCount, int retryCount, int retryKnownCount,
                 Double avgPreScheduleSeconds, Double avgSchedulingSeconds, int scheduleCount) {}
    record Report(String endTime, Stats last24, Stats previous24, Stats today, Stats yesterdaySameHours) implements Response {}
    private record Candidate(String uuid, int hour, double elapsed, double created) {}
    private record Schedule(double before, double duration) {}
    private record Phases(double before, double after, Schedule schedule) {}
    private record Measurement(int hour, double elapsed, double execution, double video, Phases phases, Boolean retried) {}

    /** Bounded, deterministic selection regardless of the order in which the P0 pages arrive. */
    static final class Selection {
        private final Map<Integer, TreeMap<String, Candidate>> byHour = new HashMap<>();
        private final MessageDigest digest;

        Selection() {
            try { digest = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }

        void offer(String uuid, int hour, long elapsedMicros, Instant created) {
            if (hour < 0 || hour >= HOURS || uuid == null || !SAFE_ID.matcher(uuid).matches()) return;
            String hash = HexFormat.of().formatHex(digest.digest(uuid.getBytes(StandardCharsets.UTF_8)));
            var bucket = byHour.computeIfAbsent(hour, ignored -> new TreeMap<>());
            bucket.put(hash, new Candidate(uuid, hour, elapsedMicros / 1_000_000.0,
                    created.getEpochSecond() + created.getNano() / 1_000_000_000.0));
            if (bucket.size() > PER_HOUR) bucket.pollLastEntry();
        }

        private List<Candidate> selected() {
            // Interleave hours so that a timeout does not systematically drop the newest period.
            return byHour.values().stream().flatMap(b -> b.entrySet().stream())
                    .sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue).toList();
        }
    }

    private static final class Snapshot {
        final String source, endTime;
        final int total;
        final AtomicInteger completed = new AtomicInteger();
        List<Candidate> waiting;
        Future<Report> result;

        Snapshot(String source, String endTime, List<Candidate> waiting) {
            this.source = source;
            this.endTime = endTime;
            this.waiting = waiting;
            this.total = waiting.size();
        }
    }

    private final URI p0, stats;
    private final Duration budget;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ScheduledExecutorService jobs = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    private Snapshot current;

    BerniniExecutionSample() { this(P0, STATS, Duration.ofSeconds(90)); }

    // Offline tests may substitute a pair of loopback servers, never a custom P0 with the live scheduler.
    BerniniExecutionSample(URI p0, URI stats, Duration budget) {
        if (!(P0.equals(p0) && STATS.equals(stats)) && !(local(p0) && local(stats)))
            throw new IllegalArgumentException("仅支持官方 P0 与调度服务。");
        this.p0 = p0;
        this.stats = stats;
        this.budget = budget;
    }

    private static boolean local(URI uri) {
        return "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
    }

    Selection selection(AppConfig config) {
        return p0.toString().equals(config.p0Endpoint) ? new Selection() : null;
    }

    synchronized void publish(Selection selection, String source, String endTime, Clock clock) {
        if (jobs.isShutdown()) return;
        if (current != null && current.source.equals(source) && current.endTime.equals(endTime) && current.result != null)
            return; // A manual reload of the main report must not repeat the scheduler requests.
        if (current != null) {
            current.waiting = null;
            if (current.result != null) current.result.cancel(true);
        }
        current = null;
        if (selection == null) return;
        long ttl = Duration.between(clock.instant(), OffsetDateTime.parse(endTime).plusHours(1).toInstant()).toMillis();
        if (ttl <= 0) return;
        Snapshot snapshot = new Snapshot(source, endTime, selection.selected());
        current = snapshot;
        // Also discard unused identifiers when no visitor opens the next hourly report.
        jobs.schedule(() -> expire(snapshot), ttl, TimeUnit.MILLISECONDS);
    }

    private synchronized void expire(Snapshot snapshot) {
        snapshot.waiting = null;
        if (current == snapshot) current = null;
    }

    Response get(AppConfig config, String endTime, Clock clock) throws Exception {
        if (!p0.toString().equals(config.p0Endpoint)) throw new IllegalStateException("执行时长抽样仅适用于官方 P0 数据源。");
        String source = StatsService.fingerprint(config, P0Client.resolveApiKey(config));
        Snapshot snapshot;
        synchronized (this) {
            snapshot = current;
            if (snapshot == null || !snapshot.source.equals(source) || !snapshot.endTime.equals(endTime)
                    || !OffsetDateTime.parse(endTime).toInstant().equals(clock.instant().truncatedTo(ChronoUnit.HOURS)))
                throw new IllegalStateException("请先刷新当前整点的 Bernini 小时统计。");
            if (snapshot.result == null) {
                List<Candidate> selected = snapshot.waiting;
                snapshot.waiting = null;
                snapshot.result = jobs.submit(() -> collect(endTime, selected, snapshot.completed));
            }
        }
        try {
            return snapshot.result.get(3, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return new Progress(true, snapshot.completed.get(), snapshot.total);
        } catch (ExecutionException | CancellationException e) {
            throw new IOException("调度执行时长抽样暂不可用。");
        }
    }

    private Report collect(String endTime, List<Candidate> selected, AtomicInteger completed) throws InterruptedException {
        long deadline = System.nanoTime() + budget.toNanos();
        List<Measurement> valid = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(3, Thread.ofVirtual().factory())) {
            var results = new ExecutorCompletionService<Measurement>(pool);
            try {
                for (Candidate c : selected) results.submit(() -> fetch(c));
                for (int i = 0; i < selected.size(); i++) {
                    var response = results.poll(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    if (response == null) break;
                    try {
                        Measurement m = response.get();
                        if (m != null) valid.add(m);
                    } catch (ExecutionException ignored) { /* Failed lookups reduce sample coverage only. */ }
                    completed.incrementAndGet();
                }
            } finally { pool.shutdownNow(); }
        }
        int elapsedHours = OffsetDateTime.parse(endTime).getHour();
        if (elapsedHours == 0) elapsedHours = 24;
        return new Report(endTime, summarize(selected, valid, 24, 48), summarize(selected, valid, 0, 24),
                summarize(selected, valid, 48 - elapsedHours, 48), summarize(selected, valid, 24 - elapsedHours, 24));
    }

    private Measurement fetch(Candidate c) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(stats.resolve(c.uuid)).timeout(Duration.ofSeconds(6))
                .header("Accept", "application/json").GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) return null;
        JsonNode root = Json.MAPPER.readTree(response.body());
        if (root == null || !root.path("success").isBoolean() || !root.path("success").booleanValue()) return null;
        JsonNode task = root.path("data");
        if (!c.uuid.equals(task.path("task_id").textValue())
                || !BerniniMonitor.WORKFLOW.equals(task.path("workflow_name").textValue())) return null;
        JsonNode data = task.path("data");
        JsonNode meta = data.path("execution_meta");
        double execution = seconds(meta.path("total_execution_time"));
        if (!(execution > 0 && execution <= c.elapsed)) return null;
        JsonNode outputs = data.path("media_meta").path("outputs");
        double video = outputs.isArray() && outputs.size() == 1
                ? seconds(outputs.path(0).path("metadata").path("duration_seconds")) : 0;
        JsonNode scheduler = data.path("scheduler_meta");
        JsonNode retries = scheduler.path("retry_count");
        if (retries.isMissingNode()) retries = task.path("scheduler_meta").path("retry_count");
        Boolean retried = null;
        if (retries.isNumber() || retries.isTextual()) {
            double n = retries.asDouble(-1);
            if (Double.isFinite(n) && n >= 0 && n == Math.rint(n)) retried = n > 0;
        }
        return new Measurement(c.hour, c.elapsed, execution, video, phases(c, meta, execution, scheduler), retried);
    }

    private static Phases phases(Candidate c, JsonNode meta, double execution, JsonNode scheduler) {
        double start = seconds(meta.path("start_time")), end = seconds(meta.path("end_time"));
        if (start == 0 || end == 0 || Math.abs((end - start) - execution) > 2) return null;
        double before = start - c.created, after = c.created + c.elapsed - end;
        // Only absorb small inter-service clock skew; the execution match stays usable either way.
        if (before < -2 || after < -2) return null;
        double scheduled = seconds(scheduler.path("scheduler_start"));
        double dispatched = seconds(scheduler.path("scheduler_end"));
        Schedule schedule = null;
        if (scheduled > 0 && dispatched >= scheduled && scheduled >= c.created - 2 && dispatched <= start + 2)
            schedule = new Schedule(Math.max(0, scheduled - c.created), dispatched - scheduled);
        return new Phases(Math.max(0, before), Math.max(0, after), schedule);
    }

    private static double seconds(JsonNode node) {
        if (!node.isNumber() && !node.isTextual()) return 0;
        double value = node.asDouble(0);
        return Double.isFinite(value) && value > 0 ? value : 0;
    }

    private static Stats summarize(List<Candidate> selected, List<Measurement> valid, int start, int end) {
        int requested = 0, count = 0, videoCount = 0, phaseCount = 0, retryCount = 0, retryKnownCount = 0, scheduleCount = 0;
        double elapsed = 0, execution = 0, other = 0, video = 0, before = 0, after = 0;
        double preSchedule = 0, scheduling = 0;
        for (Candidate c : selected) if (c.hour >= start && c.hour < end) requested++;
        for (Measurement m : valid) {
            if (m.hour < start || m.hour >= end) continue;
            count++;
            elapsed += m.elapsed;
            execution += m.execution;
            other += m.elapsed - m.execution;
            if (m.video > 0) { video += m.video; videoCount++; }
            if (m.phases != null) {
                phaseCount++;
                before += m.phases.before;
                after += m.phases.after;
                if (m.phases.schedule != null) {
                    scheduleCount++;
                    preSchedule += m.phases.schedule.before;
                    scheduling += m.phases.schedule.duration;
                }
            }
            if (m.retried != null) {
                retryKnownCount++;
                if (m.retried) retryCount++;
            }
        }
        return new Stats(requested, count, count == 0 ? null : elapsed / count, count == 0 ? null : execution / count,
                count == 0 ? null : other / count, videoCount == 0 ? null : video / videoCount, videoCount,
                phaseCount == 0 ? null : before / phaseCount, phaseCount == 0 ? null : after / phaseCount,
                phaseCount, retryCount, retryKnownCount, scheduleCount == 0 ? null : preSchedule / scheduleCount,
                scheduleCount == 0 ? null : scheduling / scheduleCount, scheduleCount);
    }

    @Override public synchronized void close() {
        if (current != null && current.result != null) current.result.cancel(true);
        current = null;
        jobs.shutdownNow();
        client.shutdownNow();
    }
}
