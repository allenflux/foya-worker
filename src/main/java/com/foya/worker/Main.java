package com.foya.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foya.worker.web.SecurityModule;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration(exclude = UserDetailsServiceAutoConfiguration.class)
@Import({WorkerModule.class, WebModule.class, SecurityModule.class})
public class Main {
    @Bean ObjectMapper objectMapper() { return Json.MAPPER; }

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("--healthcheck")) {
            try {
                int port = Integer.parseInt(env("PORT", "8080"));
                var response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health")).timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.discarding());
                System.exit(response.statusCode() == 200 ? 0 : 1);
            } catch (Exception e) { System.exit(1); }
            return;
        }
        var options = List.of(args);
        if (options.contains("--migrate")) {
            new SpringApplicationBuilder(MigrationApplication.class).web(WebApplicationType.NONE).run(args).close();
            return;
        }
        if (options.contains("--local-only") || options.contains("--all-revisions") || options.stream().anyMatch(a -> a.startsWith("--min-days")))
            throw new IllegalArgumentException("导入选项必须与 --migrate 一起使用。");
        SpringApplication.run(Main.class, args);
    }
    private static String env(String name, String fallback) { String value = System.getenv(name); return value == null || value.isBlank() ? fallback : value; }
}
