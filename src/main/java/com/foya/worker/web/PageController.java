package com.foya.worker.web;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PageController {
    @GetMapping("/health")
    Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @Hidden
    @GetMapping({"/", "/index.html", "/language.js", "/app.js", "/tasks.js", "/styles.css", "/bernini.js", "/bernini.css"})
    ResponseEntity<?> page(HttpServletRequest request) throws IOException {
        String path = request.getServletPath();
        String filename = path.equals("/") ? "index.html" : path.substring(1);
        var resource = new ClassPathResource("web/" + filename);
        if (!resource.exists()) return missing(Map.of("error", "页面资源未找到。"));
        String subtype = filename.endsWith(".js") ? "javascript" : filename.endsWith(".css") ? "css" : "html";
        return ResponseEntity.ok().contentType(new MediaType("text", subtype, StandardCharsets.UTF_8))
                .body(resource.getContentAsByteArray());
    }

    @Hidden
    @RequestMapping("/**")
    ResponseEntity<?> notFound(HttpServletRequest request) {
        if (request.getServletPath().startsWith("/api/"))
            return missing(RequestPolicy.error(request, 404, RequestPolicy.API_NOT_FOUND));
        return missing(Map.of("error", "页面不存在。"));
    }

    private static ResponseEntity<?> missing(Map<String, Object> error) {
        return ResponseEntity.status(404).contentType(new MediaType("application", "json", StandardCharsets.UTF_8))
                .body(error);
    }
}
