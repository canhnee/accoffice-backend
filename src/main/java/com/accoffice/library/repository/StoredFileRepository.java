package com.accoffice.library.repository;

import com.accoffice.library.model.StoredFile;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface StoredFileRepository extends JpaRepository<StoredFile, Long> {
    List<StoredFile> findBySectionOrderByPrefixPathAscNameAsc(String section);
}
