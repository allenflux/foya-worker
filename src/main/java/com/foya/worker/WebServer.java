package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class WebServer implements AutoCloseable {
    private static final int MAX_BODY = 2 * 1024 * 1024;
    private final WorkerService worker;
    private final TaskQueryService taskQueries = new TaskQueryService();
    private final BerniniMonitor bernini = new BerniniMonitor(taskQueries, java.time.Clock.systemUTC());
    private final HttpServer server;
    private final ExecutorService httpThreads = Executors.newVirtualThreadPerTaskExecutor();
    private final boolean loopbackOnly;

    public WebServer(WorkerService worker, String bind, int port) throws IOException {
        this.worker = worker;
        InetSocketAddress address = new InetSocketAddress(bind, port);
        loopbackOnly = address.getAddress() != null && address.getAddress().isLoopbackAddress();
        server = HttpServer.create(address, 64);
        server.setExecutor(httpThreads);
        server.createContext("/", this::handle);
    }
    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }
    private void handle(HttpExchange exchange) throws IOException {
        String requestId = java.util.UUID.randomUUID().toString();
        try {
            var headers = exchange.getResponseHeaders();
            headers.set("X-Request-ID", requestId);
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("Cache-Control", "no-store");
            headers.set("Content-Security-Policy", "default-src 'self'; script-src 'self' https://cdn.jsdelivr.net; style-src 'self' 'unsafe-inline' https://cdn.jsdelivr.net; img-src 'self' data:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'");
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if (loopbackOnly && !localHost(exchange.getRequestHeaders().getFirst("Host"))) { error(exchange, 403, new IllegalArgumentException("无效的后台访问地址。"), requestId); return; }
            if (path.equals("/health") && method.equals("GET")) { json(exchange, 200, Map.of("status", "ok")); return; }
            if (!path.startsWith("/api/")) { staticFile(exchange, path, method); return; }
            if (!method.equals("GET")) {
                if (!"foya-admin".equals(exchange.getRequestHeaders().getFirst("X-Requested-With"))) { error(exchange, 403, new IllegalArgumentException("缺少后台请求标识。"), requestId); return; }
                String origin = exchange.getRequestHeaders().getFirst("Origin");
                String host = exchange.getRequestHeaders().getFirst("Host");
                if (origin != null && !originMatches(origin, host)) { error(exchange, 403, new IllegalArgumentException("不允许跨站修改配置。"), requestId); return; }
            }
            switch (method + " " + path) {
                case "GET /api/config" -> json(exchange, 200, worker.configs.publicConfig());
                case "PUT /api/config" -> {
                    if (worker.jobs.isRunning()) throw new IllegalStateException("任务运行期间请等待完成后修改配置。");
                    var config = worker.configs.update(body(exchange));
                    worker.jobs.log("info", "后台配置已保存"); json(exchange, 200, config);
                }
                case "GET /api/mappings" -> json(exchange, 200, worker.configs.mappings());
                case "GET /api/task-workflows" -> json(exchange, 200, worker.taskWorkflows().names());
                case "GET /api/task-workflows/details" -> json(exchange, 200, worker.taskWorkflows());
                case "PUT /api/mappings" -> {
                    JsonNode input = body(exchange);
                    if (worker.jobs.isRunning()) throw new IllegalStateException("任务运行期间请等待完成后修改映射配置。");
                    if (!input.isObject()) throw new IllegalArgumentException("映射配置应为 JSON 对象。");
                    var updates = Json.MAPPER.createObjectNode();
                    for (String field : java.util.List.of("channelNames", "workflowNames", "taskTypePrices", "amountsEnabled",
                            "workflowPriceRules", "workflowPriceDate")) {
                        if (!input.has(field)) continue;
                        if (!field.equals("amountsEnabled") && !field.equals("workflowPriceDate") && !input.get(field).isObject())
                            throw new IllegalArgumentException("名称和价格映射应为 JSON 对象。");
                        updates.set(field, input.get(field));
                    }
                    if (updates.isEmpty()) throw new IllegalArgumentException("请提供名称映射、价格映射或金额统计开关。");
                    worker.configs.update(updates);
                    worker.jobs.log("info", "名称、单价映射及金额统计配置已更新"); json(exchange, 200, worker.configs.mappings());
                }
                case "GET /api/status" -> json(exchange, 200, worker.status());
                case "GET /api/hourly-errors/targets" -> json(exchange, 200, worker.hourlyErrorTargets());
                case "POST /api/hourly-errors/preview" -> json(exchange, 200, worker.previewHourlyErrors(body(exchange)));
                case "POST /api/hourly-errors/send" -> json(exchange, 200, worker.sendHourlyErrorTest(body(exchange)));
                case "GET /api/hourly-pending/targets" -> json(exchange, 200, worker.hourlyErrorTargets());
                case "POST /api/hourly-pending/preview" -> json(exchange, 200, worker.previewHourlyPending(body(exchange)));
                case "POST /api/hourly-pending/send" -> json(exchange, 200, worker.sendHourlyPendingTest(body(exchange)));
                case "GET /api/bernini/hourly" -> {
                    var result = bernini.get(worker.configs.snapshot(), "1".equals(query(exchange, "refresh")),
                            "1".equals(query(exchange, "poll")));
                    json(exchange, result instanceof BerniniMonitor.Progress ? 202 : 200, result);
                }
                case "GET /api/bernini/execution" -> {
                    var result = bernini.execution(worker.configs.snapshot(), query(exchange, "endTime"));
                    json(exchange, result instanceof BerniniExecutionSample.Progress ? 202 : 200, result);
                }
                case "GET /api/tasks" -> json(exchange, 200, taskQueries.list(worker.configs.snapshot(), taskParams(exchange)));
                case "POST /api/tasks/lookup" -> json(exchange, 200, taskQueries.lookup(worker.configs.snapshot(), body(exchange)));
                case "GET /api/tasks/statistics" -> json(exchange, 200, taskQueries.statistics(worker.configs.snapshot(), taskParams(exchange)));
                case "GET /api/tasks/diagnostics" -> json(exchange, 200, taskQueries.diagnostics(worker.configs.snapshot(), taskParams(exchange)));
                case "POST /api/ai/start" -> json(exchange, 202, worker.startAiTask(body(exchange)));
                case "GET /api/ai/status" -> json(exchange, 200, worker.aiTaskStatus(query(exchange, "id")));
                case "POST /api/ai/cancel" -> json(exchange, 200, worker.cancelAiTask(body(exchange)));
                case "GET /api/report" -> json(exchange, 200, worker.reportResponse(worker.endDate(query(exchange, "endDate"))));
                case "POST /api/pull" -> {
                    JsonNode input = body(exchange);
                    json(exchange, 202, worker.pull(worker.endDate(input.path("endDate").asText("")), input.path("force").asBoolean(false)));
                }
                case "POST /api/send" -> {
                    JsonNode input = body(exchange);
                    json(exchange, 202, worker.send(worker.endDate(input.path("endDate").asText("")), input.path("botId").asText("")));
                }
                case "POST /api/test/p0" -> json(exchange, 200, worker.testP0(body(exchange)));
                case "POST /api/test/telegram" -> json(exchange, 200, worker.testTelegram(body(exchange)));
                case "POST /api/test/llm" -> json(exchange, 200, worker.testLlm(body(exchange)));
                case "POST /api/summary" -> {
                    JsonNode input = body(exchange);
                    json(exchange, 200, worker.summaryResponse(worker.endDate(input.path("endDate").asText(""))));
                }
                default -> error(exchange, 404, new IllegalArgumentException("接口不存在或请求方式不正确。"), requestId);
            }
        } catch (TaskQueryService.TaskNotFoundException e) { error(exchange, 404, e, requestId); }
        catch (WorkerService.MissingCacheException e) { error(exchange, 409, e, requestId); }
        catch (IllegalStateException e) { error(exchange, 409, e, requestId); }
        catch (IllegalArgumentException | com.fasterxml.jackson.core.JacksonException e) { error(exchange, 400, e, requestId); }
        catch (Exception e) { error(exchange, 502, e, requestId); }
        finally { exchange.close(); }
    }
    private void error(HttpExchange exchange, int status, Exception exception, String requestId) throws IOException {
        String message = worker.redactSecrets(JobManager.safeError(exception));
        Map<String,Object> details = Map.of("requestId", requestId, "time", java.time.Instant.now().toString(),
                "method", exchange.getRequestMethod(), "path", exchange.getRequestURI().getPath(),
                "status", status, "message", message);
        json(exchange, status, Map.of("error", message, "errorDetails", details));
    }
    private static boolean localHost(String host) {
        try { return host != null && java.util.Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(URI.create("http://" + host).getHost()); }
        catch (Exception e) { return false; }
    }
    private static boolean originMatches(String origin, String host) {
        try { return host != null && URI.create(origin).getRawAuthority().equalsIgnoreCase(host); }
        catch (Exception e) { return false; }
    }
    private static String query(HttpExchange exchange, String name) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) return "";
        for (String part : raw.split("&")) { String[] pair = part.split("=", 2); if (pair[0].equals(name)) return pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : ""; }
        return "";
    }
    private static Map<String, String> taskParams(HttpExchange exchange) {
        Map<String, String> params = new java.util.LinkedHashMap<>();
        for (String key : java.util.List.of("start_time", "end_time", "status", "page", "page_size", "task_type", "hash_key", "task_id"))
            params.put(key, query(exchange, key));
        return params;
    }
    private static JsonNode body(HttpExchange exchange) throws IOException {
        if (!java.util.Objects.toString(exchange.getRequestHeaders().getFirst("Content-Type"), "").toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) throw new IllegalArgumentException("请求内容应为 JSON。");
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) throw new IllegalArgumentException("配置文件过大，最多 2 MB。");
        return bytes.length == 0 ? Json.MAPPER.createObjectNode() : Json.MAPPER.readTree(bytes);
    }
    private static void json(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] content = Json.MAPPER.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, content.length); exchange.getResponseBody().write(content);
    }
    private static void staticFile(HttpExchange exchange, String path, String method) throws IOException {
        if (!method.equals("GET") && !method.equals("HEAD")) { json(exchange, 405, Map.of("error", "请求方式不允许。")); return; }
        String resource = switch (path) {
            case "/", "/index.html" -> "index.html";
            case "/language.js", "/app.js", "/tasks.js", "/styles.css", "/bernini.js", "/bernini.css" -> path.substring(1);
            default -> null;
        };
        if (resource == null) { json(exchange, 404, Map.of("error", "页面不存在。")); return; }
        try (var input = WebServer.class.getResourceAsStream("/web/" + resource)) {
            if (input == null) { json(exchange, 404, Map.of("error", "页面资源未找到。")); return; }
            byte[] content = input.readAllBytes();
            String contentType = switch (resource.substring(resource.lastIndexOf('.') + 1)) {
                case "js" -> "text/javascript; charset=utf-8";
                case "css" -> "text/css; charset=utf-8";
                default -> "text/html; charset=utf-8";
            };
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, method.equals("HEAD") ? -1 : content.length);
            if (!method.equals("HEAD")) exchange.getResponseBody().write(content);
        }
    }
    @Override public void close() { server.stop(1); bernini.close(); httpThreads.shutdownNow(); }
}
