package com.accoffice.library.repository;

import com.accoffice.library.model.StoredFile;
import org.springframework.data.jpa.repository.JpaRepository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

public interface StoredFileRepository extends JpaRepository<StoredFile, Long> {
    List<StoredFile> findBySectionAndReadyTrueOrderByPrefixPathAscNameAsc(String section);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<StoredFile> findTop100ByReadyFalseAndCreatedAtBefore(OffsetDateTime cutoff);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<StoredFile> findLockedById(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<StoredFile> findBySectionAndReadyTrueAndInternalOrderById(String section, boolean internal);
}
