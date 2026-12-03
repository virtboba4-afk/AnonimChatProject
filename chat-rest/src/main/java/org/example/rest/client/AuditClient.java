package org.example.rest.client;

import org.example.rest.resilience.AuditProtection;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.UUID;

@Component
public class AuditClient {

    private final RestClient auditRestClient;
    private final ServiceTokenProvider tokens;
    private final AuditProtection protection;

    public AuditClient(RestClient auditRestClient, ServiceTokenProvider tokens, AuditProtection protection) {
        this.auditRestClient = auditRestClient;
        this.tokens = tokens;
        this.protection = protection;
    }

    public ActivityResult activityOf(UUID profileId) {
        // Сбой выдачи токена не повторяется и не маскируется частичным ответом
        String token = tokens.token();
        return protection.execute(() -> auditRestClient.get()
                .uri("/internal/audit/{profileId}", profileId)
                .headers(headers -> headers.setBearerAuth(token))
                .retrieve()
                .body(new ParameterizedTypeReference<List<ActivityEntry>>() {
                }));
    }
}
