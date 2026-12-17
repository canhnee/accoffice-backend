package com.accoffice.signing.repository;

import com.accoffice.signing.model.SigningHistory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SigningHistoryRepository extends JpaRepository<SigningHistory, Long> {
    List<SigningHistory> findTop50ByUserIdOrderByCreatedAtDescIdDesc(Long userId);
    List<SigningHistory> findAllByUserId(Long userId);
    Optional<SigningHistory> findByIdAndUserId(Long id, Long userId);
}
