package org.example.rest.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("chat.audit")
public record AuditSettings(
        String baseUrl,
        Duration connectTimeout,
        Duration readTimeout,
        Duration tokenConnectTimeout,
        Duration tokenReadTimeout,
        Duration budget,
        Duration reserve,
        int maxAttempts,
        Duration initialWait,
        Duration maxWait,
        double jitter) {

    public AuditSettings {
        require(baseUrl != null && !baseUrl.isBlank(), "base-url");
        require(positive(connectTimeout), "connect-timeout");
        require(positive(readTimeout), "read-timeout");
        require(positive(tokenConnectTimeout), "token-connect-timeout");
        require(positive(tokenReadTimeout), "token-read-timeout");
        require(positive(budget), "budget");
        require(reserve != null && !reserve.isNegative(), "reserve");
        require(maxAttempts == 1 || maxAttempts == 2, "max-attempts");
        require(initialWait != null && !initialWait.isNegative(), "initial-wait");
        require(maxWait != null && maxWait.compareTo(initialWait) >= 0, "max-wait");
        require(jitter >= 0 && jitter < 1, "jitter");
    }

    /** Консервативный допуск одной попытки. */
    public Duration attemptAllowance() {
        return connectTimeout.plus(readTimeout);
    }

    private static boolean positive(Duration value) {
        return value != null && !value.isNegative() && !value.isZero();
    }

    private static void require(boolean condition, String name) {
        if (!condition) {
            throw new IllegalArgumentException("Invalid chat.audit." + name);
        }
    }
}
