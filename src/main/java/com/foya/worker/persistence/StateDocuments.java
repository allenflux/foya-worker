package com.foya.worker.persistence;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.foya.worker.AppConfig;
import com.foya.worker.ConfigStore;
import com.foya.worker.Json;
import com.foya.worker.TelegramDirectory;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.regex.Pattern;

/** Reject incomplete ledgers rather than treating them as a new delivery window. */
final class StateDocuments {
    private static final Pattern RECIPIENT = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> STATUSES = Set.of("sending", "sent", "needs_review");

    private StateDocuments() {}

    static void validate(String name, String json) throws IOException {
        try {
            JsonNode document = Json.MAPPER.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(json);
            if (document == null || !document.isObject()) throw new IOException();
            switch (name) {
                case StateStore.CONFIG -> ConfigStore.validateStored(Json.MAPPER.readerFor(AppConfig.class)
                        .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                        .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT).readValue(json));
                case StateStore.DIRECTORY -> TelegramDirectory.validateStored(document);
                case StateStore.DAILY -> validateDaily(document);
                case StateStore.HOURLY_ERROR, StateStore.HOURLY_PENDING -> validateHourly(document);
                default -> throw new IOException();
            }
        } catch (IOException | RuntimeException ignored) {
            // Jackson and database exception messages can contain credentials from the source document.
            throw new IOException("状态文档内容无效：" + name);
        }
    }

    private static void validateDaily(JsonNode document) throws IOException {
        for (var entry : document.properties()) {
            JsonNode delivery = entry.getValue();
            String prefix = LocalDate.parse(delivery.path("date").asText()) + ":";
            Instant.parse(delivery.path("time").asText());
            if (!entry.getKey().startsWith(prefix)
                    || !RECIPIENT.matcher(entry.getKey().substring(prefix.length())).matches()
                    || !STATUSES.contains(delivery.path("status").asText())) throw new IOException();
        }
    }

    private static void validateHourly(JsonNode document) throws IOException {
        JsonNode end = document.path("windowEnd");
        JsonNode recipients = document.path("recipients");
        if (document.size() != 2 || !end.isIntegralNumber() || !end.canConvertToLong() || end.longValue() < 0
                || !recipients.isObject() || end.longValue() == 0 && !recipients.isEmpty()) throw new IOException();
        for (var entry : recipients.properties()) {
            if (!RECIPIENT.matcher(entry.getKey()).matches() || !STATUSES.contains(entry.getValue().asText()))
                throw new IOException();
        }
    }
}
