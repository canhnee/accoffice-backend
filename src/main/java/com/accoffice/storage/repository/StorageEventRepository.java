package com.accoffice.storage.repository;

import com.accoffice.storage.model.StorageEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface StorageEventRepository extends JpaRepository<StorageEvent, Long> {
    List<StorageEvent> findTop100ByOrderByCreatedAtDescIdDesc();

    List<StorageEvent> findTop50ByFileIdOrderByCreatedAtDescIdDesc(Long fileId);
}
