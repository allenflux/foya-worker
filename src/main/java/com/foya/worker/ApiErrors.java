package com.foya.worker;

import com.fasterxml.jackson.core.JacksonException;
import com.foya.worker.web.RequestPolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
final class ApiErrors {
    private final WorkerService worker;

    ApiErrors(WorkerService worker) {
        this.worker = worker;
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> handle(Exception failure, HttpServletRequest request) {
        int status = switch (failure) {
            case TaskQueryService.TaskNotFoundException e -> 404;
            case com.foya.worker.reporting.DailyReports.MissingCacheException e -> 409;
            case IllegalStateException e -> 409;
            case IllegalArgumentException e -> 400;
            case JacksonException e -> 400;
            default -> 502;
        };
        String message = worker.redactSecrets(JobManager.safeError(failure));
        return ResponseEntity.status(status).body(RequestPolicy.error(request, status, message));
    }
}
