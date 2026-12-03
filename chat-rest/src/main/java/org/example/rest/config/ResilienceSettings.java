package org.example.rest.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("chat.resilience")
public record ResilienceSettings(
        int windowSize,
        int minimumCalls,
        float failureThreshold,
        Duration openWait,
        int halfOpenCalls,
        int maxConcurrentCalls,
        int limitForPeriod,
        Duration limitRefreshPeriod) {

    public ResilienceSettings {
        require(windowSize > 0, "window-size");
        require(minimumCalls > 0 && minimumCalls <= windowSize, "minimum-calls");
        require(failureThreshold > 0 && failureThreshold <= 100, "failure-threshold");
        require(openWait != null && openWait.toMillis() > 0, "open-wait");
        require(halfOpenCalls > 0, "half-open-calls");
        require(maxConcurrentCalls > 0, "max-concurrent-calls");
        require(limitForPeriod > 0, "limit-for-period");
        require(limitRefreshPeriod != null && limitRefreshPeriod.toMillis() > 0, "limit-refresh-period");
    }

    private static void require(boolean condition, String name) {
        if (!condition) {
            throw new IllegalArgumentException("Invalid chat.resilience." + name);
        }
    }
}
