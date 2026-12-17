package com.accoffice.library.repository;

import com.accoffice.library.model.StoredFile;
import org.springframework.data.jpa.repository.JpaRepository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

public interface StoredFileRepository extends JpaRepository<StoredFile, Long> {
    @Query("SELECT f FROM StoredFile f WHERE f.section = :section AND f.ready = true AND f.ownerId IS NULL AND f.scope IN ('SHARED', 'INTERNAL') ORDER BY f.prefixPath ASC, f.name ASC")
    List<StoredFile> findCompanyReadyBySection(@Param("section") String section);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<StoredFile> findLockedById(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM StoredFile f WHERE f.section = :section AND f.ready = true AND f.internal = :internal AND f.ownerId IS NULL AND f.scope IN ('SHARED', 'INTERNAL') ORDER BY f.id ASC")
    List<StoredFile> findCompanyReadyForMove(@Param("section") String section, @Param("internal") boolean internal);
}
