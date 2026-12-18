package com.accoffice.storage.repository;

import com.accoffice.storage.model.PersonalFolder;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface PersonalFolderRepository extends JpaRepository<PersonalFolder, Long> {
    org.springframework.data.domain.Page<PersonalFolder> findByOwnerIdAndScopeAndStatusOrderByPathAscIdAsc(
            Long ownerId, String scope, String status, org.springframework.data.domain.Pageable pageable);

    List<PersonalFolder> findByOwnerIdAndScopeAndStatusOrderByPathAsc(Long ownerId, String scope, String status);

    Optional<PersonalFolder> findByIdAndOwnerIdAndScope(Long id, Long ownerId, String scope);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM PersonalFolder f WHERE f.id = :id AND f.ownerId = :ownerId AND f.scope = 'PERSONAL'")
    Optional<PersonalFolder> findLockedByIdAndOwnerId(@Param("id") Long id, @Param("ownerId") Long ownerId);

    Optional<PersonalFolder> findByOwnerIdAndScopeAndStatusAndParentIdAndNameIgnoreCase(
            Long ownerId, String scope, String status, Long parentId, String name);

    List<PersonalFolder> findByOwnerIdAndScopeAndPathStartingWith(Long ownerId, String scope, String prefix);
}
