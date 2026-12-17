package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.service.UserService;
import com.btctech.mailapp.service.VerificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/verification")
@RequiredArgsConstructor
public class VerificationController {

    private final VerificationService verificationService;
    private final UserService userService;
    private final JwtUtil jwtUtil;

    @PostMapping("/initiate/{emailId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initiate(
            @PathVariable Long emailId,
            @RequestHeader("Authorization") String authHeader) {

        try {
            String token = authHeader.substring(7);
            String email = jwtUtil.extractEmail(token);
            User user = userService.getUserByEmail(email);

            if (user == null) {
                return ResponseEntity.status(401).body(ApiResponse.error("User not found from token"));
            }

            String redirectUrl = verificationService.initiateVerification(user.getId(), emailId);

            Map<String, Object> data = new HashMap<>();
            data.put("redirectUrl", redirectUrl);

            return ResponseEntity.ok(ApiResponse.success(data, "Verification initiated"));
        } catch (Exception e) {
            log.error("Failed to initiate verification: {}", e.getMessage(), e);
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/status/{referenceId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> checkStatus(
            @PathVariable String referenceId) {

        try {
            String status = verificationService.checkAndFinalizeVerification(referenceId);

            Map<String, Object> data = new HashMap<>();
            data.put("status", status);

            return ResponseEntity.ok(ApiResponse.success(data, "Status retrieved"));
        } catch (Exception e) {
            log.error("Failed to check status: {}", e.getMessage(), e);
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    private User resolveAuthenticatedUser(String authHeader, String endpointPath) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        try {
            String token = authHeader.substring(7).trim();
            if (token.isEmpty()) {
                return null;
            }
            String email = jwtUtil.extractEmail(token);
            Long userId = jwtUtil.extractUserId(token);
            return userId != null
                    ? userService.resolveUserFromClaims(userId, email)
                    : userService.getUserByEmail(email);
        } catch (Exception ex) {
            log.warn("Invalid JWT on {}: {}", endpointPath, ex.getClass().getSimpleName());
            return null;
        }
    }

    @PostMapping("/verify-pan/{emailId}")
    public ResponseEntity<ApiResponse<String>> verifyPanAndPromote(
            @PathVariable Long emailId,
            @RequestBody(required = false) com.btctech.mailapp.dto.cashfree.CashfreePanRequest panRequest,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        User user = resolveAuthenticatedUser(authHeader, "/api/verification/verify-pan/" + emailId);
        if (user == null) {
            return ResponseEntity.status(401)
                    .body(ApiResponse.error("Unable to verify your session. Please try again."));
        }

        if (panRequest == null || panRequest.getPan() == null || panRequest.getPan().trim().isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.error(com.btctech.mailapp.service.CashfreeService.MSG_INVALID_PAN, "INVALID_PAN"));
        }

        try {
            boolean success = verificationService.verifyPanAndFinalize(
                    user.getId(), emailId, panRequest.getPan(), panRequest.getName(), panRequest.getGstin());

            if (success) {
                return ResponseEntity.ok(ApiResponse.success("Success", "PAN verified successfully. Email is now primary."));
            } else {
                return ResponseEntity.badRequest().body(ApiResponse.error("PAN Verification failed or invalid details."));
            }
        } catch (com.btctech.mailapp.exception.GstVerificationException ex) {
            log.warn("PAN/GST verification rejected (emailId={}, status={}, code={}): {}",
                    emailId, ex.getStatus().value(), ex.getErrorCode(), ex.getMessage());
            return ResponseEntity.status(ex.getStatus())
                    .body(ApiResponse.error(ex.getMessage(), ex.getErrorCode()));
        } catch (com.btctech.mailapp.exception.MailException ex) {
            log.warn("PAN verification mailbox check failed (emailId={}): {}", emailId, ex.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error(ex.getMessage()));
        } catch (Exception e) {
            log.error("Failed to verify PAN (emailId={}): {}", emailId, e.getMessage());
            return ResponseEntity.status(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(
                            com.btctech.mailapp.service.CashfreeService.MSG_PAN_GST_UNAVAILABLE,
                            "VERIFICATION_SERVICE_UNAVAILABLE"));
        }
    }

    @PostMapping("/verify-gst/{emailId}")
    public ResponseEntity<ApiResponse<String>> verifyGstAndPromote(
            @PathVariable Long emailId,
            @RequestBody(required = false) Map<String, String> request,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return ResponseEntity.status(401)
                    .body(ApiResponse.error("Unable to verify your session. Please try again."));
        }

        User user;
        try {
            String token = authHeader.substring(7).trim();
            String email = jwtUtil.extractEmail(token);
            Long userId = jwtUtil.extractUserId(token);
            user = userId != null
                    ? userService.resolveUserFromClaims(userId, email)
                    : userService.getUserByEmail(email);
        } catch (Exception ex) {
            log.warn("Invalid JWT on /api/verification/verify-gst/{}: {}", emailId, ex.getClass().getSimpleName());
            return ResponseEntity.status(401)
                    .body(ApiResponse.error("Unable to verify your session. Please try again."));
        }

        if (user == null) {
            return ResponseEntity.status(401)
                    .body(ApiResponse.error("Unable to verify your session. Please try again."));
        }

        String gstin = request != null ? request.get("gstin") : null;
        if (gstin == null || gstin.trim().isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.error(com.btctech.mailapp.service.MastersIndiaGstService.MSG_INVALID_GSTIN, "INVALID_GSTIN"));
        }

        try {
            boolean success = verificationService.verifyGstAndFinalize(user.getId(), emailId, gstin);

            if (success) {
                return ResponseEntity.ok(ApiResponse.success("Success", "GSTIN verified successfully. Email is now primary."));
            } else {
                return ResponseEntity.badRequest()
                        .body(ApiResponse.error(com.btctech.mailapp.service.MastersIndiaGstService.MSG_INVALID_GSTIN, "INVALID_GSTIN"));
            }
        } catch (com.btctech.mailapp.exception.GstVerificationException ex) {
            log.warn("GSTIN verification rejected (emailId={}, status={}, code={}): {}",
                    emailId, ex.getStatus().value(), ex.getErrorCode(), ex.getMessage());
            return ResponseEntity.status(ex.getStatus())
                    .body(ApiResponse.error(ex.getMessage(), ex.getErrorCode()));
        } catch (com.btctech.mailapp.exception.MailException ex) {
            log.warn("GSTIN verification mailbox check failed (emailId={}): {}", emailId, ex.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error(ex.getMessage()));
        } catch (Exception e) {
            log.error("Unexpected error during GSTIN verification for emailId {}: {}", emailId, e.getClass().getSimpleName());
            return ResponseEntity.status(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(
                            com.btctech.mailapp.service.MastersIndiaGstService.MSG_SERVICE_UNAVAILABLE,
                            "GST_VERIFICATION_ERROR"));
        }
    }

    /**
     * Webhook for Cashfree
     * Note: In a real app, you should verify the signature of the webhook.
     */
    @PostMapping("/webhook")
    public ResponseEntity<String> handleWebhook(@RequestBody Map<String, Object> payload) {
        log.info("Received Cashfree webhook: {}", payload);
        
        try {
            // Logic to process webhook can be added here
            // For now, we rely on the frontend redirect check as it's simpler for integration testing
            return ResponseEntity.ok("OK");
        } catch (Exception e) {
            log.error("Webhook processing failed: {}", e.getMessage());
            return ResponseEntity.internalServerError().body("FAILED");
        }
    }
    @GetMapping("/fetch-gstins")
    public ResponseEntity<ApiResponse<java.util.List<com.btctech.mailapp.dto.cashfree.GstinData>>> fetchGstins(
            @RequestParam(required = false) String pan,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        User user = resolveAuthenticatedUser(authHeader, "/api/verification/fetch-gstins");
        if (user == null) {
            return ResponseEntity.status(401)
                    .body(ApiResponse.error("Unable to verify your session. Please try again."));
        }

        try {
            java.util.List<com.btctech.mailapp.dto.cashfree.GstinData> activeGstins = verificationService.fetchActiveGstins(pan);
            return ResponseEntity.ok(ApiResponse.success(activeGstins, "Success"));
        } catch (com.btctech.mailapp.exception.GstVerificationException ex) {
            log.warn("Fetch GSTINs by PAN failed (status={}, code={}): {}",
                    ex.getStatus().value(), ex.getErrorCode(), ex.getMessage());
            return ResponseEntity.status(ex.getStatus())
                    .body(ApiResponse.error(ex.getMessage(), ex.getErrorCode()));
        } catch (Exception e) {
            log.error("Unexpected error fetching GSTINs by PAN: {}", e.getClass().getSimpleName());
            return ResponseEntity.status(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(
                            com.btctech.mailapp.service.CashfreeService.MSG_PAN_GST_UNAVAILABLE,
                            "VERIFICATION_SERVICE_UNAVAILABLE"));
        }
    }
}
