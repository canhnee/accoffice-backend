package com.accoffice.storage.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.OffsetDateTime;

@Entity
@Table(name = "publication_requests")
@Getter
@Setter
public class PublicationRequest {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "source_file_id")
    private Long sourceFileId;

    @Column(name = "source_version_id")
    private Long sourceVersionId;

    @Column(name = "source_file_name", nullable = false, length = 255)
    private String sourceFileName;

    @Column(name = "source_version_no", nullable = false)
    private int sourceVersionNo;

    @Column(name = "source_size", nullable = false)
    private long sourceSize;

    @Column(name = "target_file_id")
    private Long targetFileId;

    @Column(name = "target_section", nullable = false, length = 50)
    private String targetSection;

    @Column(name = "target_prefix", nullable = false, length = 300)
    private String targetPrefix = "";

    @Column(name = "target_internal", nullable = false)
    private boolean targetInternal;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String reason = "";

    @Column(name = "decision_reason", columnDefinition = "TEXT")
    private String decisionReason;

    @Column(nullable = false, length = 20)
    private String status = "PENDING";

    @Column(name = "requested_by", nullable = false)
    private Long requestedBy;

    @Column(name = "reviewed_by")
    private Long reviewedBy;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt = OffsetDateTime.now();

    @Column(name = "reviewed_at")
    private OffsetDateTime reviewedAt;
}
