package com.foya.worker.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public final class RequestPolicy extends OncePerRequestFilter {
    private static final String CSP = "default-src 'self'; script-src 'self' https://cdn.jsdelivr.net; "
            + "style-src 'self' 'unsafe-inline' https://cdn.jsdelivr.net; img-src 'self' data:; connect-src 'self'; "
            + "object-src 'none'; base-uri 'none'; frame-ancestors 'none'";
    public static final String API_NOT_FOUND = "接口不存在或请求方式不正确。";
    private static final String REQUEST_ID = "X-Request-ID";
    private final ObjectMapper mapper;
    private final boolean loopbackOnly;

    public RequestPolicy(ObjectMapper mapper, boolean loopbackOnly) {
        this.mapper = mapper;
        this.loopbackOnly = loopbackOnly;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = UUID.randomUUID().toString();
        request.setAttribute(REQUEST_ID, id);
        response.setHeader(REQUEST_ID, id);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Security-Policy", CSP);

        String host = request.getHeader("Host");
        String method = request.getMethod();
        String path = request.getServletPath();
        boolean api = path.startsWith("/api/");
        if (loopbackOnly && !localHost(host)) {
            reject(request, response, 403, "无效的后台访问地址。");
            return;
        }
        if (api || path.equals("/health")) response.setContentType("application/json; charset=utf-8");
        boolean lookup = path.equals("/api/tasks/lookup") && method.equals("POST");
        boolean login = path.equals("/login") && method.equals("POST");
        if (api && !method.equals("GET") && !lookup) {
            if (!"foya-admin".equals(request.getHeader("X-Requested-With"))) {
                reject(request, response, 403, "缺少后台请求标识。");
                return;
            }
            String origin = request.getHeader("Origin");
            if (origin != null && !originMatches(origin, host)) {
                reject(request, response, 403, "不允许跨站修改配置。");
                return;
            }
            // Spring automatically maps HEAD and OPTIONS. The original API accepts only these three verbs.
            if (!method.equals("POST") && !method.equals("PUT")) {
                reject(request, response, 404, API_NOT_FOUND);
                return;
            }
        } else if (!api && !login && !method.equals("GET") && !method.equals("HEAD")) {
            response.setStatus(405);
            response.setContentType("application/json; charset=utf-8");
            mapper.writeValue(response.getOutputStream(), Map.of("error", "请求方式不允许。"));
            return;
        } else if (path.equals("/health") && method.equals("HEAD")) {
            response.setStatus(404);
            return;
        }
        chain.doFilter(request, response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, int status, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json; charset=utf-8");
        mapper.writeValue(response.getOutputStream(), error(request, status, message));
    }

    public static Map<String, Object> error(HttpServletRequest request, int status, String message) {
        var details = Map.of("requestId", request.getAttribute(REQUEST_ID), "time", Instant.now().toString(),
                "method", request.getMethod(), "path", request.getServletPath(), "status", status, "message", message);
        return Map.of("error", message, "errorDetails", details);
    }

    private static boolean localHost(String host) {
        if (host == null) return false;
        try {
            String name = URI.create("http://" + host).getHost();
            return name != null && Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(name);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean originMatches(String origin, String host) {
        try {
            return host != null && host.equalsIgnoreCase(URI.create(origin).getRawAuthority());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
