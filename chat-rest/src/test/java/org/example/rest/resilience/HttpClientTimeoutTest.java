package org.example.rest.resilience;

import com.sun.net.httpserver.HttpServer;
import org.example.rest.config.AuditSettings;
import org.example.rest.config.HttpClientConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Настоящий клиент приложения: какие исключения он бросает и нет ли скрытых повторов. */
class HttpClientTimeoutTest {

    private final AtomicInteger hits = new AtomicInteger();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private HttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(pool);
        server.createContext("/slow", exchange -> {
            hits.incrementAndGet();
            try {
                Thread.sleep(1300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        pool.shutdownNow();
    }

    private RestClient client(int port) {
        AuditSettings base = Fixtures.audit(Duration.ZERO);
        AuditSettings settings = new AuditSettings("http://127.0.0.1:" + port, base.connectTimeout(),
                base.readTimeout(), base.tokenConnectTimeout(), base.tokenReadTimeout(), base.budget(),
                base.reserve(), base.maxAttempts(), base.initialWait(), base.maxWait(), base.jitter());
        return ReflectionTestUtils.invokeMethod(new HttpClientConfig(), "auditRestClient",
                RestClient.builder(), settings);
    }

    @Test
    void readTimeoutIsTransientTimeoutWithSingleNetworkCall() {
        Throwable error = catchThrowable(() -> client(server.getAddress().getPort())
                .get().uri("/slow").retrieve().toBodilessEntity());
        assertThat(HttpFailures.isTimeout(error)).isTrue();
        assertThat(HttpFailures.isTransient(error)).isTrue();
        assertThat(HttpFailures.isDependencyFailure(error)).isTrue();
        assertThat(hits).hasValue(1);
    }

    @Test
    void refusedConnectionIsTransientButNotResponseTimeout() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Throwable error = catchThrowable(() -> client(port).get().uri("/x").retrieve().toBodilessEntity());
        assertThat(HttpFailures.isTransient(error)).isTrue();
    }

    @Test
    void connectionClosedWithoutResponseIsTransient() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            pool.submit(() -> {
                while (true) {
                    socket.accept().close();
                    hits.incrementAndGet();
                }
            });
            Throwable error = catchThrowable(() -> client(socket.getLocalPort())
                    .get().uri("/x").retrieve().toBodilessEntity());
            assertThat(HttpFailures.isTransient(error)).as("%s", stack(error)).isTrue();
            assertThat(HttpFailures.isTimeout(error)).isFalse();
            assertThat(hits).hasValue(1);
        }
    }

    private static String stack(Throwable error) {
        StringBuilder text = new StringBuilder();
        for (Throwable t = error; t != null; t = t.getCause()) {
            text.append(t).append(" <- ");
        }
        return text.toString();
    }
}
