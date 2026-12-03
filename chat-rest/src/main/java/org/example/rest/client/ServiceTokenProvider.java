package org.example.rest.client;

import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.stereotype.Component;

/** Сервисный токен берётся один раз до блока повторов; менеджер кэширует его сам. */
@Component
public class ServiceTokenProvider {

    private final AuthorizedClientServiceOAuth2AuthorizedClientManager manager;
    private final OAuth2AuthorizeRequest request = OAuth2AuthorizeRequest
            .withClientRegistrationId("chat-audit")
            .principal("chat-rest")
            .build();

    public ServiceTokenProvider(AuthorizedClientServiceOAuth2AuthorizedClientManager manager) {
        this.manager = manager;
    }

    public String token() {
        OAuth2AuthorizedClient client = manager.authorize(request);
        if (client == null) {
            throw new IllegalStateException("Service token is not available");
        }
        return client.getAccessToken().getTokenValue();
    }
}
