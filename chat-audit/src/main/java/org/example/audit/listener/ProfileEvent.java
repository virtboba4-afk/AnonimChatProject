package org.example.audit.listener;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * Разобранный и проверенный конверт события о профиле.
 * Неизвестные поля пропускаются (обратная совместимость), обязательные проверяются строго.
 */
public record ProfileEvent(UUID eventId, String eventType, Instant occurredAt, UUID profileId, String nickname,
                           String requestId, String traceparent) {

    static final Set<String> SUPPORTED_TYPES = Set.of("profile.created", "profile.search.started");
    static final int SUPPORTED_VERSION = 1;

    public static ProfileEvent parse(ObjectMapper json, byte[] body) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (IOException e) {
            throw new InvalidEventException("Тело сообщения – не JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidEventException("Ожидался JSON-объект");
        }
        JsonNode metadata = required(root, "metadata");
        JsonNode payload = required(root, "payload");
        String type = text(metadata, "eventType");
        if (!SUPPORTED_TYPES.contains(type)) {
            throw new InvalidEventException("Неподдерживаемый eventType: " + type);
        }
        JsonNode version = metadata.get("eventVersion");
        // старые прямые публикации (search.started) версию не передают – это версия 1
        if (version != null && !version.isNull() && version.asInt(-1) != SUPPORTED_VERSION) {
            throw new InvalidEventException("Неподдерживаемая версия события: " + version);
        }
        return new ProfileEvent(
                uuid(metadata, "eventId"),
                type,
                instant(metadata, "timestamp"),
                uuid(payload, "profileId"),
                optional(payload, "nickname"),
                optional(metadata, "requestId"),
                optional(metadata, "traceparent"));
    }

    private static JsonNode required(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            throw new InvalidEventException("Нет обязательного поля " + field);
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = required(node, field);
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new InvalidEventException("Поле " + field + " должно быть строкой");
        }
        return value.asText();
    }

    private static UUID uuid(JsonNode node, String field) {
        try {
            return UUID.fromString(text(node, field));
        } catch (IllegalArgumentException e) {
            throw new InvalidEventException("Поле " + field + " должно быть UUID");
        }
    }

    private static Instant instant(JsonNode node, String field) {
        JsonNode value = required(node, field);
        try {
            // Jackson может записать Instant строкой ISO-8601 или числом секунд
            return value.isNumber()
                    ? Instant.ofEpochMilli(Math.round(value.asDouble() * 1000))
                    : Instant.parse(value.asText());
        } catch (RuntimeException e) {
            throw new InvalidEventException("Поле " + field + " должно быть временем");
        }
    }

    private static String optional(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    public static class InvalidEventException extends RuntimeException {
        public InvalidEventException(String message) {
            super(message);
        }
    }
}
