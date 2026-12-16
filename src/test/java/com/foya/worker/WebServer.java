package com.foya.worker;

import java.util.Map;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;

/** Real HTTP fixture for pipeline tests with a caller-owned WorkerService and no external database. */
final class WebServer implements AutoCloseable {
    @Configuration(proxyBeanMethods = false)
    @Import(WebModule.class)
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class, WebMvcAutoConfiguration.class})
    static class TestApplication {}

    private final AnnotationConfigServletWebServerApplicationContext context =
            new AnnotationConfigServletWebServerApplicationContext();

    WebServer(WorkerService worker, String bind, int port) {
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("http-test",
                Map.of("server.address", bind, "server.port", port, "server.shutdown", "immediate")));
        context.getBeanFactory().registerSingleton("worker", worker);
        context.getBeanFactory().registerSingleton("objectMapper", Json.MAPPER);
        context.register(TestApplication.class);
    }

    void start() {
        context.refresh();
    }

    int port() {
        return context.getWebServer().getPort();
    }

    @Override
    public void close() {
        context.close();
    }
}
