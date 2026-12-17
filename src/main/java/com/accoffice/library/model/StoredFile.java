package com.accoffice.library.model;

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
@Table(name = "files")
@Getter
@Setter
public class StoredFile {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 50)
    private String section;

    @Column(name = "prefix_path", nullable = false, length = 300)
    private String prefixPath = "";

    @Column(nullable = false, length = 255)
    private String name;

    @Column(nullable = false, length = 150)
    private String mime;

    @Column(nullable = false)
    private long size;

    @Column(name = "minio_key", nullable = false, unique = true, length = 500)
    private String minioKey;

    @Column(name = "is_internal", nullable = false)
    private boolean internal;

    @Column(nullable = false)
    private boolean ready;

    @Column(nullable = false, length = 20)
    private String scope = "SHARED";

    @Column(name = "owner_id")
    private Long ownerId;

    @Column(nullable = false, length = 20)
    private String status = "READY";

    @Column(name = "current_version", nullable = false)
    private int currentVersion = 1;

    @Column(name = "source_module", length = 30)
    private String sourceModule;

    @Column(name = "expires_at")
    private OffsetDateTime expiresAt;

    @Column(name = "deleted_at")
    private OffsetDateTime deletedAt;

    @Column(name = "purge_after")
    private OffsetDateTime purgeAfter;

    @Column(name = "folder_id")
    private Long folderId;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "metadata_json")
    private com.fasterxml.jackson.databind.JsonNode metadataJson;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt = OffsetDateTime.now();
}
