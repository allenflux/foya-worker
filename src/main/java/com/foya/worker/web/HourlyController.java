package com.foya.worker.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.foya.worker.WorkerService;
import java.io.IOException;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public final class HourlyController {
    private final WorkerService worker;

    public HourlyController(WorkerService worker) {
        this.worker = worker;
    }

    @GetMapping({"/hourly-errors/targets", "/hourly-pending/targets"})
    Map<String, Object> targets() {
        return worker.hourlyErrorTargets();
    }

    @PostMapping("/hourly-errors/preview")
    @AdminJson
    Map<String, Object> previewErrors(JsonNode input) throws Exception {
        return worker.previewHourlyErrors(input);
    }

    @PostMapping("/hourly-errors/send")
    @AdminJson
    Map<String, Object> sendErrors(JsonNode input) throws IOException {
        return worker.sendHourlyErrorTest(input);
    }

    @PostMapping("/hourly-pending/preview")
    @AdminJson
    Map<String, Object> previewPending(JsonNode input) throws Exception {
        return worker.previewHourlyPending(input);
    }

    @PostMapping("/hourly-pending/send")
    @AdminJson
    Map<String, Object> sendPending(JsonNode input) throws IOException {
        return worker.sendHourlyPendingTest(input);
    }
}
