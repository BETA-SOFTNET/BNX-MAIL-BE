package com.btctech.mailapp.repository;

import com.btctech.mailapp.entity.ReadReceiptResponse;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ReadReceiptResponseRepository extends JpaRepository<ReadReceiptResponse, Long> {
    Optional<ReadReceiptResponse> findByReceiptIdAndRecipientEmailIgnoreCase(String receiptId, String recipientEmail);
    List<ReadReceiptResponse> findByReceiptIdOrderByRespondedAtAsc(String receiptId);
    List<ReadReceiptResponse> findByReceiptIdAndStatusOrderByRespondedAtAsc(String receiptId, String status);
    boolean existsByReceiptIdAndRecipientEmailIgnoreCase(String receiptId, String recipientEmail);
}
