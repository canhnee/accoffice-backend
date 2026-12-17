package com.accoffice.storage.repository;

import com.accoffice.storage.model.TransferItem;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface TransferItemRepository extends JpaRepository<TransferItem, Long> {
    List<TransferItem> findByTransferIdOrderByIdAsc(Long transferId);
}
