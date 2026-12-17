package com.accoffice.storage.repository;

import com.accoffice.storage.model.TransferRequest;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface TransferRequestRepository extends JpaRepository<TransferRequest, Long> {
    List<TransferRequest> findTop50ByOrderByCreatedAtDescIdDesc();
}
