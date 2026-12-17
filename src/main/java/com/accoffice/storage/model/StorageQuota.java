package com.accoffice.storage.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.OffsetDateTime;

@Entity
@Table(name = "storage_quotas")
@Getter
@Setter
public class StorageQuota {
    @Id
    @Column(name = "user_id")
    private Long userId;

    @Column(name = "quota_bytes", nullable = false)
    private long quotaBytes = 10737418240L;

    @Column(name = "used_bytes", nullable = false)
    private long usedBytes = 0L;

    @Column(name = "reserved_bytes", nullable = false)
    private long reservedBytes = 0L;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt = OffsetDateTime.now();
}
