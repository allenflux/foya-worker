package com.foya.worker.web;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Locale;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Preserve empty JSON bodies as {}, and bound reads even for chunked requests. */
public record JsonBodyResolver(ObjectMapper mapper) implements HandlerMethodArgumentResolver {
    private static final int MAX_BODY = 2 * 1024 * 1024;

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == JsonNode.class;
    }

    @Override
    public JsonNode resolveArgument(MethodParameter parameter, ModelAndViewContainer container,
                                    NativeWebRequest request, WebDataBinderFactory binderFactory) throws IOException {
        HttpServletRequest http = request.getNativeRequest(HttpServletRequest.class);
        String type = http.getContentType();
        if (type == null || !type.toLowerCase(Locale.ROOT).startsWith("application/json"))
            throw new IllegalArgumentException("请求内容应为 JSON。");
        byte[] bytes = http.getInputStream().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) throw new IllegalArgumentException("配置文件过大，最多 2 MB。");
        try {
            return bytes.length == 0 ? mapper.createObjectNode() : mapper.readTree(bytes);
        } catch (JacksonException invalid) {
            // Jackson parse messages may contain part of a credential submitted in the request.
            throw new IllegalArgumentException("请求内容应为 JSON。");
        }
    }
}
