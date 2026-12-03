package org.example.rest.service;

import org.example.contract.dto.ReportRequest;
import org.example.rest.client.AuditClient;
import org.example.rest.event.ProfileEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class ReportIdempotencyIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @MockBean
    ProfileEventPublisher eventPublisher;
    @MockBean
    AuditClient auditClient;

    @Autowired
    IdempotentReportService service;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PlatformTransactionManager transactions;
    @Autowired
    MockMvc mvc;

    private final String key = UUID.randomUUID().toString();
    private final UUID reporter = UUID.randomUUID();
    private final UUID reported = UUID.randomUUID();

    @BeforeEach
    void profiles() {
        jdbc.update("DELETE FROM report_idempotency");
        jdbc.update("DELETE FROM reports");
        for (UUID id : List.of(reporter, reported)) {
            jdbc.update("INSERT INTO profiles(id, nickname, age, preferred_language) VALUES (?, ?, 30, 'en')",
                    id, id.toString());
        }
    }

    private ReportRequest request(String reason) {
        return new ReportRequest(reporter, reported, reason);
    }

    private int reports() {
        return jdbc.queryForObject("SELECT count(*) FROM reports", Integer.class);
    }

    private int keys() {
        return jdbc.queryForObject("SELECT count(*) FROM report_idempotency", Integer.class);
    }

    private HttpStatus failure(Callable<?> call) {
        ResponseStatusException error = catchThrowableOfType(call::call, ResponseStatusException.class);
        assertThat(error).isNotNull();
        return HttpStatus.valueOf(error.getStatusCode().value());
    }

    @Test
    void repeatReturnsSavedSnapshotEvenAfterStatusChange() {
        var first = service.create("alice", key, request("spam"));
        jdbc.update("UPDATE reports SET status = 'RESOLVED'");
        var repeat = service.create("alice", key, request("  spam  "));

        assertThat(first.replayed()).isFalse();
        assertThat(repeat.replayed()).isTrue();
        assertThat(repeat.report()).isEqualTo(first.report());
        assertThat(reports()).isEqualTo(1);
        assertThat(keys()).isEqualTo(1);
    }

    @Test
    void changedBodyIsRejected() {
        service.create("alice", key, request("spam"));
        assertThat(failure(() -> service.create("alice", key, request("Spam"))))
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(reports()).isEqualTo(1);
    }

    @Test
    void keysOfDifferentUsersAreIsolated() {
        var alice = service.create("alice", key, request("spam"));
        var bob = service.create("bob", key, request("spam"));
        assertThat(bob.replayed()).isFalse();
        assertThat(bob.report().id()).isNotEqualTo(alice.report().id());
        assertThat(reports()).isEqualTo(2);
    }

    @Test
    void expiredKeyIsGoneAndHasNoEffect() {
        service.create("alice", key, request("spam"));
        jdbc.update("UPDATE report_idempotency SET expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second'");
        assertThat(failure(() -> service.create("alice", key, request("spam")))).isEqualTo(HttpStatus.GONE);
        assertThat(reports()).isEqualTo(1);
    }

    @Test
    void rollbackRemovesBothKeyAndReport() {
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            service.create("alice", key, request("spam"));
            assertThat(reports()).isEqualTo(1);
            throw new IllegalStateException("crash before commit");
        })).hasMessage("crash before commit");
        assertThat(reports()).isZero();
        assertThat(keys()).isZero();

        assertThat(service.create("alice", key, request("spam")).replayed()).isFalse();
    }

    @Test
    void parallelRequestsCreateOneReport() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<IdempotentReportService.Result> call = () -> {
                start.await();
                return service.create("alice", key, request("spam"));
            };
            Future<IdempotentReportService.Result> a = pool.submit(call);
            Future<IdempotentReportService.Result> b = pool.submit(call);
            start.countDown();
            var first = a.get(10, TimeUnit.SECONDS);
            var second = b.get(10, TimeUnit.SECONDS);

            assertThat(first.report()).isEqualTo(second.report());
            assertThat(List.of(first.replayed(), second.replayed())).containsExactlyInAnyOrder(true, false);
            assertThat(reports()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void heldLockGivesConflictWithoutEffect() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                service.create("alice", key, request("spam"));
                locked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(failure(() -> service.create("alice", key, request("spam")))).isEqualTo(HttpStatus.CONFLICT);
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
            assertThat(reports()).isEqualTo(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void httpContractAndSecurity() throws Exception {
        String body = """
                {"reporterId":"%s","reportedId":"%s","reason":"spam"}""".formatted(reporter, reported);
        JwtRequestPostProcessor user = jwt().jwt(token -> token.subject("alice"))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"));

        mvc.perform(post("/api/reports/idempotent").with(user).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andExpect(header().string("Idempotency-Replayed", "false"));
        mvc.perform(post("/api/reports/idempotent").with(user).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andExpect(header().string("Idempotency-Replayed", "true"));
        mvc.perform(post("/api/reports/idempotent").with(user)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/reports/idempotent").with(user).header("Idempotency-Key", "1-1-1-1-1")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/reports/idempotent").with(jwt()).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/reports/idempotent").header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/profiles/{id}/activity", reporter)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/profiles/{id}/activity", UUID.randomUUID()).with(user))
                .andExpect(status().isNotFound());
        assertThat(reports()).isEqualTo(1);
    }
}
