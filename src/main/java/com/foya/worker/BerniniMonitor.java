package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static com.foya.worker.TaskQueryService.text;

/** A single shared, on-demand snapshot. The report contains only aggregate data. */
final class BerniniMonitor implements AutoCloseable {
    static final String WORKFLOW = "bernini-r-video-watermark-removal-crypt";
    static final String TASK_TYPE = "video_remove_watermark_bernini";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).withZone(ZONE);
    private static final int HOURS = 7 * 24;
    // The list API filters creation times. Include tasks created before the first displayed hour.
    private static final int LOOKBACK = 48;
    private static final int SLICE_HOURS = 4;
    private static final int SLICES = (HOURS + LOOKBACK) / SLICE_HOURS;

    record DurationStats(int count, Double avgSeconds, Double p50Seconds, Double p95Seconds, int over30mCount) {}
    record Hour(String startTime, int count, DurationStats duration, int createdCount, int failedCount) {}
    record Day(String date, DurationStats duration) {}
    sealed interface Response permits Report, Progress {}
    record Report(String workflowName, String taskType, String timezone, String startTime, String endTime,
                  String queriedAt, int lookbackHours, List<Hour> hours, int total, int updatedAtCount,
                  int invalidTimeCount, List<Day> days, DurationStats last24, DurationStats previous24,
                  DurationStats week, DurationStats today, DurationStats yesterdaySameHours) implements Response {}
    record Progress(boolean pending, int completedSlices, int totalSlices) implements Response {}
    private record Run(String source, Instant end, AtomicInteger completed, Future<Report> result) {}

    private final TaskQueryService queries;
    private final Clock clock;
    private final BerniniExecutionSample sample;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private Run current;

    BerniniMonitor(TaskQueryService queries, Clock clock) {
        this(queries, clock, new BerniniExecutionSample());
    }

    BerniniMonitor(TaskQueryService queries, Clock clock, BerniniExecutionSample sample) {
        this.queries = queries;
        this.clock = clock;
        this.sample = sample;
    }

    BerniniExecutionSample.Response execution(AppConfig config, String endTime) throws Exception {
        return sample.get(config, endTime, clock);
    }

    Response get(AppConfig config, boolean refresh, boolean poll) throws Exception {
        String key = P0Client.resolveApiKey(config);
        Run run = start(config, key, refresh);
        try {
            return poll ? run.result().get(3, TimeUnit.SECONDS) : run.result().get();
        } catch (TimeoutException e) {
            return new Progress(true, run.completed().get(), SLICES);
        } catch (ExecutionException e) {
            // A failure between polls must be delivered to the browser before allowing a retry.
            synchronized (this) { if (current == run) current = null; }
            throw cause(e);
        } catch (CancellationException e) {
            throw new IOException("统计窗口或数据源已变更，请重新查询。");
        }
    }

    private synchronized Run start(AppConfig config, String key, boolean refresh) {
        String source = StatsService.fingerprint(config, key);
        Instant end = clock.instant().atZone(ZONE).truncatedTo(ChronoUnit.HOURS).toInstant();
        if (current != null) {
            if (current.source().equals(source) && current.end().equals(end)
                    && (!refresh || !current.result().isDone())) return current;
            current.result().cancel(true);
        }
        AtomicInteger completed = new AtomicInteger();
        current = new Run(source, end, completed, executor.submit(() -> load(config, key, end, completed)));
        return current;
    }

    private Report load(AppConfig config, String key, Instant end, AtomicInteger completed) throws Exception {
        ZoneId sourceZone = ZoneId.of(config.timezone);
        Counts counts = new Counts(end.minus(HOURS, ChronoUnit.HOURS), sample.selection(config));
        ZonedDateTime from = counts.start.minus(LOOKBACK, ChronoUnit.HOURS).atZone(sourceZone);
        Map<String, String> filters = Map.of("task_type", TASK_TYPE);
        long deadline = queries.rangeDeadline(new TaskQueryService.Window(from, end.atZone(sourceZone), filters));
        try (ExecutorService pool = Executors.newFixedThreadPool(4, Thread.ofVirtual().factory())) {
            var finished = new ExecutorCompletionService<Void>(pool);
            try {
                for (int i = 0; i < SLICES; i++) {
                    ZonedDateTime time = from.plusHours((long) i * SLICE_HOURS);
                    var slice = new TaskQueryService.Window(time, time.plusHours(SLICE_HOURS).minusNanos(1_000), filters);
                    finished.submit(() -> {
                        readSlice(config, key, slice, deadline, counts);
                        return null;
                    });
                }
                for (int i = 0; i < SLICES; i++) {
                    finished.take().get();
                    completed.incrementAndGet();
                }
            } catch (ExecutionException e) {
                throw cause(e);
            } finally {
                pool.shutdownNow();
            }
        }
        // Retain only elapsed microseconds during aggregation. All ranges pool the individual
        // tasks in their completion hours, so a quiet hour has no extra weight.
        long[][] micros = Arrays.stream(counts.hourly).map(b -> b.build().toArray()).toArray(long[][]::new);
        List<Hour> hours = new ArrayList<>(HOURS);
        for (int i = 0; i < HOURS; i++) {
            DurationStats duration = summarize(micros, i, i + 1);
            hours.add(new Hour(TIME.format(counts.start.plus(i, ChronoUnit.HOURS)), duration.count(), duration,
                    counts.created[i], counts.failed[i]));
        }
        List<Day> days = new ArrayList<>();
        int lastDayStart = 0;
        for (int first = 0; first < HOURS;) {
            ZonedDateTime local = counts.start.plus(first, ChronoUnit.HOURS).atZone(ZONE);
            int next = Math.min(HOURS, first + 24 - local.getHour());
            days.add(new Day(local.toLocalDate().toString(), summarize(micros, first, next)));
            lastDayStart = first;
            first = next;
        }
        // At a midnight cutoff the last included date is the full day that just ended.
        DurationStats week = summarize(micros, 0, HOURS);
        var report = new Report(WORKFLOW, TASK_TYPE, ZONE.getId(), TIME.format(counts.start), TIME.format(end),
                TIME.format(clock.instant()), LOOKBACK, List.copyOf(hours), week.count(), counts.updated, counts.invalid,
                List.copyOf(days), summarize(micros, HOURS - 24, HOURS), summarize(micros, HOURS - 48, HOURS - 24),
                week, days.getLast().duration(), summarize(micros, lastDayStart - 24, HOURS - 24));
        sample.publish(counts.selection, StatsService.fingerprint(config, key), report.endTime(), clock);
        return report;
    }

    private static DurationStats summarize(long[][] micros, int start, int end) {
        long[] values = Arrays.stream(micros, start, end).flatMapToLong(Arrays::stream).sorted().toArray();
        int n = values.length;
        if (n == 0) return new DurationStats(0, null, null, null, 0);
        long sum = 0;
        int over30m = 0;
        for (long value : values) {
            sum += value;
            if (value > 30L * 60 * 1_000_000) over30m++;
        }
        double median = (values[(n - 1) / 2] + values[n / 2]) / 2_000_000.0;
        double p95 = values[Math.ceilDiv(95 * n, 100) - 1] / 1_000_000.0;
        return new DurationStats(n, sum / (n * 1_000_000.0), median, p95, over30m);
    }

    private void readSlice(AppConfig config, String key, TaskQueryService.Window window, long deadline, Counts counts) throws Exception {
        Long expected = null;
        int received = 0, size = 1_000;
        Set<Set<String>> pages = new HashSet<>();
        for (int page = 1; page <= TaskQueryService.MAX_QUERY_PAGES; page++) {
            // All states are needed for the incoming volume and current failures of that cohort.
            var result = queries.request(config, key, window, null, page, size, deadline);
            if (page == 1) size = result.pageSize();
            if (result.pageSize() != size || result.rows().size() > size)
                throw new IOException("P0 返回的分页大小不一致。");
            if (result.total() != null) {
                if (expected != null && !expected.equals(result.total()))
                    throw new IOException("P0 分页总数发生变化，请重新查询。");
                expected = result.total();
            }
            Set<String> ids = new HashSet<>();
            for (JsonNode row : result.rows()) {
                String id = text(row, "uuid", "id");
                if (id.isBlank()) throw new IOException("P0 缺少任务记录标识，无法去重。");
                ids.add(id);
                counts.accept(row, id, window.start().getZone());
            }
            if (!ids.isEmpty() && !pages.add(ids)) throw new IOException("P0 返回重复分页，请重新查询。");
            received += result.rows().size();
            if (expected != null && (received > expected || received == expected && Boolean.TRUE.equals(result.hasMore())))
                throw new IOException("P0 分页数量与总数冲突。");
            if (expected != null && received == expected) return;
            if (result.rows().isEmpty() || Boolean.FALSE.equals(result.hasMore())) {
                if (expected != null) throw new IOException("P0 提前结束分页，Bernini 统计未完成。");
                return;
            }
        }
        throw new IOException("Bernini 统计分页超过安全上限。");
    }

    private static final class Counts {
        final Instant start;
        final BerniniExecutionSample.Selection selection;
        final LongStream.Builder[] hourly = new LongStream.Builder[HOURS];
        final int[] created = new int[HOURS], failed = new int[HOURS];
        final Set<String> seen = new HashSet<>();
        int updated, invalid;

        Counts(Instant start, BerniniExecutionSample.Selection selection) {
            this.start = start;
            this.selection = selection;
            Arrays.setAll(hourly, i -> LongStream.builder());
        }

        void accept(JsonNode row, String id, ZoneId zone) throws IOException {
            String name = text(row, "workflow_name", "workflowName");
            if (name.isBlank()) name = text(row.path("workflow"), "name");
            if (!WORKFLOW.equals(name)) return;
            if (!TASK_TYPE.equals(P0Client.workflow(row))) throw new IOException("P0 返回的 Bernini 任务类型不匹配。");
            int status;
            try { status = Integer.parseInt(text(row, "status")); }
            catch (NumberFormatException e) { throw new IOException("P0 返回的 Bernini 任务状态缺失或无效。"); }
            Instant createdAt = P0Client.parseTime(TaskQueryService.createdTime(row), zone);
            synchronized (this) {
                if (!seen.add(id)) return;
                // A creation stays in its own cohort even if completion is later or unusable.
                if (!createdAt.isBefore(start)) {
                    int index = (int) ChronoUnit.HOURS.between(start, createdAt);
                    created[index]++;
                    if (status == -1) failed[index]++;
                }
            }
            if (status != 2) return;
            String completion = text(row, "completed_at", "finished_at", "completedAt", "finishedAt",
                    "completed_time", "finished_time", "finish_time", "complete_time");
            boolean fallback = completion.isBlank();
            if (fallback) completion = text(row, "updated_at", "updatedAt", "update_time", "updateTime");
            Instant time;
            try { time = P0Client.parseTime(completion, zone); }
            catch (IOException e) { throw new IOException("Bernini 成功任务缺少可识别的完成时间或最后更新时间。"); }
            synchronized (this) {
                // P0 can return a stale update timestamp from before this task was created.
                // Count these exclusions once, only for creations in the displayed window.
                if (time.isBefore(createdAt)) {
                    if (!createdAt.isBefore(start)) invalid++;
                    return;
                }
                if (time.isBefore(start)) return;
                long index = ChronoUnit.HOURS.between(start, time);
                if (index >= HOURS) return;
                long micros = ChronoUnit.MICROS.between(createdAt, time);
                hourly[(int) index].add(micros);
                if (selection != null) selection.offer(row.path("uuid").textValue(),
                        (int) index - (HOURS - BerniniExecutionSample.HOURS), micros, createdAt);
                if (fallback) updated++;
            }
        }
    }

    private static Exception cause(ExecutionException e) {
        return e.getCause() instanceof Exception cause ? cause : new IOException("Bernini 统计未完成。");
    }

    @Override public synchronized void close() {
        if (current != null) current.result().cancel(true);
        executor.shutdownNow();
        sample.close();
    }
}
