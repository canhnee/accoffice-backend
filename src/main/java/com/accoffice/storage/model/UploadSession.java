package com.accoffice.storage.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "upload_sessions")
@Getter
@Setter
public class UploadSession {
    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "active_file_id")
    private Long activeFileId;

    @Column(name = "completed_file_id")
    private Long completedFileId;

    @Column(name = "folder_id")
    private Long folderId;

    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    @Column(nullable = false, length = 150)
    private String mime;

    @Column(name = "staging_key", nullable = false, length = 500)
    private String stagingKey;

    @Column(name = "expected_size", nullable = false)
    private long expectedSize;

    @Column(nullable = false, length = 20)
    private String retention = "PERMANENT";

    @Column(name = "source_module", nullable = false, length = 30)
    private String sourceModule = "LIB";

    @Column(name = "conflict_policy", nullable = false, length = 20)
    private String conflictPolicy = "RENAME";

    @Column(name = "idempotency_key", length = 120)
    private String idempotencyKey;

    @Column(nullable = false, length = 20)
    private String status = "RESERVED";

    @Column(name = "expires_at", nullable = false)
    private OffsetDateTime expiresAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt = OffsetDateTime.now();
}
