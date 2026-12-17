package com.accoffice.storage.repository;

import com.accoffice.storage.model.StorageQuota;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface StorageQuotaRepository extends JpaRepository<StorageQuota, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT q FROM StorageQuota q WHERE q.userId = :userId")
    Optional<StorageQuota> findLockedByUserId(@Param("userId") Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT q FROM StorageQuota q WHERE q.userId IN :userIds ORDER BY q.userId ASC")
    List<StorageQuota> findLockedByUserIdsOrderByUserIdAsc(@Param("userIds") List<Long> userIds);
}
