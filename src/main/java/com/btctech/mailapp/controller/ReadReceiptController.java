package com.btctech.mailapp.controller;

import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.entity.ReadReceipt;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.service.MailboxService;
import com.btctech.mailapp.service.ReadReceiptService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Optional;

@Slf4j
@RestController
@RequestMapping("/api/mail/read-receipt")
@RequiredArgsConstructor
public class ReadReceiptController {

    private final ReadReceiptService readReceiptService;
    private final MailboxService mailboxService;

    @Data
    public static class ReceiptResponseRequest {
        private String action; // ACCEPT or DECLINE
        private String reason;
    }

    @Data
    public static class ReceiptStatusUpdateRequest {
        private String status; // UNSUPPORTED or FAILED
        private String reason;
    }

    /**
     * Recipient responds to Read Receipt request (ACCEPT or DECLINE).
     * Atomic transition from PENDING -> READ or DECLINED.
     * Prevents duplicate receipt submissions.
     */
    @PostMapping("/{receiptId}/respond")
    public ResponseEntity<ApiResponse<ReadReceipt>> respondToReceipt(
            @PathVariable String receiptId,
            @RequestBody(required = false) ReceiptResponseRequest request,
            @RequestHeader(value = "User-Agent", required = false) String userAgent,
            Authentication authentication) {

        if (authentication == null || !authentication.isAuthenticated() || authentication.getName() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error("Authentication required to respond to read receipt"));
        }

        String responderEmail = mailboxService.resolveMailboxEmail(authentication.getName());
        String action = request != null && request.getAction() != null ? request.getAction() : "ACCEPT";
        String reason = request != null ? request.getReason() : null;

        log.info("Read receipt response received for receiptId: {}, action: {}, auth: {}, resolvedResponder: {}",
                receiptId, action, authentication.getName(), responderEmail);

        try {
            ReadReceipt receipt = readReceiptService.respondToReceipt(receiptId, responderEmail, action, userAgent, reason);
            String msg = "READ".equalsIgnoreCase(receipt.getStatus())
                    ? "Read receipt sent successfully"
                    : "Read receipt request declined";
            return ResponseEntity.ok(ApiResponse.success(receipt, msg));
        } catch (MailException ex) {
            log.warn("Read receipt response failed for {}: {}", responderEmail, ex.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ApiResponse.error(ex.getMessage()));
        }
    }

    /**
     * Updates receipt status to UNSUPPORTED or FAILED.
     */
    @PostMapping("/{receiptId}/status")
    public ResponseEntity<ApiResponse<ReadReceipt>> updateStatus(
            @PathVariable String receiptId,
            @RequestBody ReceiptStatusUpdateRequest request) {

        String status = request != null && request.getStatus() != null ? request.getStatus() : "FAILED";
        String reason = request != null ? request.getReason() : null;

        try {
            ReadReceipt receipt = readReceiptService.updateReceiptStatus(receiptId, status, reason);
            return ResponseEntity.ok(ApiResponse.success(receipt, "Status updated to " + receipt.getStatus()));
        } catch (MailException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ApiResponse.error(ex.getMessage()));
        }
    }

    /**
     * Sender inspects Read Receipt record.
     * Protected: strictly for eligible Business Accounts owning this receipt.
     */
    @GetMapping("/{receiptId}")
    public ResponseEntity<ApiResponse<ReadReceipt>> getReceiptStatus(
            @PathVariable String receiptId,
            Authentication authentication) {

        if (authentication == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error("Unauthorized"));
        }

        String userEmail = mailboxService.resolveMailboxEmail(authentication.getName());
        if (!readReceiptService.isBusinessAccount(userEmail)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("Read receipt feature is only available to Business Accounts"));
        }

        try {
            ReadReceipt receipt = readReceiptService.getReceiptForSender(receiptId, userEmail);
            return ResponseEntity.ok(ApiResponse.success(receipt, "Read receipt status retrieved"));
        } catch (MailException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error(ex.getMessage()));
        }
    }

    /**
     * Sender queries Read Receipt status by sendId, messageId, or sentUid.
     * Available ONLY to Business Accounts.
     */
    @GetMapping("/status")
    public ResponseEntity<ApiResponse<ReadReceipt>> queryReceiptStatus(
            @RequestParam(required = false) String sendId,
            @RequestParam(required = false) String messageId,
            @RequestParam(required = false) String receiptId,
            Authentication authentication) {

        if (authentication == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error("Unauthorized"));
        }

        String userEmail = mailboxService.resolveMailboxEmail(authentication.getName());
        if (!readReceiptService.isBusinessAccount(userEmail)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("Read receipt feature is only available to Business Accounts"));
        }

        Optional<ReadReceipt> receiptOpt = readReceiptService.findReceiptForSender(userEmail, receiptId, sendId, messageId);

        if (receiptOpt.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(null, "No read receipt found"));
        }

        ReadReceipt receipt = receiptOpt.get();
        return ResponseEntity.ok(ApiResponse.success(receipt, "Read receipt status retrieved"));
    }
}
