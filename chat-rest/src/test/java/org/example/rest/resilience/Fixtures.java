package org.example.rest.resilience;

import org.example.rest.config.AuditSettings;
import org.example.rest.config.ResilienceSettings;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpTimeoutException;
import java.time.Duration;

final class Fixtures {

    private Fixtures() {
    }

    static AuditSettings audit(Duration initialWait) {
        return new AuditSettings("http://localhost", Duration.ofMillis(200), Duration.ofMillis(800),
                Duration.ofMillis(200), Duration.ofMillis(500), Duration.ofMillis(2600), Duration.ofMillis(100),
                2, initialWait, Duration.ofSeconds(1), 0.5);
    }

    static ResilienceSettings resilience(int concurrent, int limit) {
        return new ResilienceSettings(10, 5, 50, Duration.ofSeconds(10), 2, concurrent, limit, Duration.ofMinutes(5));
    }

    static RestClientException status(int code, String retryAfter) {
        HttpHeaders headers = new HttpHeaders();
        if (retryAfter != null) {
            headers.set(HttpHeaders.RETRY_AFTER, retryAfter);
        }
        HttpStatus status = HttpStatus.valueOf(code);
        return status.is4xxClientError()
                ? HttpClientErrorException.create(status, "", headers, new byte[0], null)
                : HttpServerErrorException.create(status, "", headers, new byte[0], null);
    }

    static RestClientException timeout() {
        return new ResourceAccessException("timeout", new HttpTimeoutException("timeout"));
    }
}
