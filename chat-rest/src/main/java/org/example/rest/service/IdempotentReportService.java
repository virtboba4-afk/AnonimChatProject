package org.example.rest.service;

import org.example.contract.dto.ReportRequest;
import org.example.contract.dto.ReportResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

/** Ключ, жалоба и снимок ответа фиксируются одной локальной транзакцией. */
@Service
public class IdempotentReportService {

    static final String OPERATION = "create-report-v1";
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final Pattern FULL_UUID = Pattern.compile(
            "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    public record Result(ReportResponse report, boolean replayed) {
    }

    private record Saved(String fingerprint, boolean expired, UUID reportId, String status, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;
    private final ReportService reportService;

    public IdempotentReportService(JdbcTemplate jdbc, ReportService reportService) {
        this.jdbc = jdbc;
        this.reportService = reportService;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result create(String principalId, String rawKey, ReportRequest raw) {
        UUID key = parseKey(rawKey);
        ReportRequest request = new ReportRequest(raw.reporterId(), raw.reportedId(), raw.reason().trim());
        String fingerprint = fingerprint(request);

        if (!claim(principalId, key, fingerprint)) {
            return replay(principalId, key, fingerprint, request);
        }

        ReportResponse report = reportService.createReport(request);
        // PostgreSQL хранит микросекунды: первый ответ должен совпасть с повтором
        Instant createdAt = report.createdAt().truncatedTo(ChronoUnit.MICROS);
        // JPA откладывает INSERT до flush, а строка ключа ссылается на жалобу
        reportService.flush();
        jdbc.update("""
                UPDATE report_idempotency
                SET state = 'COMPLETED', report_id = ?, response_status = ?, response_created_at = ?
                WHERE principal_id = ? AND operation = ? AND operation_key = ?
                """, report.id(), report.status(), Timestamp.from(createdAt), principalId, OPERATION, key);
        return new Result(response(report.id(), request, report.status(), createdAt), false);
    }

    private boolean claim(String principalId, UUID key, String fingerprint) {
        jdbc.execute("SET LOCAL lock_timeout = '1000ms'");
        jdbc.execute("SET LOCAL statement_timeout = '2000ms'");
        try {
            return jdbc.update("""
                    INSERT INTO report_idempotency
                        (principal_id, operation, operation_key, request_fingerprint, state)
                    VALUES (?, ?, ?, ?, 'IN_PROGRESS')
                    ON CONFLICT DO NOTHING
                    """, principalId, OPERATION, key, fingerprint) == 1;
        } catch (DataAccessException failure) {
            for (Throwable t = failure; t != null; t = t.getCause()) {
                if (t instanceof SQLException sql && LOCK_NOT_AVAILABLE.equals(sql.getSQLState())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "Запрос с этим ключом ещё выполняется", failure);
                }
            }
            throw failure;
        }
    }

    private Result replay(String principalId, UUID key, String fingerprint, ReportRequest request) {
        Saved saved = jdbc.queryForObject("""
                SELECT request_fingerprint, expires_at <= CURRENT_TIMESTAMP AS expired,
                       report_id, response_status, response_created_at
                FROM report_idempotency
                WHERE principal_id = ? AND operation = ? AND operation_key = ?
                """, (rs, row) -> new Saved(
                rs.getString("request_fingerprint"),
                rs.getBoolean("expired"),
                rs.getObject("report_id", UUID.class),
                rs.getString("response_status"),
                rs.getTimestamp("response_created_at").toInstant()), principalId, OPERATION, key);

        if (saved.expired()) {
            throw new ResponseStatusException(HttpStatus.GONE, "Срок действия ключа истёк");
        }
        if (!saved.fingerprint().equals(fingerprint)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Ключ уже использован с другим телом запроса");
        }
        // Отпечаток совпал, поэтому нормализованные поля запроса равны исходным
        return new Result(response(saved.reportId(), request, saved.status(), saved.createdAt()), true);
    }

    private static ReportResponse response(UUID id, ReportRequest request, String status, Instant createdAt) {
        return new ReportResponse(id, request.reporterId(), request.reportedId(), request.reason(), status, createdAt);
    }

    private static UUID parseKey(String rawKey) {
        if (rawKey == null || !FULL_UUID.matcher(rawKey).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key должен быть полным UUID");
        }
        return UUID.fromString(rawKey);
    }

    /** UUID имеют фиксированную длину, а причина идёт последней, поэтому запись однозначна. */
    static String fingerprint(ReportRequest request) {
        String canonical = request.reporterId() + "\n" + request.reportedId() + "\n" + request.reason();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
