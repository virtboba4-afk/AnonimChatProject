CREATE TABLE report_idempotency (
    principal_id        VARCHAR(255) NOT NULL,
    operation           VARCHAR(64)  NOT NULL,
    operation_key       UUID         NOT NULL,
    request_fingerprint CHAR(64)     NOT NULL,
    state               VARCHAR(16)  NOT NULL CHECK (state IN ('IN_PROGRESS', 'COMPLETED')),
    report_id           UUID         REFERENCES reports(id),
    -- снимок ответа: повтор вернёт именно его, даже если жалобу потом изменят
    response_status     VARCHAR(50),
    response_created_at TIMESTAMP WITH TIME ZONE,
    created_at          TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at          TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP + INTERVAL '24 hours',
    PRIMARY KEY (principal_id, operation, operation_key),
    CHECK (state <> 'COMPLETED' OR (report_id IS NOT NULL AND response_status IS NOT NULL
        AND response_created_at IS NOT NULL))
);
