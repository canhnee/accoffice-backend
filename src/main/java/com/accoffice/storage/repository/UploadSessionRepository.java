package com.accoffice.storage.repository;

import com.accoffice.storage.model.UploadSession;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UploadSessionRepository extends JpaRepository<UploadSession, UUID> {
    Optional<UploadSession> findByUserIdAndIdempotencyKey(Long userId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM UploadSession s WHERE s.id = :id AND s.userId = :userId")
    Optional<UploadSession> findLockedByIdAndUserId(@Param("id") UUID id, @Param("userId") Long userId);

    List<UploadSession> findByUserIdAndStatus(Long userId, String status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM UploadSession s WHERE s.status = 'RESERVED' AND s.expiresAt < :cutoff")
    List<UploadSession> findExpiredReserved(@Param("cutoff") OffsetDateTime cutoff);
}
