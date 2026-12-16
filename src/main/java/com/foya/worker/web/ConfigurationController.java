package com.foya.worker.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.foya.worker.WorkerService;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public final class ConfigurationController {
    private final WorkerService worker;

    public ConfigurationController(WorkerService worker) {
        this.worker = worker;
    }

    @GetMapping("/config")
    Map<String, Object> config(jakarta.servlet.http.HttpServletResponse response, java.security.Principal principal) {
        if (principal != null) response.setHeader("X-Foya-Authenticated", "true");
        return worker.configs.publicConfig();
    }

    @PutMapping("/config")
    @AdminJson
    Map<String, Object> updateConfig(JsonNode input) throws IOException {
        if (worker.jobs.isRunning()) throw new IllegalStateException("任务运行期间请等待完成后修改配置。");
        var config = worker.configs.update(input);
        worker.jobs.log("info", "后台配置已保存");
        return config;
    }

    @GetMapping("/mappings")
    Map<String, Object> mappings() {
        return worker.configs.mappings();
    }

    @PutMapping("/mappings")
    @AdminJson
    Map<String, Object> updateMappings(JsonNode input) throws IOException {
        if (worker.jobs.isRunning()) throw new IllegalStateException("任务运行期间请等待完成后修改映射配置。");
        if (!input.isObject()) throw new IllegalArgumentException("映射配置应为 JSON 对象。");
        var updates = JsonNodeFactory.instance.objectNode();
        for (String field : List.of("channelNames", "workflowNames", "taskTypePrices", "amountsEnabled",
                "workflowPriceRules", "workflowPriceDate")) {
            if (!input.has(field)) continue;
            if (!field.equals("amountsEnabled") && !field.equals("workflowPriceDate") && !input.get(field).isObject())
                throw new IllegalArgumentException("名称和价格映射应为 JSON 对象。");
            updates.set(field, input.get(field));
        }
        if (updates.isEmpty()) throw new IllegalArgumentException("请提供名称映射、价格映射或金额统计开关。");
        worker.configs.update(updates);
        worker.jobs.log("info", "名称、单价映射及金额统计配置已更新");
        return worker.configs.mappings();
    }

    @PostMapping("/test/p0")
    @AdminJson
    Map<String, Object> testP0(JsonNode input) throws Exception {
        return worker.testP0(input);
    }

    @PostMapping("/test/telegram")
    @AdminJson
    Map<String, Object> testTelegram(JsonNode input) throws Exception {
        return worker.testTelegram(input);
    }

    @PostMapping("/test/llm")
    @AdminJson
    Map<String, Object> testLlm(JsonNode input) throws Exception {
        return worker.testLlm(input);
    }
}
