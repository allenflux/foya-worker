package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** Interactive, read-only P0 queries; its deadline and retries are independent of batch pulls. */
public final class TaskQueryService {
    static final List<Integer> STATUSES = List.of(-1, 0, 1, 2, 3);
    private static final URI P0_LIST_ENDPOINT = URI.create("https://p0-function.inaiai.com/api/tasks/list");
    private static final URI P0_PUBLIC_ORIGIN = URI.create("https://p0-api.inaiai.com/");
    private static final Pattern SENSITIVE_FIELD = Pattern.compile(".*(apikey|api_key|token|authorization|password|secret|credential|cookie).*", Pattern.CASE_INSENSITIVE);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Duration budget;
    private final Duration longRangeBudget;
    private static final int RANGE_PARALLELISM = 4;
    private final Semaphore rangeCountSlots = new Semaphore(RANGE_PARALLELISM, true);
    private final String uuidApiKey;
    private final URI uuidApiOrigin;
    private final URI officialListEndpoint;

    public TaskQueryService() {
        this(Duration.ofSeconds(20), Duration.ofMinutes(6), System.getenv("P0_UUID_API_KEY"), P0_PUBLIC_ORIGIN, P0_LIST_ENDPOINT);
    }
    TaskQueryService(Duration budget) { this(budget, System.getenv("P0_UUID_API_KEY"), P0_PUBLIC_ORIGIN); }
    TaskQueryService(Duration budget, String uuidApiKey, URI uuidApiOrigin) {
        this(budget, budget, uuidApiKey, uuidApiOrigin, P0_LIST_ENDPOINT);
    }
    TaskQueryService(Duration budget, Duration longRangeBudget, String uuidApiKey, URI uuidApiOrigin, URI officialListEndpoint) {
        this.budget = budget;
        this.longRangeBudget = longRangeBudget;
        this.uuidApiKey = Objects.toString(uuidApiKey, "").strip();
        this.uuidApiOrigin = uuidApiOrigin;
        this.officialListEndpoint = officialListEndpoint;
    }

    record Window(ZonedDateTime start, ZonedDateTime end, Map<String, String> filters) {}

    private static boolean longRange(Window window) {
        return window.end().isAfter(window.start().plusHours(24));
    }

    long rangeDeadline(Window window) {
        return System.nanoTime() + (longRange(window) ? longRangeBudget : budget).toNanos();
    }

    static List<Window> dayWindows(Window window) {
        if (!longRange(window)) return List.of(window);
        List<Window> parts = new ArrayList<>();
        ZonedDateTime start = window.start();
        // Inclusive microsecond ends also serialize to the last Unix millisecond
        // or second before midnight when the compatible source uses those units.
        while (true) {
            ZonedDateTime next = start.toLocalDate().plusDays(1).atStartOfDay(start.getZone());
            if (next.isAfter(window.end())) break;
            parts.add(new Window(start, next.minusNanos(1_000), window.filters()));
            start = next;
        }
        parts.add(new Window(start, window.end(), window.filters()));
        return parts;
    }
    record Page(List<JsonNode> rows, Long total, Boolean hasMore, int pageSize) {}
    static final class TaskNotFoundException extends IOException {
        TaskNotFoundException() { super("未找到匹配的 P0 任务。"); }
    }
    private static final int DIAGNOSTIC_RECORDS_PER_STATUS = 500;
    private static final int MAX_QUERY_PAGES = 100;
    private static final List<Integer> DIAGNOSTIC_STATUSES = List.of(-1, 0, 1, 3);
    private static final class DiagnosticSample {
        final List<JsonNode> rows = new ArrayList<>();
        Long expectedCount;
        boolean complete;
        boolean truncated;
        boolean hasPaginationMetadata;
        String error;

        synchronized List<JsonNode> rows() { return List.copyOf(rows); }
        synchronized Map<String,Object> coverage() {
            Map<String,Object> value = new LinkedHashMap<>();
            value.put("fetchedCount", rows.size()); value.put("expectedCount", expectedCount);
            value.put("complete", complete); value.put("truncated", truncated);
            if (error != null) value.put("error", error);
            return value;
        }
        synchronized void failed() {
            complete = false;
            error = "该状态诊断数据未完整读取，可缩短时间段后重试。";
        }
    }

    public Map<String, Object> list(AppConfig config, Map<String, String> params) throws Exception {
        Window window = window(config, params);
        long deadline = rangeDeadline(window);
        Integer status = status(params.get("status"));
        int page = integer(params.get("page"), 1, 1, 100_000, "页码");
        int pageSize = integer(params.get("page_size"), 50, 1, 200, "每页条数");
        String apiKey = P0Client.resolveApiKey(config);
        // P0 orders by created_at and _id descending. Compatible endpoints can use a different order.
        List<Window> parts = officialListEndpoint.equals(URI.create(config.p0Endpoint))
                ? queryWindows(window, dayWindows(window), status, true) : List.of(window);
        Page result = parts.size() > 1
                ? listRecentFirst(config, apiKey, parts, status, page, pageSize, deadline)
                : request(config, apiKey, window, status, page, pageSize, deadline);
        long endOffset = (long) (page - 1) * result.pageSize() + result.rows().size();
        if (result.total() != null && (Boolean.FALSE.equals(result.hasMore()) && endOffset < result.total()
                || Boolean.TRUE.equals(result.hasMore()) && endOffset >= result.total()))
            throw new IOException("p0 返回的分页总数与后续页标识冲突。");
        List<String> secrets = secrets(config, apiKey);
        List<ObjectNode> rows = result.rows().stream().map(row -> taskView(config, row, secrets)).toList();
        Map<String, Object> response = base(config, window);
        response.put("items", rows);
        response.put("page", page);
        response.put("pageSize", result.pageSize());
        response.put("total", result.total());
        response.put("hasMore", result.hasMore() != null ? result.hasMore()
                : result.total() != null ? (long) (page - 1) * result.pageSize() + rows.size() < result.total() : !rows.isEmpty());
        return response;
    }

    private Page listRecentFirst(AppConfig config, String key, List<Window> windows, Integer status,
                                 int page, int pageSize, long deadline) throws Exception {
        List<JsonNode> rows = new ArrayList<>(pageSize);
        Set<String> seen = new HashSet<>();
        long startOffset = (long) (page - 1) * pageSize;
        long endOffset = startOffset + pageSize;
        long counted = 0;
        for (int i = windows.size() - 1; i >= 0; i--) {
            Window current = windows.get(i);
            Page first = request(config, key, current, status, 1, pageSize, deadline);
            if (first.total() == null) throw new IOException("P0 分段列表缺少分页总数，无法定位任务。");
            long before = counted;
            counted = Math.addExact(counted, first.total());
            long localStart = Math.max(0, startOffset - before);
            long localEnd = Math.min(first.total(), endOffset - before);
            int size = first.pageSize();
            while (localStart < localEnd) {
                int localPage = Math.toIntExact(localStart / size + 1);
                Page part = localPage == 1 ? first : request(config, key, current, status, localPage, size, deadline);
                long partOffset = (long) (localPage - 1) * size;
                int expected = (int) Math.min(size, first.total() - partOffset);
                if (!first.total().equals(part.total()) || size != part.pageSize() || part.rows().size() != expected
                        || part.hasMore() != null && part.hasMore() != (partOffset + expected < first.total()))
                    throw new IOException("P0 分段分页数据不一致，请重新查询。");
                int from = (int) (localStart - partOffset);
                int to = (int) Math.min(expected, localEnd - partOffset);
                for (JsonNode row : part.rows().subList(from, to)) {
                    String id = text(row, "uuid", "id");
                    if (!id.isBlank() && !seen.add(id)) throw new IOException("P0 分段分页出现重复任务，请重新查询。");
                    rows.add(row);
                }
                localStart = partOffset + to;
            }
            // A full last page may be followed only by empty slices. Check until we find
            // another row or exhaust the range before offering a next page.
            if (counted > endOffset && i > 0) return new Page(rows, null, true, pageSize);
        }
        return new Page(rows, counted, counted > endOffset, pageSize);
    }

    public Map<String, Object> lookup(AppConfig config, JsonNode input) throws Exception {
        long deadline = System.nanoTime() + budget.toNanos();
        if (!input.isObject() || input.has("uuid") == input.has("task_id"))
            throw new IllegalArgumentException("请提供一个 UUID 或 Task ID。");
        boolean byUuid = input.has("uuid");
        String field = byUuid ? "uuid" : "task_id";
        String id = input.path(field).textValue();
        if (id == null || id.isBlank() || id.length() > 256 || id.matches("(?s).*[\\p{Cc}].*"))
            throw new IllegalArgumentException("请输入有效的 UUID 或 Task ID，最多 256 字符且不能含控制字符。");
        if (byUuid) id = id.strip();

        URI source = URI.create(config.p0Endpoint);
        URI origin = "p0-function.inaiai.com".equalsIgnoreCase(source.getHost()) ? P0_PUBLIC_ORIGIN : source.resolve("/");
        // The P0 source can be changed in Settings. Limit the UUID key to its own origin.
        String key = byUuid && !uuidApiKey.isBlank() && uuidApiOrigin.equals(origin)
                ? uuidApiKey : P0Client.resolveApiKey(config);
        String[] identityFields = byUuid ? new String[]{"uuid"} : new String[]{"task_id", "taskId"};
        JsonNode task = key.isBlank() && !byUuid ? lookupAnonymousTaskId(source, id, deadline)
                : lookupPublicTask(origin, field, id, key, identityFields, deadline);
        String found = text(task, identityFields);
        if (!(byUuid ? id.equalsIgnoreCase(found) : id.equals(found)))
            throw new IOException("P0 返回的任务与查询标识不一致。");
        return Map.of("task", taskView(config, task, secrets(config, key)));
    }

    private JsonNode lookupAnonymousTaskId(URI source, String id, long deadline) throws Exception {
        URI uri = URI.create(source + "?page=1&page_size=1&task_id=" + encode(id));
        HttpResponse<String> response = get(uri, "", deadline, true);
        checkLookupStatus(response.statusCode(), "");
        Page page = decode(readResponse(response), 1);
        if (page.rows().isEmpty() && !Boolean.TRUE.equals(page.hasMore()) && (page.total() == null || page.total() == 0))
            throw new TaskNotFoundException();
        if (page.rows().size() != 1) throw new IOException("P0 精确查询返回的任务数量无效。");
        return page.rows().getFirst();
    }

    private JsonNode lookupPublicTask(URI origin, String field, String id, String key, String[] identityFields,
                                      long deadline) throws Exception {
        String path = "uuid".equals(field) ? "/api/public/task/uuid" : "/api/public/task";
        HttpResponse<String> response = get(origin.resolve(path + "?" + field + "=" + encode(id)), key, deadline, false);
        checkLookupStatus(response.statusCode(), key);
        JsonNode task = readResponse(response);
        if (task != null && task.isObject() && text(task, identityFields).isBlank()) {
            if (task.has("data")) task = task.path("data");
            if (task.isObject() && text(task, identityFields).isBlank() && task.has("task")) task = task.path("task");
        }
        if (task == null || !task.isObject()) throw new IOException("P0 精确查询返回的任务格式无效。");
        return task;
    }

    private static void checkLookupStatus(int status, String key) throws IOException {
        if (status == 404) throw new TaskNotFoundException();
        if (status == 401 || status == 403) {
            String reason = key.isBlank() ? "当前 P0 接口拒绝匿名查询" : "当前 P0 数据源无权查询该任务";
            throw new IOException(reason + "（HTTP " + status + "）。");
        }
        if (status < 200 || status >= 300) throw new IOException("P0 精确查询失败：HTTP " + status + "，请稍后重试。");
    }

    private static ObjectNode taskView(AppConfig config, JsonNode raw, List<String> secrets) {
        ObjectNode row = (ObjectNode) sanitize(raw, secrets);
        String hash = text(row, "hash_key", "hashKey");
        String type = text(row, "task_type", "taskType", "type");
        row.put("channelName", hash.isBlank() ? "未分類" : redact(config.channelNames.getOrDefault(hash, hash), secrets));
        String workflowName = text(row, "workflow_name", "workflowName");
        if (workflowName.isBlank()) workflowName = redact(Objects.toString(config.workflowNames.get(type), ""), secrets);
        row.put("workflowName", workflowName);
        return row;
    }

    public Map<String, Object> statistics(AppConfig config, Map<String, String> params) throws Exception {
        Window window = window(config, params);
        long deadline = rangeDeadline(window);
        String apiKey = P0Client.resolveApiKey(config);
        List<Window> parts = dayWindows(window);
        boolean partitioned = parts.size() > 1;
        Map<Integer, List<Future<Long>>> pending = new LinkedHashMap<>();
        pending.put(null, new ArrayList<>());
        for (int status : STATUSES) pending.put(status, new ArrayList<>());
        try (ExecutorService pool = Executors.newFixedThreadPool(partitioned ? RANGE_PARALLELISM : pending.size(), Thread.ofVirtual().factory())) {
            try {
                boolean official = officialListEndpoint.equals(URI.create(config.p0Endpoint));
                for (var group : pending.entrySet()) {
                    Integer status = group.getKey();
                    for (Window part : queryWindows(window, parts, status, official))
                        group.getValue().add(pool.submit(() -> {
                            if (!partitioned) return count(config, apiKey, part, status, deadline);
                            if (!rangeCountSlots.tryAcquire(remaining(deadline).toNanos(), TimeUnit.NANOSECONDS))
                                throw new IOException("P0 分段统计超时，请重试。");
                            try { return count(config, apiKey, part, status, deadline); }
                            finally { rangeCountSlots.release(); }
                        }));
                }
                Long total = null;
                Map<String, Long> counts = new LinkedHashMap<>();
                Map<String, String> errors = new LinkedHashMap<>();
                long classified = 0;
                for (var entry : pending.entrySet()) {
                    try {
                        long value = 0;
                        for (Future<Long> part : entry.getValue())
                            value = Math.addExact(value, await(part, deadline));
                        if (entry.getKey() == null) total = value;
                        else {
                            counts.put(entry.getKey().toString(), value);
                            classified = Math.addExact(classified, value);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw e;
                    } catch (Exception e) {
                        if (entry.getKey() == null && !partitioned) throw e;
                        errors.put(Objects.toString(entry.getKey(), "all"), "该项统计未完成，请重试。");
                    }
                }
                boolean complete = errors.isEmpty();
                Map<String, Object> response = base(config, window);
                response.put("scope", "interval");
                response.put("total", total);
                response.put("counts", counts);
                response.put("complete", complete);
                response.put("consistent", complete && classified == total);
                // The six queries are not an atomic snapshot. A difference can reflect
                // status transitions while reading; it never denotes an unknown status.
                response.put("snapshotDifference", complete ? total - classified : null);
                response.put("errors", errors);
                return response;
            } finally {
                pending.values().forEach(group -> group.forEach(f -> f.cancel(true)));
            }
        }
    }

    static List<Window> queryWindows(Window window, List<Window> days, Integer status, boolean official) {
        if (days.size() == 1 || !official || status == null || status == -1) return days;
        // These three states are sparse on P0. Looking them up once avoids
        // repeating the same search on each day that has no matching records.
        if (status != 2) return List.of(window);
        // A busy day of successful tasks can exceed the upstream gateway timeout.
        List<Window> parts = new ArrayList<>();
        for (Window day : days) {
            ZonedDateTime start = day.start();
            if (start.getOffset().equals(day.end().getOffset())) {
                ZonedDateTime next = start.withMinute(0).withSecond(0).withNano(0).plusHours(3);
                while (!next.isAfter(day.end())) {
                    parts.add(new Window(start, next.minusNanos(1_000), window.filters()));
                    start = next;
                    next = next.plusHours(3);
                }
            }
            parts.add(new Window(start, day.end(), window.filters()));
        }
        return parts;
    }

    /** Full failure snapshot for the monitor. A partial read is unsuitable for a scheduled report. */
    List<JsonNode> failedTasks(AppConfig config, ZonedDateTime startInclusive, ZonedDateTime endExclusive) throws Exception {
        if (!endExclusive.isAfter(startInclusive)) throw new IllegalArgumentException("错误统计的结束时间必须晚于开始时间。");
        ZoneId zone = ZoneId.of(config.timezone);
        Window window = new Window(startInclusive.withZoneSameInstant(zone),
                endExclusive.withZoneSameInstant(zone).minusNanos(1), Map.of());
        String apiKey = P0Client.resolveApiKey(config);
        DiagnosticSample result = new DiagnosticSample();
        sampleStatus(config, apiKey, window, -1, rangeDeadline(window), result, Integer.MAX_VALUE, 1000);
        if (!result.complete) throw new IOException("P0 失败任务未完整读取。");
        for (JsonNode row : result.rows) {
            if (createdTime(row).isBlank()) throw new IOException("P0 失败任务缺少创建时间，无法校验小时窗口。");
            String status = text(row, "status", "task_status", "taskStatus");
            if (!status.isBlank() && !"-1".equals(status)) throw new IOException("P0 返回了非失败状态的任务。");
        }
        return result.rows();
    }

    /** Counts currently pending tasks created today in Beijing, through the snapshot time. */
    Map<String, Long> pendingTaskTypes(AppConfig config, Instant asOf) throws Exception {
        ZoneId sourceZone = ZoneId.of(config.timezone);
        ZoneId beijing = HourlyErrorReport.SHANGHAI;
        ZonedDateTime start = asOf.atZone(beijing).toLocalDate().atStartOfDay(beijing);
        ChronoUnit precision = switch (config.p0TimeFormat) {
            case "unix_seconds" -> ChronoUnit.SECONDS;
            case "unix_millis" -> ChronoUnit.MILLIS;
            default -> ChronoUnit.MICROS;
        };
        Window window = new Window(start.withZoneSameInstant(sourceZone), asOf.truncatedTo(precision).atZone(sourceZone), Map.of());
        String key = P0Client.resolveApiKey(config);
        List<String> secretValues = secrets(config, key);
        DiagnosticSample result = new DiagnosticSample();
        sampleStatus(config, key, window, 0, rangeDeadline(window), result, Integer.MAX_VALUE, 1000);
        if (!result.complete || (result.rows.isEmpty() && !result.hasPaginationMetadata))
            throw new IOException("P0 Pending 分页未能确认已完整读取。");
        Map<String, Long> counts = new HashMap<>();
        for (JsonNode row : result.rows) {
            if (createdTime(row).isBlank()) throw new IOException("P0 Pending 任务缺少创建时间，无法校验统计范围。");
            if (text(row, "status", "task_status", "taskStatus").isEmpty())
                throw new IOException("P0 Pending 返回的任务缺少状态，无法核实统计范围。");
            for (String name : List.of("status", "task_status", "taskStatus")) {
                if (row.hasNonNull(name) && !"0".equals(row.path(name).asText()))
                    throw new IOException("P0 Pending 返回的任务状态与筛选条件不一致。");
            }
            counts.merge(redact(P0Client.workflow(row).strip(), secretValues), 1L, Long::sum);
        }
        return Map.copyOf(counts);
    }

    /** Bounded drill-down of non-success tasks; source rows are never returned by this endpoint. */
    public Map<String,Object> diagnostics(AppConfig config, Map<String,String> params) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        long deadline = System.nanoTime() + budget.toNanos();
        Window window = window(config, params);
        String apiKey = P0Client.resolveApiKey(config);
        boolean failuresOnly = "-1".equals(params.get("status"));
        List<Integer> requestedStatuses = failuresOnly ? List.of(-1) : DIAGNOSTIC_STATUSES;
        int maxRecordsPerStatus = failuresOnly ? TaskDiagnostics.MAX_RECORDS : DIAGNOSTIC_RECORDS_PER_STATUS;
        int requestedPageSize = failuresOnly ? 1000 : 200;
        Map<Integer,DiagnosticSample> samples = new LinkedHashMap<>();
        Map<Integer,Future<?>> pending = new LinkedHashMap<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int status : requestedStatuses) {
                    DiagnosticSample sample = new DiagnosticSample();
                    samples.put(status, sample);
                    pending.put(status, pool.submit(() -> {
                        try { sampleStatus(config, apiKey, window, status, deadline, sample, maxRecordsPerStatus, requestedPageSize); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); sample.failed(); }
                        catch (Exception e) { sample.failed(); }
                    }));
                }
                for (var entry : pending.entrySet()) {
                    try { await(entry.getValue(), deadline); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw e; }
                    catch (Exception e) { samples.get(entry.getKey()).failed(); }
                }
            } finally {
                pending.values().forEach(future -> future.cancel(true));
            }
        }
        List<JsonNode> rows = new ArrayList<>();
        Map<String,Object> perStatus = new LinkedHashMap<>();
        boolean complete = true, truncated = false, totalKnown = true;
        long expectedCount = 0;
        List<String> secrets = secrets(config, apiKey);
        for (var entry : samples.entrySet()) {
            DiagnosticSample sample = entry.getValue();
            for (JsonNode row : sample.rows()) rows.add(sanitize(row, secrets));
            Map<String,Object> details = sample.coverage();
            perStatus.put(entry.getKey().toString(), details);
            complete &= Boolean.TRUE.equals(details.get("complete"));
            truncated |= Boolean.TRUE.equals(details.get("truncated"));
            if (details.get("expectedCount") instanceof Number count) expectedCount = Math.addExact(expectedCount, count.longValue());
            else totalKnown = false;
        }
        Map<String,Object> coverage = new LinkedHashMap<>();
        coverage.put("complete", complete); coverage.put("truncated", truncated);
        coverage.put("fetchedCount", rows.size()); coverage.put("expectedCount", totalKnown ? expectedCount : null);
        coverage.put("maxRecords", maxRecordsPerStatus * requestedStatuses.size());
        coverage.put("failuresOnly", failuresOnly);
        coverage.put("perStatus", perStatus);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        Instant queriedAt = Instant.now();
        Map<String,Object> response = base(config, window);
        response.put("queriedAt", queriedAt.toString());
        response.put("diagnostics", TaskDiagnostics.summarize(config, rows, queriedAt, coverage));
        return response;
    }

    private void sampleStatus(AppConfig config, String apiKey, Window window, int status, long deadline,
                              DiagnosticSample sample, int maxRecords, int pageSize) throws Exception {
        Set<String> signatures = new HashSet<>(), recordIds = new HashSet<>();
        for (int page = 1; page <= MAX_QUERY_PAGES; page++) {
            Page result = request(config, apiKey, window, status, page, pageSize, deadline);
            if (page == 1) pageSize = result.pageSize();
            if (result.pageSize() != pageSize || result.rows().size() > pageSize)
                throw new IOException("P0 返回的分页大小不一致。");
            synchronized (sample) {
                if (sample.error != null) return; // A deadline decision cannot be reversed by a late page.
                if (result.total() != null || result.hasMore() != null) sample.hasPaginationMetadata = true;
                if (result.total() != null) {
                    if (sample.expectedCount != null && !sample.expectedCount.equals(result.total()))
                        throw new IOException("诊断分页总数发生变化。");
                    sample.expectedCount = result.total();
                }
                List<String> signature = result.rows().stream().map(JsonNode::toString).sorted().toList();
                if (!result.rows().isEmpty() && !signatures.add(signature.toString()))
                    throw new IOException("诊断分页重复。");
                for (JsonNode row : result.rows()) {
                    String id = text(row, "uuid", "id");
                    if (!id.isBlank() && !recordIds.add(id)) throw new IOException("诊断记录重复。");
                    if (sample.rows.size() == maxRecords) {
                        sample.truncated = true;
                        return;
                    }
                    sample.rows.add(row);
                }
                if (sample.expectedCount != null && sample.rows.size() > sample.expectedCount)
                    throw new IOException("诊断记录数量超过总数。");
                boolean reachedTotal = sample.expectedCount != null && sample.rows.size() == sample.expectedCount;
                if (reachedTotal) {
                    if (Boolean.TRUE.equals(result.hasMore())) throw new IOException("诊断分页元数据冲突。");
                    sample.complete = true;
                    return;
                }
                if (result.rows().isEmpty() || Boolean.FALSE.equals(result.hasMore())) {
                    if (sample.expectedCount != null && sample.rows.size() != sample.expectedCount)
                        throw new IOException("诊断分页提前结束。");
                    sample.expectedCount = (long) sample.rows.size();
                    sample.complete = true;
                    return;
                }
                if (sample.rows.size() == maxRecords) {
                    sample.truncated = true;
                    return;
                }
            }
        }
        throw new IOException("诊断分页超过安全上限。");
    }

    private long count(AppConfig config, String key, Window window, Integer status, long deadline) throws Exception {
        Page first = request(config, key, window, status, 1, 1, deadline);
        if (first.total() != null) return first.total();
        if (first.rows().isEmpty() || Boolean.FALSE.equals(first.hasMore())) return first.rows().size();
        // A page length is never presented as the interval total. Without total metadata,
        // make a bounded, complete traversal and reject repeated pages or unknown completion.
        long count = 0;
        Set<String> signatures = new HashSet<>();
        Set<String> recordIds = new HashSet<>();
        for (int page = 1; page <= MAX_QUERY_PAGES; page++) {
            Page result = request(config, key, window, status, page, 1000, deadline);
            List<String> signature = result.rows().stream().map(JsonNode::toString).sorted().toList();
            if (!result.rows().isEmpty() && !signatures.add(signature.toString()))
                throw new IOException("p0 返回重复任务页，无法准确统计。");
            for (JsonNode row : result.rows()) {
                String id = text(row, "uuid", "id");
                if (!id.isBlank() && !recordIds.add(id)) throw new IOException("p0 分页返回重复任务记录，无法准确统计。");
            }
            count += result.rows().size();
            if (result.total() != null) {
                if (count > result.total()) throw new IOException("p0 分页记录数超过总数，无法准确统计。");
                return result.total();
            }
            if (Boolean.FALSE.equals(result.hasMore()) || result.rows().isEmpty()) {
                if (Boolean.TRUE.equals(result.hasMore())) throw new IOException("p0 分页为空但仍声明有后续记录。");
                return count;
            }
        }
        throw new IOException("p0 未提供总数且完整统计超过安全上限，请缩短查询时间段。");
    }

    private Page request(AppConfig config, String key, Window window, Integer status, int page, int size, long deadline) throws Exception {
        String query = "start_time=" + encode(P0Client.format(window.start(), config.p0TimeFormat))
                + "&end_time=" + encode(P0Client.format(window.end(), config.p0TimeFormat))
                + "&page=" + page + "&page_size=" + size + (status == null ? "" : "&status=" + status);
        for (var filter : window.filters().entrySet()) query += "&" + filter.getKey() + "=" + encode(filter.getValue());
        URI uri = URI.create(config.p0Endpoint + "?" + query);
        HttpResponse<String> response = get(uri, key, deadline, true);
        int code = response.statusCode();
        if (code < 200 || code >= 300) throw new IOException("P0 查询失败：HTTP " + code + "，请检查数据源配置或稍后重试。");
        JsonNode root = readResponse(response);
        Page decoded = decode(root, size);
        JsonNode data = root.hasNonNull("data") ? root.path("data") : root;
        if (page == 1 && !data.hasNonNull("page_size") && !root.hasNonNull("page_size")
                && !decoded.rows().isEmpty() && decoded.rows().size() < size
                && decoded.total() != null && decoded.total() > decoded.rows().size()) {
            // Some compatible APIs cap page_size without echoing the effective limit.
            // Use the observed size for both offsets and navigation.
            decoded = new Page(decoded.rows(), decoded.total(), decoded.hasMore(), decoded.rows().size());
        }
        if (page == 1 && decoded.total() != null && decoded.total() > 0 && decoded.rows().isEmpty())
            throw new IOException("p0 首页面为空但总数非零，无法核实统计范围。");
        for (JsonNode row : decoded.rows()) {
            if (status != null && row.hasNonNull("status") && !status.toString().equals(row.path("status").asText()))
                throw new IOException("p0 返回任务的状态与筛选条件不一致，已停止查询。");
            for (var filter : window.filters().entrySet())
                if (row.hasNonNull(filter.getKey()) && !filter.getValue().equals(row.path(filter.getKey()).asText()))
                    throw new IOException("p0 返回任务与筛选条件不一致，已停止查询。");
            String created = createdTime(row);
            if (!created.isBlank()) {
                Instant time = P0Client.parseTime(created, window.start().getZone());
                if (time.isBefore(window.start().toInstant()) || time.isAfter(window.end().toInstant()))
                    throw new IOException("p0 返回任务超出查询时间范围，请检查数据源时间格式。");
            }
        }
        return decoded;
    }

    private static String createdTime(JsonNode row) {
        return text(row, "created_at", "create_time", "created_time", "createdAt", "createTime", "createdTime", "created_on", "createdOn");
    }

    private HttpResponse<String> get(URI uri, String key, long deadline, boolean taskList) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            Duration timeout = remaining(deadline);
            if (attempt == 0 && timeout.toNanos() > 1) timeout = timeout.dividedBy(2);
            if (timeout.compareTo(Duration.ofSeconds(45)) > 0) timeout = Duration.ofSeconds(45);
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri).GET().timeout(timeout).header("Accept", "application/json");
            if (taskList) builder.header("canary", "true");
            if (!key.isBlank()) builder.header("apikey", key);
            CompletableFuture<HttpResponse<String>> future = http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            HttpResponse<String> response;
            try { response = future.get(timeout.toNanos(), TimeUnit.NANOSECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw e; }
            catch (TimeoutException | ExecutionException e) {
                if (attempt == 0) continue;
                throw new IOException(transportFailure(e) + "，请稍后重试。");
            } finally { if (!future.isDone()) future.cancel(true); }
            int code = response.statusCode();
            if (attempt != 0 || (code != 408 && code != 429 && code < 500)) return response;
            long delay = P0Client.retryDelayMillis(0, response.headers().firstValue("Retry-After").orElse(null), Instant.now());
            if (delay >= remaining(deadline).toMillis()) throw new IOException("P0 请求限流或暂时不可用，请稍后重试。");
            Thread.sleep(delay);
        }
        throw new IOException("P0 查询失败，请稍后重试。");
    }

    static String transportFailure(Throwable failure) {
        boolean timedOut = false, failedToConnect = false;
        // HttpClient can wrap an unresolved address in a generic ConnectException.
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            if (failure instanceof UnknownHostException || failure instanceof UnresolvedAddressException)
                return "P0 主机名解析失败";
            if (failure instanceof HttpConnectTimeoutException) return "P0 建立连接超时";
            if (failure instanceof SSLHandshakeException) return "P0 TLS 握手失败";
            if (failure instanceof SSLException) return "P0 TLS 连接异常";
            if (failure instanceof NoRouteToHostException) return "P0 到上游的网络路由不可达";
            if (failure instanceof TimeoutException || failure instanceof HttpTimeoutException || failure instanceof SocketTimeoutException)
                timedOut = true;
            if (failure instanceof ConnectException) failedToConnect = true;
        }
        if (timedOut) return "P0 等待 HTTP 请求完成超时";
        return failedToConnect ? "P0 无法建立连接" : "P0 查询遇到网络异常";
    }

    private static JsonNode readResponse(HttpResponse<String> response) throws IOException {
        try { return Json.MAPPER.readTree(response.body()); }
        catch (com.fasterxml.jackson.core.JacksonException e) { throw new IOException("p0 返回无效 JSON。"); }
    }

    static Page decode(JsonNode root, int requestedSize) throws IOException {
        if (root == null || root.isNull()) throw new IOException("p0 响应为空。");
        if (root.isObject()) {
            if (root.hasNonNull("code") && !Set.of("0", "200", "OK", "ok", "success").contains(root.path("code").asText())
                    || root.has("success") && !root.path("success").asBoolean()
                    || root.hasNonNull("detail")) throw new IOException("p0 返回业务错误。");
            if (root.has("status") && (root.path("status").isBoolean() && !root.path("status").asBoolean()
                    || Set.of("error", "fail", "failed", "false").contains(root.path("status").asText().toLowerCase(Locale.ROOT))))
                throw new IOException("p0 返回失败状态。");
            if (root.hasNonNull("error") && (root.path("error").isContainerNode()
                    || !Set.of("", "false", "0").contains(root.path("error").asText()))) throw new IOException("p0 返回错误。");
        }
        JsonNode data = root.hasNonNull("data") ? root.path("data") : root;
        JsonNode array = data.isArray() ? data : null;
        if (array == null) for (String name : List.of("list", "tasks", "items", "records", "rows"))
            if (data.path(name).isArray()) { array = data.path(name); break; }
        if (array == null) throw new IOException("p0 响应中找不到任务数组。");
        List<JsonNode> rows = new ArrayList<>();
        for (JsonNode row : array) {
            if (!row.isObject()) throw new IOException("p0 任务记录应为对象。");
            rows.add(row);
        }
        Long total = P0Client.longMeta(data, root, "total", "total_count", "totalCount");
        Boolean more = P0Client.boolMeta(data, root, "has_more", "hasMore");
        if (total != null && total < rows.size()) throw new IOException("p0 分页数量大于总数。");
        if (Boolean.TRUE.equals(more) && rows.isEmpty()) throw new IOException("p0 分页为空但声明有后续记录。");
        int size = requestedSize;
        for (JsonNode node : List.of(data, root)) if (node.hasNonNull("page_size")) {
            try { size = Integer.parseInt(node.path("page_size").asText()); }
            catch (NumberFormatException e) { throw new IOException("p0 返回无效每页条数。"); }
            if (size < 1 || size > 1000) throw new IOException("p0 返回无效每页条数。");
        }
        return new Page(rows, total, more, size);
    }

    static Window window(AppConfig config, Map<String, String> params) {
        ZoneId zone = ZoneId.of(config.timezone);
        try {
            LocalDateTime start = LocalDateTime.parse(Objects.toString(params.get("start_time"), ""));
            LocalDateTime end = LocalDateTime.parse(Objects.toString(params.get("end_time"), ""));
            if (start.getNano() % 1000 != 0 || end.getNano() % 1000 != 0) throw new IllegalArgumentException("查询时间最多支持 6 位小数秒。");
            ZonedDateTime from = strictTime(start, zone), to = strictTime(end, zone);
            if (to.isBefore(from)) throw new IllegalArgumentException("结束时间不能早于开始时间。");
            if (Duration.between(from, to).compareTo(Duration.ofDays(31)) > 0) throw new IllegalArgumentException("单次查询时间段最多 31 天。");
            Map<String, String> filters = new LinkedHashMap<>();
            for (String name : List.of("task_type", "hash_key", "task_id")) {
                String value = Objects.toString(params.get(name), "").trim();
                if (value.length() > 256 || value.matches("(?s).*[\\p{Cc}].*")) throw new IllegalArgumentException("任务筛选条件最多 256 字符且不能含控制字符。");
                if (!value.isBlank()) filters.put(name, value);
            }
            return new Window(from, to, filters);
        } catch (DateTimeException e) { throw new IllegalArgumentException("请提供有效的起止时间，格式为 yyyy-MM-ddTHH:mm:ss。"); }
    }

    private static ZonedDateTime strictTime(LocalDateTime local, ZoneId zone) {
        var offsets = zone.getRules().getValidOffsets(local);
        if (offsets.size() != 1) throw new IllegalArgumentException("该时区的查询时间存在夏令时歧义，请选择其他时间。");
        return ZonedDateTime.ofStrict(local, offsets.get(0), zone);
    }
    private static Integer status(String value) {
        if (value == null || value.isBlank()) return null;
        int status = integer(value, 0, -1, 3, "任务状态");
        if (!STATUSES.contains(status)) throw new IllegalArgumentException("任务状态应为 -1、0、1、2 或 3。");
        return status;
    }
    private static int integer(String value, int fallback, int min, int max, String label) {
        if (value == null || value.isBlank()) return fallback;
        try { int number = Integer.parseInt(value); if (number < min || number > max) throw new NumberFormatException(); return number; }
        catch (NumberFormatException e) { throw new IllegalArgumentException(label + "范围应为 " + min + "–" + max + "。"); }
    }
    private static Map<String, Object> base(AppConfig config, Window window) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("timezone", config.timezone);
        data.put("startTime", P0Client.format(window.start(), "datetime"));
        data.put("endTime", P0Client.format(window.end(), "datetime"));
        data.put("queriedAt", Instant.now().toString());
        data.put("filters", Map.of("taskType", window.filters().getOrDefault("task_type", ""),
                "hashKey", window.filters().getOrDefault("hash_key", ""), "taskId", window.filters().getOrDefault("task_id", "")));
        return data;
    }
    private static Duration remaining(long deadline) throws IOException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new IOException("P0 查询超过总时限，请缩短时间段后重试。");
        return Duration.ofNanos(nanos);
    }
    private static <T> T await(Future<T> future, long deadline) throws Exception {
        try {
            // Completed status counts remain usable even when another status used up
            // the shared deadline. Never convert an unfinished count to zero.
            return future.isDone() ? future.get() : future.get(remaining(deadline).toNanos(), TimeUnit.NANOSECONDS);
        }
        catch (TimeoutException e) { throw new IOException("P0 统计超过总时限，请缩短时间段后重试。"); }
        catch (ExecutionException e) { if (e.getCause() instanceof Exception cause) throw cause; throw new IOException("P0 统计失败。"); }
    }
    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private static String text(JsonNode row, String... names) {
        for (String name : names) if (row.hasNonNull(name) && row.path(name).isValueNode() && !row.path(name).asText().isBlank()) return row.path(name).asText();
        return "";
    }
    private static List<String> secrets(AppConfig config, String apiKey) {
        List<String> values = new ArrayList<>(List.of(apiKey, config.p0ApiKey, config.telegramBotToken, config.llmApiKey));
        config.telegramBots.forEach(bot -> values.add(bot.token));
        return values.stream().filter(s -> s != null && !s.isBlank()).toList();
    }
    private static JsonNode sanitize(JsonNode node, List<String> secrets) {
        if (node.isObject()) {
            ObjectNode result = Json.MAPPER.createObjectNode();
            node.fields().forEachRemaining(field -> result.set(redact(field.getKey(), secrets),
                    SENSITIVE_FIELD.matcher(field.getKey()).matches() ? TextNode.valueOf("[已隐藏]") : sanitize(field.getValue(), secrets)));
            return result;
        }
        if (node.isArray()) { ArrayNode array = Json.MAPPER.createArrayNode(); node.forEach(value -> array.add(sanitize(value, secrets))); return array; }
        return node.isTextual() ? TextNode.valueOf(redact(node.asText(), secrets)) : node.deepCopy();
    }
    private static String redact(String text, List<String> secrets) {
        for (String secret : secrets) text = text.replace(secret, "[已隐藏]");
        return text.replaceAll("(?i)((?:apikey|api_key|token|password|secret|authorization)[\\s\"']*[:=][\\s\"']*)[^\\s,;&\"']+", "$1[已隐藏]");
    }
}
