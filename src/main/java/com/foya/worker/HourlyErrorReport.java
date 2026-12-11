package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class HourlyErrorReport {
    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter WINDOW_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withZone(SHANGHAI);
    private static final int MAX_SAMPLES = 5;
    private static final int MAX_SAMPLE_ERROR_LENGTH = 220;
    private static final int MAX_AI_GROUPS = 20;
    private static final String MISSING_UUID = "未提供 UUID";
    private static final String MISSING_TASK_TYPE = "未提供类型";
    private static final String MISSING_WORKFLOW_NAME = "未提供名称";
    private static final Signature NO_SIGNATURE = new Signature("", "");
    private static final Pattern UUID = Pattern.compile("(?i)\\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\b");
    private static final Pattern MEMORY_ADDRESS = Pattern.compile("\\b0x[0-9a-f]{6,}\\b");
    private static final Pattern RECORD_ID = Pattern.compile("[A-Za-z0-9._-]{1,256}");
    private static final Pattern TASK_TYPE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,119}");
    private static final Pattern WORKFLOW_NAME = Pattern.compile("[\\p{L}\\p{M}\\p{N} ._·()（）【】-]{1,100}");
    private static final Pattern COMPACT_UUID = Pattern.compile("(?i)(?<![0-9a-f])[0-9a-f]{32}(?![0-9a-f])");
    private static final Pattern LINK = Pattern.compile("(?i)\\b(?:[a-z][a-z0-9+.-]*://|data:[a-z]+/[^;,\\s]+[;,])\\S+");
    private static final Pattern CREDENTIAL = Pattern.compile("(?i)(\\b(?:api[-_ ]?key|[a-z]+[-_ ]?token|token|password|secret|"
            + "authorization|credential)[\"']?\\s*[:=]\\s*)(?:(?:bearer|basic)\\s+)?(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;&\"'}]+)");
    private static final Pattern AUTH_TOKEN = Pattern.compile("(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9+/_.~=-]+");
    private static final Pattern COOKIE = Pattern.compile("(?i)\\b(?:set-cookie|cookie)[\"']?\\s*[:=].*$");
    private static final Pattern PAYLOAD = Pattern.compile("(?i)\\b(?:payload|prompt|request[-_ ]body|response[-_ ]body)[\"']?\\s*[:=].*$");
    private static final Pattern STACK_FRAME = Pattern.compile("(?i)^(?:traceback \\(most recent call last\\)|stack trace:|at\\s+\\S+\\(|"
            + "file\\s+[\"'].*\\bline\\s+\\d+|\\.\\.\\.\\s+\\d+\\s+more)");
    private static final Pattern WHITESPACE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Z}]+");
    private static final String[] MESSAGE_FIELDS = {"error_message", "errorMessage", "error_msg", "errorMsg", "error_detail", "errorDetail", "failure_reason", "failureReason"};
    private static final Set<String> EMPTY_ERRORS = Set.of("", "0", "none", "null", "false");
    private static final Comparator<Map.Entry<String, Long>> GROUP_ORDER = Map.Entry.<String, Long>comparingByValue()
            .reversed().thenComparing(Map.Entry.comparingByKey());

    private enum ErrorType {
        DNS("DNS 解析失败", "temporary failure in name resolution|name or service not known|getaddrinfo failed|could not resolve (?:host|hostname)|"
                + "unknownhostexception|nameresolutionerror|eai_again|eai_noname|enotfound|dns[_ -]*(?:(?:resolution|lookup)[_ -]*)?(?:error|failed|failure|timeout)|(?:dns|域名)解析失败",
                "在任务运行环境检查 DNS 配置、目标域名和解析结果。"),
        TLS("TLS 握手或证书失败", "sslerror|sslhandshakeexception|sslcertverificationerror|(?:ssl|tls)[_ -]*handshake|"
                + "certificat(?:e[_ -]*(?:verify[_ -]*failed|validation|expired|error)|everifyfailed)|证书(?:验证失败|过期)|tls 握手失败",
                "检查证书有效期、证书链、域名和运行环境时钟。"),
        REFUSED("HTTP 连接被拒绝", "connection[_ -]*refused|econnrefused|连接(?:被)?拒绝",
                "核对目标地址和端口，确认上游服务正在监听。"),
        UNREACHABLE("网络或主机不可达", "no route to host|(?:network|host)(?: is)?[_ -]*unreachable|ehostunreach|enetunreach|(?:网络|主机)不可达|无可用路由",
                "从任务运行环境检查路由、出站网络策略和目标网络的可达性。"),
        RESET("HTTP 连接重置或断开", "connection[_ -]*(?:reset|aborted)|econnreset|broken pipe|remote(?: end)?[_ -]*disconnected|"
                + "server disconnected|socket hang up|连接(?:被)?重置|连接(?:意外)?断开",
                "对照上游和代理日志检查连接关闭、服务重启及连接保持设置。"),
        READ_TIMEOUT("HTTP 响应读取超时", "read[_ -]*(?:time|timed)[_ -]*out|response[_ -]*(?:time|timed)[_ -]*out|(?:读取|响应)超时",
                "对照上游处理耗时、连接池等待和客户端读取超时。"),
        CONNECT_TIMEOUT("HTTP 连接超时", "connect(?:ion)?[_ -]*(?:time|timed)[_ -]*out|\\bconnect\\s+etimedout|连接超时",
                "检查目标的 TCP 连通性，核对同一时段的丢包和连接耗时。"),
        UNSPECIFIED_TIMEOUT("网络请求超时（阶段未明确）", "https?connectionpool.{0,200}timed out|(?:https?|network)[_ -]*(?:request[_ -]*)?timeout|etimedout|(?:网络|请求)超时",
                "核对客户端分阶段耗时和上游响应日志，确认超时发生的环节。"),
        THROTTLED("HTTP 429 限流", "(?:http(?:/\\d(?:\\.\\d)?)?(?:[_ -]*status)?|status[_ -]*code)[\\s:=()_-]+429\\b|\\b429\\s+(?:client error|too many requests)",
                "检查上游限额、任务并发、退避设置和 Retry-After。"),
        UPSTREAM("HTTP 5xx 上游或网关错误", "(?:http(?:/\\d(?:\\.\\d)?)?(?:[_ -]*status)?|status[_ -]*code)[\\s:=()_-]+5\\d{2}\\b|"
                + "\\b5\\d{2}\\s+(?:server error|bad gateway|service unavailable|gateway timeout|internal server error)",
                "按响应状态码对照同一时段的网关和上游服务日志。"),
        PROXY("代理连接失败", "proxy[_ -]*(?:error|connection[_ -]*(?:failed|error)|tunnel[_ -]*failed)|tunnel connection failed|cannot connect to proxy|代理(?:连接)?失败",
                "检查代理地址、认证配置和绕过代理的规则。"),
        FFPROBE("ffprobe 处理音频/视频失败", "ffprobe", ""),
        RETRIES("重试次数达上限", "max(?:imum)?(?: number of)?[_ -]*retr(?:y|ies)|retr(?:y|ies)[_ -]*(?:limit|exhausted|exceeded)|"
                + "retr(?:y|ies) exceeded|重试.{0,16}(?:上限|耗尽|用尽)|超过.{0,8}重试次数", ""),
        OTHER("其他错误", "", ""),
        NO_DETAIL("未提供错误详情", "", "");

        final String label;
        final Pattern pattern;
        final String troubleshooting;

        ErrorType(String label, String pattern, String troubleshooting) {
            this.label = label;
            this.pattern = pattern.isBlank() ? null : Pattern.compile(pattern);
            this.troubleshooting = troubleshooting;
        }
    }

    record Report(String text, long failureCount, Map<String, Object> metrics) {}
    private record Signature(String code, String message) {}
    private record Sample(String uuid, String taskType, String workflowName, String errorType, String error) {}
    private record SampleGroup(Sample sample, long count) {
        SampleGroup merge(SampleGroup next) {
            Sample representative = MISSING_UUID.equals(sample.uuid()) ? next.sample() : sample;
            return new SampleGroup(representative, count + next.count());
        }
    }
    private record ErrorAndTaskType(String name, String taskType) {}

    private HourlyErrorReport() {}

    static Report build(AppConfig config, ZonedDateTime windowStart, ZonedDateTime windowEnd, List<JsonNode> failures) {
        List<String> secrets = TaskDiagnostics.secrets(config);
        Map<String, Long> byErrorType = new HashMap<>();
        Map<String, Long> byTaskType = new HashMap<>();
        Map<String, Long> byWorkflowName = new HashMap<>();
        Map<String, Long> aiTaskTypes = new HashMap<>();
        Map<String, Long> aiWorkflowNames = new HashMap<>();
        Map<ErrorAndTaskType, Long> aiPairs = new HashMap<>();
        Map<Signature, SampleGroup> representatives = new LinkedHashMap<>();
        for (JsonNode row : failures) {
            String uuid = text(row, "uuid");
            if (!RECORD_ID.matcher(uuid).matches() || secrets.contains(uuid)) uuid = MISSING_UUID;
            String rawTaskType = text(row, "task_type", "taskType", "type");
            String taskType = cleanLine(rawTaskType, secrets);
            if (taskType.isBlank()) taskType = MISSING_TASK_TYPE;
            String workflowName = cleanLine(TaskDiagnostics.workflowName(config, row, rawTaskType), secrets);
            if (workflowName.isBlank()) workflowName = MISSING_WORKFLOW_NAME;
            String error = cleanError(errorMessage(row), secrets);
            String code = TaskDiagnostics.errorCode(row, secrets);
            ErrorType errorType = classify(code, error);
            String normalized = MEMORY_ADDRESS.matcher(UUID.matcher(error.toLowerCase(Locale.ROOT)).replaceAll("[uuid]")).replaceAll("[address]");
            Signature signature = new Signature(code.toLowerCase(Locale.ROOT), normalized);
            byErrorType.merge(errorType.label, 1L, Long::sum);
            byTaskType.merge(taskType, 1L, Long::sum);
            byWorkflowName.merge(workflowName, 1L, Long::sum);
            String aiTaskType = aggregateLabel(taskType, uuid, TASK_TYPE, MISSING_TASK_TYPE, "其他任务类型");
            aiTaskTypes.merge(aiTaskType, 1L, Long::sum);
            String aiWorkflowName = aggregateLabel(workflowName, uuid, WORKFLOW_NAME, MISSING_WORKFLOW_NAME, "其他工作流名称");
            aiWorkflowNames.merge(aiWorkflowName, 1L, Long::sum);
            aiPairs.merge(new ErrorAndTaskType(errorType.label, aiTaskType), 1L, Long::sum);
            String detail = error.isBlank() ? code : error;
            if (detail.isBlank()) detail = ErrorType.NO_DETAIL.label;
            Sample sample = new Sample(uuid, taskType, workflowName, errorType.label, shorten(detail, MAX_SAMPLE_ERROR_LENGTH));
            representatives.merge(signature, new SampleGroup(sample, 1L), SampleGroup::merge);
        }

        int distinctErrors = representatives.size() - (representatives.containsKey(NO_SIGNATURE) ? 1 : 0);
        StringBuilder report = header(windowStart, windowEnd)
                .append("统计口径：窗口内创建且查询时为失败的任务\n\n")
                .append("失败总数: ").append(failures.size()).append(" / 错误签名数: ").append(distinctErrors);
        if (failures.isEmpty()) report.append("\n\n该窗口没有失败任务。");
        else {
            appendGroups(report, "按错误类型", byErrorType);
            appendGroups(report, "按 task_type", byTaskType);
            appendGroups(report, "按 Workflow name", byWorkflowName);
            appendTroubleshooting(report, byErrorType);
            List<Sample> samples = selectSamples(representatives, byErrorType);
            report.append("\n\n【错误样本】");
            if (samples.stream().anyMatch(sample -> !MISSING_UUID.equals(sample.uuid())))
                report.append("\n用完整 UUID 在「单条查询」打开任务详情。");
            report.append("\nUUID / task_type / Workflow name / 错误类型 / 错误详情");
            for (Sample sample : samples) {
                report.append('\n').append(sample.uuid()).append(" / ").append(sample.taskType().replace(" / ", " ／ "))
                        .append(" / ").append(sample.workflowName().replace(" / ", " ／ ")).append(" / ")
                        .append(sample.errorType()).append(" / ").append(sample.error());
            }
        }
        Map<String, Object> metrics = Map.of("windowStart", windowStart.toInstant().toString(), "windowEnd", windowEnd.toInstant().toString(),
                "timezone", SHANGHAI.getId(), "totalFailures", (long) failures.size(), "errorSignatures", distinctErrors,
                "errorTypes", limitedGroups(byErrorType), "taskTypes", limitedGroups(aiTaskTypes),
                "workflowNames", limitedGroups(aiWorkflowNames), "errorTypesByTaskType", limitedPairs(aiPairs));
        return new Report(report.toString(), failures.size(), metrics);
    }

    static String unavailable(ZonedDateTime windowStart, ZonedDateTime windowEnd, String safeReason) {
        StringBuilder report = header(windowStart, windowEnd).append("\n小时统计未完成。P0 读取失败，无法生成该小时的可靠统计。");
        String reason = shorten(cleanLine(safeReason == null ? "" : safeReason, List.of()), MAX_SAMPLE_ERROR_LENGTH);
        if (!reason.isBlank()) report.append("\n读取失败原因: ").append(reason);
        return report.toString();
    }

    private static StringBuilder header(ZonedDateTime windowStart, ZonedDateTime windowEnd) {
        return new StringBuilder("AIAPI 数据异常监控｜最近 1 小时\n\n窗口: ")
                .append(WINDOW_TIME.format(windowStart)).append(" ~ ").append(WINDOW_TIME.format(windowEnd)).append(" (Shanghai)\n");
    }

    private static String errorMessage(JsonNode row) {
        String message = text(row, MESSAGE_FIELDS);
        if (!EMPTY_ERRORS.contains(message.toLowerCase(Locale.ROOT))) return message;
        JsonNode error = row.path("error");
        if (error.isObject()) return text(error, "message", "error_message", "errorMessage", "detail", "description", "reason");
        return error.isTextual() ? error.textValue().strip() : "";
    }

    private static String text(JsonNode row, String... fields) {
        for (String field : fields) {
            String value = row.path(field).textValue();
            if (value != null && !value.isBlank()) return value.strip();
        }
        return "";
    }

    private static String cleanError(String error, List<String> secrets) {
        // Drop structured payloads and stack frames before making a one-line excerpt.
        if (EMPTY_ERRORS.contains(error.toLowerCase(Locale.ROOT)) || isStructuredData(error)) return "";
        return error.lines().map(String::strip).filter(line -> !isStructuredData(line) && !STACK_FRAME.matcher(line).find())
                .map(line -> cleanLine(line, secrets)).filter(line -> !line.isBlank()).collect(Collectors.joining(" "));
    }

    private static boolean isStructuredData(String line) {
        return line.startsWith("{") || line.startsWith("[{") || line.startsWith("[\"");
    }

    private static String cleanLine(String value, List<String> secrets) {
        String clean = value;
        for (String secret : secrets) clean = clean.replace(secret, "[已隐藏]");
        clean = LINK.matcher(clean).replaceAll("[链接已隐藏]");
        clean = CREDENTIAL.matcher(clean).replaceAll("$1[已隐藏]");
        clean = AUTH_TOKEN.matcher(clean).replaceAll("[已隐藏]");
        clean = COOKIE.matcher(clean).replaceAll("Cookie: [已隐藏]");
        clean = PAYLOAD.matcher(clean).replaceAll("[载荷已隐藏]");
        return WHITESPACE.matcher(clean).replaceAll(" ").strip();
    }

    private static ErrorType classify(String code, String error) {
        String cause = (code + " " + error).toLowerCase(Locale.ROOT);
        for (ErrorType type : ErrorType.values()) {
            if (type.pattern != null && type.pattern.matcher(cause).find()) return type;
        }
        return cause.isBlank() ? ErrorType.NO_DETAIL : ErrorType.OTHER;
    }

    private static void appendGroups(StringBuilder report, String title, Map<String, Long> groups) {
        report.append("\n\n【").append(title).append('】');
        groups.entrySet().stream().sorted(GROUP_ORDER).forEach(entry -> report.append('\n').append(entry.getKey())
                .append(": ").append(entry.getValue()));
    }

    private static void appendTroubleshooting(StringBuilder report, Map<String, Long> groups) {
        List<ErrorType> observed = new ArrayList<>();
        for (ErrorType type : ErrorType.values()) {
            if (!type.troubleshooting.isBlank() && groups.containsKey(type.label)) observed.add(type);
        }
        if (observed.isEmpty()) return;
        observed.sort(Comparator.comparingLong((ErrorType type) -> groups.get(type.label)).reversed());
        report.append("\n\n【网络错误排查】");
        for (ErrorType type : observed) report.append('\n').append(type.label).append(" · ").append(type.troubleshooting);
    }

    private static String aggregateLabel(String label, String uuid, Pattern permitted, String missing, String other) {
        if (missing.equals(label)) return label;
        boolean looksLikeIdentifier = label.equalsIgnoreCase(uuid) || UUID.matcher(label).find() || COMPACT_UUID.matcher(label).find();
        return !looksLikeIdentifier && permitted.matcher(label).matches() ? label : other;
    }

    private static List<Map<String, Object>> limitedGroups(Map<String, Long> groups) {
        List<Map.Entry<String, Long>> ordered = groups.entrySet().stream().sorted(GROUP_ORDER).toList();
        if (ordered.size() <= MAX_AI_GROUPS) {
            return ordered.stream().map(entry -> Map.<String, Object>of("name", entry.getKey(), "count", entry.getValue())).toList();
        }
        List<Map<String, Object>> top = new ArrayList<>(MAX_AI_GROUPS);
        for (var entry : ordered.subList(0, MAX_AI_GROUPS - 1)) top.add(Map.of("name", entry.getKey(), "count", entry.getValue()));
        long remaining = ordered.subList(MAX_AI_GROUPS - 1, ordered.size()).stream().mapToLong(Map.Entry::getValue).sum();
        top.add(Map.of("name", "其余类型", "count", remaining));
        return List.copyOf(top);
    }

    private static List<Map<String, Object>> limitedPairs(Map<ErrorAndTaskType, Long> pairs) {
        return pairs.entrySet().stream().sorted(Map.Entry.<ErrorAndTaskType, Long>comparingByValue().reversed()
                        .thenComparing(entry -> entry.getKey().name()).thenComparing(entry -> entry.getKey().taskType()))
                .limit(MAX_AI_GROUPS).map(entry -> Map.<String, Object>of("name", entry.getKey().name(),
                        "taskType", entry.getKey().taskType(), "count", entry.getValue())).toList();
    }

    private static List<Sample> selectSamples(Map<Signature, SampleGroup> representatives, Map<String, Long> typeCounts) {
        List<Map.Entry<Signature, SampleGroup>> ordered = representatives.entrySet().stream()
                .filter(entry -> !NO_SIGNATURE.equals(entry.getKey()))
                .sorted(Comparator.comparingLong((Map.Entry<Signature, SampleGroup> entry) -> entry.getValue().count()).reversed()).toList();
        Map<String, Signature> mostFrequentByType = new HashMap<>();
        for (var entry : ordered) mostFrequentByType.putIfAbsent(entry.getValue().sample().errorType(), entry.getKey());

        Set<Signature> selected = new LinkedHashSet<>();
        typeCounts.entrySet().stream().sorted(GROUP_ORDER).map(entry -> mostFrequentByType.get(entry.getKey()))
                .filter(signature -> signature != null).limit(MAX_SAMPLES).forEach(selected::add);
        for (var entry : ordered) {
            if (selected.size() == MAX_SAMPLES) break;
            selected.add(entry.getKey());
        }
        if (selected.size() < MAX_SAMPLES && representatives.containsKey(NO_SIGNATURE)) selected.add(NO_SIGNATURE);
        return selected.stream().map(signature -> representatives.get(signature).sample()).toList();
    }

    private static String shorten(String text, int maxLength) {
        if (text.length() <= maxLength) return text;
        int headEnd = (maxLength - 1) * 2 / 3;
        int tailStart = text.length() - (maxLength - 1 - headEnd);
        if (Character.isHighSurrogate(text.charAt(headEnd - 1))) headEnd--;
        if (Character.isLowSurrogate(text.charAt(tailStart))) tailStart++;
        return text.substring(0, headEnd).stripTrailing() + "…" + text.substring(tailStart).stripLeading();
    }
}
