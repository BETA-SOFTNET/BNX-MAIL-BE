package com.btctech.mailapp.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(
    name = "read_receipt_responses",
    uniqueConstraints = {
        @UniqueConstraint(name = "uk_rr_resp_receipt_recipient", columnNames = {"receipt_id", "recipient_email"})
    },
    indexes = {
        @Index(name = "idx_rrr_receipt_id", columnList = "receipt_id"),
        @Index(name = "idx_rrr_recipient_email", columnList = "recipient_email"),
        @Index(name = "idx_rrr_sender_email", columnList = "sender_email")
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReadReceiptResponse {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "receipt_id", nullable = false, length = 64)
    private String receiptId;

    @Column(name = "message_id", length = 255)
    private String messageId;

    @Column(name = "sender_email", nullable = false, length = 150)
    private String senderEmail;

    @Column(name = "sender_user_id")
    private Long senderUserId;

    @Column(name = "recipient_email", nullable = false, length = 255)
    private String recipientEmail;

    @Column(name = "recipient_user_id")
    private Long recipientUserId;

    @Column(name = "recipient_name", length = 255)
    private String recipientName;

    /**
     * Statuses: READ, DECLINED
     */
    @Column(nullable = false, length = 32)
    private String status;

    @Column(name = "responded_at", nullable = false)
    private LocalDateTime respondedAt;

    @Column(name = "recipient_user_agent", length = 255)
    private String recipientUserAgent;

    @Column(name = "declined_reason", length = 255)
    private String declinedReason;

    @Column(name = "created_at", updatable = false)
    @Builder.Default
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at")
    @Builder.Default
    private LocalDateTime updatedAt = LocalDateTime.now();
}
