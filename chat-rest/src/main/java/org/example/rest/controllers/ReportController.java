package org.example.rest.controllers;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.example.contract.dto.ReportRequest;
import org.example.contract.dto.ReportResponse;
import org.example.rest.service.IdempotentReportService;
import org.example.rest.service.ReportService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/reports")
@Tag(name = "Reports", description = "Система жалоб на пользователей")
public class ReportController {

    private final ReportService reportService;
    private final IdempotentReportService idempotentReportService;

    public ReportController(ReportService reportService, IdempotentReportService idempotentReportService) {
        this.reportService = reportService;
        this.idempotentReportService = idempotentReportService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ReportResponse createReport(@Valid @RequestBody ReportRequest request) {
        return reportService.createReport(request);
    }

    @PostMapping("/idempotent")
    @PreAuthorize("hasAnyRole('SERVICE', 'USER', 'ADMIN')")
    public ResponseEntity<ReportResponse> createReportIdempotent(
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody ReportRequest request,
            Principal principal) {
        IdempotentReportService.Result result =
                idempotentReportService.create(principal.getName(), key, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Idempotency-Replayed", Boolean.toString(result.replayed()))
                .body(result.report());
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public List<ReportResponse> getAllReports() {
        return reportService.getAllReports();
    }
    @PatchMapping("/{id}/status")
    @PreAuthorize("hasRole('ADMIN')")
    public void updateStatus(@PathVariable UUID id, @RequestParam String status) {
        reportService.updateReportStatus(id, status);
    }

    @DeleteMapping("/block/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasRole('ADMIN')")
    public void blockUser(@PathVariable UUID userId) {
        reportService.blockUser(userId);
    }
}
