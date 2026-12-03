package org.example.rest.resilience;

import org.example.rest.config.AuditSettings;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClientResponseException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.function.DoubleSupplier;

/** Экспоненциальная пауза со случайным разбросом и учётом Retry-After. */
final class RetryDelay {

    private final AuditSettings settings;
    private final Clock clock;
    private final DoubleSupplier random;

    RetryDelay(AuditSettings settings, Clock clock, DoubleSupplier random) {
        this.settings = settings;
        this.clock = clock;
        this.random = random;
    }

    /** Подсказку сервера до max-wait не обрезаем: слишком долгую отсечёт проверка бюджета. */
    Duration afterFailure(int failedAttempt, Throwable error) {
        Duration policy = policyWait(failedAttempt);
        Duration server = serverWait(error);
        return server.compareTo(policy) > 0 ? server : policy;
    }

    Duration policyWait(int failedAttempt) {
        double max = settings.maxWait().toMillis();
        double base = Math.min(max, settings.initialWait().toMillis() * Math.pow(2, failedAttempt - 1));
        double factor = 1 - settings.jitter() + 2 * settings.jitter() * random.getAsDouble();
        return Duration.ofMillis(Math.round(Math.min(max, base * factor)));
    }

    Duration serverWait(Throwable error) {
        RestClientResponseException response = HttpFailures.find(error, RestClientResponseException.class);
        HttpHeaders headers = response == null ? null : response.getResponseHeaders();
        String value = headers == null ? null : headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null) {
            return Duration.ZERO;
        }
        value = value.trim();
        if (value.matches("\\d{1,9}")) {
            return Duration.ofSeconds(Long.parseLong(value));
        }
        try {
            Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration wait = Duration.between(clock.instant(), at);
            return wait.isNegative() ? Duration.ZERO : wait;
        } catch (DateTimeParseException invalid) {
            return Duration.ZERO;
        }
    }
}
