package org.example.contract.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public record ReportRequest(
        @NotNull UUID reporterId,
        @NotNull UUID reportedId,
        @NotBlank @Size(max = 500) String reason
) {}
