package com.accoffice.storage.repository;

import com.accoffice.storage.model.PublicationRequest;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface PublicationRequestRepository extends JpaRepository<PublicationRequest, Long> {
    List<PublicationRequest> findByRequestedByOrderByCreatedAtDescIdDesc(Long requestedBy);

    List<PublicationRequest> findAllByOrderByCreatedAtDescIdDesc();

    Optional<PublicationRequest> findBySourceFileIdAndSourceVersionIdAndStatus(Long sourceFileId, Long sourceVersionId, String status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PublicationRequest p WHERE p.id = :id")
    Optional<PublicationRequest> findLockedById(@Param("id") Long id);
}
