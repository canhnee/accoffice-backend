package com.accoffice.storage.repository;

import com.accoffice.storage.model.FileVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FileVersionRepository extends JpaRepository<FileVersion, Long> {
    Optional<FileVersion> findByFileIdAndVersionNo(Long fileId, int versionNo);

    List<FileVersion> findByFileIdOrderByVersionNoAsc(Long fileId);
}
