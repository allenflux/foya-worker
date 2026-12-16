package com.foya.worker;

import com.foya.worker.persistence.WorkerLock;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

class BootPostgresTest {
    @TempDir Path legacy;
    String url;
    final HttpClient client = HttpClient.newHttpClient();
    int port;

    private String[] arguments(String... extra) {
        var args = new java.util.ArrayList<>(List.of("--spring.datasource.url=" + url,
                "--spring.datasource.username=postgres", "--spring.datasource.password=", "--foya.data-dir=" + legacy,
                "--server.address=127.0.0.1", "--server.port=0", "--logging.level.root=WARN"));
        args.addAll(List.of(extra));
        return args.toArray(String[]::new);
    }

    private ServletWebServerApplicationContext start() {
        var app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Main.class).run(
                arguments("--foya.scheduling.enabled=false", "--foya.admin.username=qa", "--foya.admin.password=test-only-secure"));
        port = app.getWebServer().getPort();
        assertTrue(app.getBeansOfType(WorkerSchedules.Timers.class).isEmpty());
        return app;
    }

    private HttpResponse<String> request(String path, boolean auth, String put) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
        if (auth) request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString("qa:test-only-secure".getBytes()));
        if (put != null) request.header("Content-Type", "application/json").header("X-Requested-With", "foya-admin")
                .PUT(HttpRequest.BodyPublishers.ofString(put));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void actualMigrationAndBootKeepExistingContractsAcrossRestart() throws Exception {
        url = PostgresTestSupport.freshUrl();
        AppConfig config = new AppConfig();
        config.reportDays = 1;
        config.llmApiKey = "hidden-config-value";
        var original = Json.MAPPER.writeValueAsBytes(config);
        Files.write(legacy.resolve("config.json"), original);
        DailyStats day = new DailyStats();
        day.date = "2026-01-01";
        day.sourceFingerprint = StatsService.fingerprint(config, P0Client.resolveApiKey(config));
        day.timezone = config.timezone;
        day.schemaVersion = DailyStats.BILLING_SCHEMA;
        day.fetchedAt = "2026-01-02T01:00:00Z";
        day.latestWorkflows.put("42", new DailyStats.WorkflowObservation("工作流", day.date + "T03:00:00Z"));
        Json.MAPPER.writeValue(Files.createDirectory(legacy.resolve("cache")).resolve(day.date + ".json").toFile(), day);
        String[] migrate = arguments("--migrate", "--local-only");
        Main.main(migrate);
        Main.main(migrate);
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", ""));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM daily_stats", Integer.class));
        try (var app = start()) {
            assertThrows(IllegalStateException.class, () -> new WorkerLock(app.getBean(DataSourceProperties.class)));
            assertEquals(200, request("/health", false, null).statusCode());
            assertEquals(302, request("/", false, null).statusCode());
            assertEquals(200, request("/api/report?endDate=" + day.date, false, null).statusCode());
            assertEquals(Json.MAPPER.valueToTree(Map.of("42", "工作流")), Json.MAPPER.readTree(request("/api/task-workflows", false, null).body()));
            assertEquals(401, request("/actuator/prometheus", false, null).statusCode());
            assertEquals(401, request("/v3/api-docs", false, null).statusCode());
            var response = request("/api/config", true, "{\"reportDays\":3}");
            assertEquals(200, response.statusCode(), response.body());
            assertFalse(response.body().contains(config.llmApiKey));
        }
        Main.main(migrate);
        try (var app = start()) {
            assertEquals(200, request("/health", false, null).statusCode());
            assertEquals(401, request("/api/status", false, null).statusCode());
            assertEquals(401, request("/api/config", false, "{\"reportDays\":7}").statusCode());
            var configResponse = request("/api/config", true, null);
            assertEquals(200, configResponse.statusCode());
            assertEquals(3, Json.MAPPER.readTree(configResponse.body()).path("reportDays").asInt());
            assertFalse(configResponse.body().contains(config.llmApiKey));
            assertEquals(200, request("/actuator/health/readiness", true, null).statusCode());
            var metrics = request("/actuator/prometheus", true, null);
            assertEquals(200, metrics.statusCode());
            assertTrue(metrics.body().contains("foya_job_running"));
            var api = request("/v3/api-docs", true, null);
            assertEquals(200, api.statusCode());
            assertTrue(Json.MAPPER.readTree(api.body()).path("paths").has("/api/task-workflows"));
        }
        assertArrayEquals(original, Files.readAllBytes(legacy.resolve("config.json")));
    }

    @Test void partialImportCannotRunScheduledJobs() throws Exception {
        var jdbc = PostgresTestSupport.database();
        var state = new com.foya.worker.persistence.PostgresStateStore(jdbc);
        var migration = new LegacyMigration(jdbc, state, new PostgresDailyCacheStore(jdbc), legacy);
        migration.requireReady();
        Files.writeString(legacy.resolve("config.json"), "{");
        assertThrows(IllegalStateException.class, migration::requireReady);
        assertThrows(java.io.IOException.class, () -> migration.migrate(false, false, 0, () -> true));
        assertThrows(IllegalStateException.class, migration::requireReady);
        Files.writeString(legacy.resolve("config.json"), "{}");
        migration.migrate(false, false, 0, () -> true);
        migration.requireReady();
        Files.writeString(legacy.resolve("config.json"), "{\"reportDays\":4}");
        assertThrows(java.io.IOException.class, () -> migration.migrate(false, false, 0, () -> true));
    }

    @Test void anonymousQueriesAndAuthenticatedDashboardHaveSeparateAccess() throws Exception {
        url = PostgresTestSupport.freshUrl();
        try (var app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Main.class).run(
                arguments("--foya.admin.username=qa", "--foya.admin.password=test-only-secure"))) {
            port = app.getWebServer().getPort();
            assertEquals(1, app.getBeansOfType(WorkerSchedules.Timers.class).size());
            for (var path : List.of("/api/config", "/api/status", "/api/ai/status", "/api/hourly-errors/targets",
                    "/api/hourly-pending/targets", "/v3/api-docs", "/actuator/prometheus"))
                assertEquals(401, request(path, false, null).statusCode(), path);
            for (var path : List.of("/api/task-workflows", "/api/task-workflows/details", "/api/mappings", "/health"))
                assertEquals(200, request(path, false, null).statusCode(), path);
            assertEquals(401, request("/api/mappings", false, "{}").statusCode());
            var base = "http://127.0.0.1:" + port;
            var session = HttpClient.newBuilder().cookieHandler(new java.net.CookieManager()).build();
            var lookup = HttpRequest.newBuilder(URI.create(base + "/api/tasks/lookup")).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertEquals(400, session.send(lookup, HttpResponse.BodyHandlers.discarding()).statusCode());
            var login = URI.create(base + "/login");
            var form = session.send(HttpRequest.newBuilder(login).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, form.statusCode());
            var token = java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(form.body());
            assertTrue(token.find());
            var post = HttpRequest.newBuilder(login).header("Content-Type", "application/x-www-form-urlencoded");
            String credentials = "username=qa&password=test-only-secure";
            var invalid = post.POST(HttpRequest.BodyPublishers.ofString(credentials)).build();
            assertEquals(403, session.send(invalid, HttpResponse.BodyHandlers.discarding()).statusCode());
            var valid = post.POST(HttpRequest.BodyPublishers.ofString(credentials + "&_csrf=" + token.group(1))).build();
            var result = session.send(valid, HttpResponse.BodyHandlers.discarding());
            assertEquals(302, result.statusCode());
            var config = HttpRequest.newBuilder(URI.create(base + "/api/config")).build();
            var response = session.send(config, HttpResponse.BodyHandlers.discarding());
            assertEquals(200, response.statusCode());
            assertEquals("true", response.headers().firstValue("X-Foya-Authenticated").orElseThrow());
            var logout = HttpRequest.newBuilder(URI.create(base + "/api/logout")).header("X-Requested-With", "foya-admin")
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(204, session.send(logout, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(401, session.send(config, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }
}
