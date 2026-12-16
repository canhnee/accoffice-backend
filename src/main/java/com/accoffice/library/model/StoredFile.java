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

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt = OffsetDateTime.now();
}
