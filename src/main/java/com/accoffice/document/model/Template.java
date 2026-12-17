package com.accoffice.document.model;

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
@Table(name = "templates")
@Getter
@Setter
public class Template {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(nullable = false, length = 50)
    private String category = "CKS_REQUEST";

    @Column(nullable = false, length = 80)
    private String provider = "";

    @Column(nullable = false, columnDefinition = "TEXT")
    private String description = "";

    @Column(name = "minio_key", nullable = false, unique = true, length = 255)
    private String minioKey;

    @Column(name = "orig_minio_key", length = 255)
    private String origMinioKey;

    @Column(name = "file_id")
    private Long fileId;

    @Column(nullable = false)
    private int uses = 0;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "fields_json", nullable = false)
    private com.fasterxml.jackson.databind.JsonNode fields;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt = OffsetDateTime.now();
}
