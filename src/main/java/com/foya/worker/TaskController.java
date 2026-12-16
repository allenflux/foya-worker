package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.Parameters;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
final class TaskController {
    private final WorkerService worker;
    private final TaskQueryService queries;
    private final BerniniMonitor bernini;

    TaskController(WorkerService worker, TaskQueryService queries, BerniniMonitor bernini) {
        this.worker = worker;
        this.queries = queries;
        this.bernini = bernini;
    }

    @GetMapping("/task-workflows")
    Map<String, String> workflowNames() throws IOException {
        return worker.taskWorkflows().names();
    }

    @GetMapping("/task-workflows/details")
    TaskWorkflows.Snapshot workflowDetails() throws IOException {
        return worker.taskWorkflows();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Parameters({
            @Parameter(name = "start_time", required = true, schema = @Schema(type = "string"), example = "2026-12-01T00:00:00"),
            @Parameter(name = "end_time", required = true, schema = @Schema(type = "string"), example = "2026-12-01T23:59:59.999999"),
            @Parameter(name = "task_type", schema = @Schema(type = "string")),
            @Parameter(name = "hash_key", schema = @Schema(type = "string")),
            @Parameter(name = "task_id", schema = @Schema(type = "string"))
    })
    private @interface TaskFilters {}

    @GetMapping("/tasks")
    @TaskFilters
    @Parameters({
            @Parameter(name = "status", schema = @Schema(type = "integer", minimum = "-1", maximum = "3")),
            @Parameter(name = "page", schema = @Schema(type = "integer", minimum = "1", maximum = "100000", defaultValue = "1")),
            @Parameter(name = "page_size", schema = @Schema(type = "integer", minimum = "1", maximum = "200", defaultValue = "50"))
    })
    Map<String, Object> tasks(@Parameter(hidden = true) @RequestParam Map<String, String> params) throws Exception {
        return queries.list(worker.configs.snapshot(), filters(params));
    }

    @PostMapping("/tasks/lookup")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @Schema(type = "object")))
    Map<String, Object> lookup(JsonNode input) throws Exception {
        return queries.lookup(worker.configs.snapshot(), input);
    }

    @GetMapping("/tasks/statistics")
    @TaskFilters
    Map<String, Object> statistics(@Parameter(hidden = true) @RequestParam Map<String, String> params) throws Exception {
        return queries.statistics(worker.configs.snapshot(), filters(params));
    }

    @GetMapping("/tasks/diagnostics")
    @TaskFilters
    @Parameter(name = "status", schema = @Schema(type = "integer"), description = "传 -1 时仅诊断失败任务。")
    Map<String, Object> diagnostics(@Parameter(hidden = true) @RequestParam Map<String, String> params) throws Exception {
        return queries.diagnostics(worker.configs.snapshot(), filters(params));
    }

    private static Map<String, String> filters(Map<String, String> params) {
        Map<String, String> filters = new LinkedHashMap<>();
        for (String key : List.of("start_time", "end_time", "status", "page", "page_size", "task_type", "hash_key", "task_id"))
            filters.put(key, params.getOrDefault(key, ""));
        return filters;
    }

    @GetMapping("/bernini/hourly")
    ResponseEntity<BerniniMonitor.Response> hourly(@RequestParam(name = "refresh", defaultValue = "") String refresh,
                                                   @RequestParam(name = "poll", defaultValue = "") String poll) throws Exception {
        var result = bernini.get(worker.configs.snapshot(), "1".equals(refresh), "1".equals(poll));
        return ResponseEntity.status(result instanceof BerniniMonitor.Progress ? 202 : 200).body(result);
    }

    @GetMapping("/bernini/execution")
    ResponseEntity<BerniniExecutionSample.Response> execution(
            @RequestParam(name = "endTime", defaultValue = "") String endTime) throws Exception {
        var result = bernini.execution(worker.configs.snapshot(), endTime);
        return ResponseEntity.status(result instanceof BerniniExecutionSample.Progress ? 202 : 200).body(result);
    }
}
