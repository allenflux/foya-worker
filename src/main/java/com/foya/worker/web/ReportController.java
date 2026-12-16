package com.foya.worker.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.foya.worker.WorkerService;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public final class ReportController {
    private final WorkerService worker;

    public ReportController(WorkerService worker) {
        this.worker = worker;
    }

    @GetMapping("/status")
    Map<String, Object> status() {
        return worker.status();
    }

    @GetMapping("/report")
    Map<String, Object> report(@RequestParam(name = "endDate", defaultValue = "") String endDate) throws IOException {
        return worker.reportResponse(worker.endDate(endDate));
    }

    @PostMapping("/pull")
    @AdminJson
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> pull(JsonNode input) {
        return worker.pull(worker.endDate(input.path("endDate").asText("")), input.path("force").asBoolean(false));
    }

    @PostMapping("/send")
    @AdminJson
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> send(JsonNode input) throws IOException {
        return worker.send(worker.endDate(input.path("endDate").asText("")), input.path("botId").asText(""));
    }

    @PostMapping("/summary")
    @AdminJson
    Map<String, Object> summary(JsonNode input) throws IOException {
        return worker.summaryResponse(worker.endDate(input.path("endDate").asText("")));
    }

    @PostMapping("/ai/start")
    @AdminJson
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> startAiTask(JsonNode input) {
        return worker.startAiTask(input);
    }

    @GetMapping("/ai/status")
    Map<String, Object> aiTaskStatus(@RequestParam(name = "id", defaultValue = "") String id) {
        return worker.aiTaskStatus(id);
    }

    @PostMapping("/ai/cancel")
    @AdminJson
    Map<String, Object> cancelAiTask(JsonNode input) {
        return worker.cancelAiTask(input);
    }
}
