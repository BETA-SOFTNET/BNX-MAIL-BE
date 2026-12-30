package com.btctech.mailapp.controller;

import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.EmailDTO;
import com.btctech.mailapp.dto.InboxResponse;
import com.btctech.mailapp.dto.SendMailRequest;
import com.btctech.mailapp.service.MailReceiveService;
import com.btctech.mailapp.service.SessionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/mail")
@RequiredArgsConstructor
public class MailReceiveController {

    private final MailReceiveService mailReceiveService;
    private final SessionService sessionService;
    private final com.btctech.mailapp.service.RecipientSuggestionService recipientSuggestionService;
    private final com.btctech.mailapp.service.MailboxService mailboxService;

    private String resolveEmail(Authentication authentication) {
        if (authentication == null) return null;
        String name = authentication.getName();
        return mailboxService != null ? mailboxService.resolveMailboxEmail(name) : name;
    }

    private boolean isImapAuthenticationError(Throwable e) {
        if (e == null) return false;
        if (e instanceof jakarta.mail.AuthenticationFailedException) return true;
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
        return (msg.contains("authentication failed") || msg.contains("[authenticationfailed]"))
                || (e.getCause() != null && isImapAuthenticationError(e.getCause()));
    }

    private boolean isMailboxSessionError(Throwable e) {
        if (e == null) return false;
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
        return msg.contains("session not found")
                || msg.contains("session expired")
                || msg.contains("session identity mismatch")
                || msg.contains("mailbox_session_unavailable")
                || msg.contains("failed to retrieve session")
                || msg.contains("please login again")
                || (e.getCause() != null && isMailboxSessionError(e.getCause()));
    }

    private boolean isAuthenticationOrSessionError(Throwable e) {
        return isImapAuthenticationError(e) || isMailboxSessionError(e);
    }

    private boolean isImapConnectionLimitError(Throwable e) {
        if (e == null) return false;
        if (e instanceof com.btctech.mailapp.exception.ImapConnectionLimitException) return true;
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
        if (msg.contains("mail_max_userip_connections")
                || msg.contains("maximum number of connections")
                || msg.contains("too many simultaneous connections")
                || msg.contains("too many connections")
                || msg.contains("imap_connection_limit")
                || (msg.contains("[unavailable]") && msg.contains("connection"))) {
            return true;
        }
        return e.getCause() != null && isImapConnectionLimitError(e.getCause());
    }

    private <T> ResponseEntity<ApiResponse<T>> buildMailboxSessionMissingResponse() {
        return ResponseEntity.status(401)
                .body(ApiResponse.error(
                        "Mailbox credentials unavailable for current session. Please re-authenticate.",
                        "MAILBOX_SESSION_MISSING"));
    }

    private <T> ResponseEntity<ApiResponse<T>> buildMailAuthOrServerErrorResponse(
            String endpoint,
            String userEmail,
            String fallbackPrefix,
            Throwable e) {
        if (isImapConnectionLimitError(e)) {
            log.warn("[MAIL DIAGNOSTIC] ✗ 503 IMAP_CONNECTION_LIMIT on {} for {}: {}",
                    endpoint, userEmail, e.getMessage());
            return ResponseEntity.status(503)
                    .body(ApiResponse.error(
                            "Mailbox server is temporarily busy (connection limit reached). Please wait a moment and try again.",
                            "IMAP_CONNECTION_LIMIT"));
        }
        if (isImapAuthenticationError(e)) {
            log.warn("[MAIL DIAGNOSTIC] ✗ 401 MAILBOX_AUTH_FAILED on {}: IMAP authentication failed for {}: {}",
                    endpoint, userEmail, e.getMessage());
            return ResponseEntity.status(401)
                    .body(ApiResponse.error(
                            "Mailbox authentication failed. Please verify mailbox credentials.",
                            "MAILBOX_AUTH_FAILED"));
        }
        if (isMailboxSessionError(e)) {
            log.warn("[MAIL DIAGNOSTIC] ✗ 401 MAILBOX_SESSION_MISSING on {}: Mailbox session unavailable for {}: {}",
                    endpoint, userEmail, e.getMessage());
            return buildMailboxSessionMissingResponse();
        }
        log.error("[MAIL DIAGNOSTIC] ✗ 500 CRITICAL error on {} for {}: {}", endpoint, userEmail, e.getMessage(), e);
        return ResponseEntity.status(500)
                .body(ApiResponse.error(fallbackPrefix + ": " + e.getMessage()));
    }

    /**
     * Get inbox emails
     */
    @GetMapping("/inbox")
    public ResponseEntity<ApiResponse<InboxResponse>> getInbox(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) String category,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("[MAIL DIAGNOSTIC] GET /api/mail/inbox | Auth subject: {} | Resolved mailbox: {}", 
                    authentication != null ? authentication.getName() : "null", email);

            if (mailboxService != null) {
                mailboxService.ensureMailboxProvisioned(email);
            }

            // Get password from session
            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/inbox: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            // Fetch emails
            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getInbox(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            // Filter by category if provided
            if (category != null && !category.isEmpty()) {
                emails = emails.stream()
                        .filter(e -> category.equalsIgnoreCase(e.getCategory()))
                        .toList();
                log.info("Filtered inbox to {} emails for category: {}", emails.size(), category);
            }

            // Extract unread count directly from the opened folder to avoid redundant secondary IMAP connection
            int unreadCount = result.getUnreadCount();

            // Build response
            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(unreadCount)
                    .emails(emails)
                    .build();

            log.info("[MAIL DIAGNOSTIC] ✓ Fetched {} inbox emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Inbox fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/inbox", userEmail, "Failed to fetch inbox", e);
        }
    }

    /**
     * Get unread emails
     */
    @GetMapping("/unread")
    public ResponseEntity<ApiResponse<InboxResponse>> getUnread(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("[MAIL DIAGNOSTIC] GET /api/mail/unread | Auth subject: {} | Resolved mailbox: {}", 
                    authentication != null ? authentication.getName() : "null", email);

            // Get password from session
            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/unread: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            // Fetch emails
            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getUnreadEmails(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            // Build response
            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(totalCount)
                    .emails(emails)
                    .build();

            log.info("[MAIL DIAGNOSTIC] ✓ Fetched {} unread emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Unread emails fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/unread", userEmail, "Failed to fetch unread emails", e);
        }
    }

    @GetMapping("/analytics")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.dto.AnalyticsDTO>> getAnalytics(
            @RequestParam(required = false) String timezone,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {
        try {
            String email = resolveEmail(authentication);
            log.info("Get analytics request from: {} with timezone: {}", email, timezone);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.AnalyticsDTO analytics = mailReceiveService.getAnalytics(email, password, timezone);

            log.info("✓ Fetched analytics for {}", email);
            return ResponseEntity.ok(ApiResponse.success(analytics, "Analytics fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/analytics", userEmail, "Failed to fetch analytics", e);
        }
    }

    /**
     * Get storage quota
     */
    @GetMapping("/storage-quota")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.dto.StorageQuotaDTO>> getStorageQuota(
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {
        try {
            String email = resolveEmail(authentication);
            log.info("Get storage quota request from: {}", email);

            String token = authHeader.substring(7);
            String password = null;
            try {
                password = sessionService.getPasswordFromSession(token);
            } catch (Exception e) {
                log.info("Could not extract password from session (likely OAuth token). Proceeding with doveadm fallback.");
            }

            com.btctech.mailapp.dto.StorageQuotaDTO quota = mailReceiveService.getStorageQuota(email, password);
            return ResponseEntity.ok(ApiResponse.success(quota, "Storage quota fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/storage-quota", userEmail, "Failed to fetch storage quota", e);
        }
    }

    /**
     * Get emails by category (Social, Promotions, Updates, etc.)
     */
    @GetMapping("/category/{category}")
    public ResponseEntity<ApiResponse<InboxResponse>> getEmailsByCategory(
            @PathVariable String category,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {
        
        try {
            String email = resolveEmail(authentication);
            log.info("Fetching emails for category: {} for user: {}", category, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getEmailsByCategory(email, password, category, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0) // Logic for per-category unread count can be added later
                    .emails(emails)
                    .build();

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Category " + category + " fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/category/" + category, userEmail, "Failed to fetch categorized emails", e);
        }
    }

    /**
     * Get all retained mail across Inbox, Sent, Drafts, Archive, and Snoozed
     */
    @GetMapping("/all-mail")
    public ResponseEntity<ApiResponse<InboxResponse>> getAllMail(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get all-mail request from: {}", email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getAllMail(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();
            int unreadCount = result.getUnreadCount();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(unreadCount)
                    .emails(emails)
                    .build();

            return ResponseEntity.ok(
                    ApiResponse.success(response, "All mail fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/all-mail", userEmail, "Failed to fetch all mail", e);
        }
    }

    /**
     * Get sent emails
     */
    @GetMapping("/sent")
    public ResponseEntity<ApiResponse<InboxResponse>> getSent(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("[MAIL DIAGNOSTIC] GET /api/mail/sent | Auth subject: {} | Resolved mailbox: {}", 
                    authentication != null ? authentication.getName() : "null", email);

            if (mailboxService != null) {
                mailboxService.ensureMailboxProvisioned(email);
            }

            // Get password from session
            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/sent: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            // Fetch emails
            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getSent(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            // Build response
            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0) // Sent items don't really have "unread" count in this context
                    .emails(emails)
                    .build();

            log.info("[MAIL DIAGNOSTIC] ✓ Fetched {} sent emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Sent emails fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/sent", userEmail, "Failed to fetch sent emails", e);
        }
    }

    /**
     * Get emails by label
     */
    @GetMapping("/labels/{labelId}")
    public ResponseEntity<ApiResponse<InboxResponse>> getEmailsByLabel(
            @PathVariable Long labelId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get emails for label {} request from: {}", labelId, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getEmailsByLabel(email, password, labelId, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0)
                    .emails(emails)
                    .build();

            log.info("✓ Fetched {} emails for label {} for {}", emails.size(), labelId, email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Emails for label fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/labels/" + labelId, userEmail, "Failed to fetch emails for this label", e);
        }
    }

    /**
     * Get starred emails
     */
    @GetMapping("/starred")
    public ResponseEntity<ApiResponse<InboxResponse>> getStarred(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get starred emails request from: {}", email);

            // Get password from session
            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/starred: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            // Fetch emails
            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getStarred(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            // Build response
            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0)
                    .emails(emails)
                    .build();

            log.info("✓ Fetched {} starred emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Starred emails fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/starred", userEmail, "Failed to fetch starred emails", e);
        }
    }

    /**
     * Toggle starred status
     */
    @PostMapping("/star/{uid}")
    public ResponseEntity<ApiResponse<Void>> toggleStar(
            @PathVariable String uid,
            @RequestParam(defaultValue = "INBOX") String folder,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Toggle star request for {} in folder {} from {}", uid, folder, email);

            // Get password from session
            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.toggleStar(email, password, folder, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Star status toggled successfully"));

        } catch (Throwable e) {
            if (isImapConnectionLimitError(e) || isAuthenticationOrSessionError(e)) {
                String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
                return buildMailAuthOrServerErrorResponse("/api/mail/star/" + uid, userEmail, "Failed to toggle star status", e);
            }
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            log.error("CRITICAL error toggling star status for UID {} in folder {} for {}: {}", uid, folder, userEmail, e.getMessage(), e);
            
            // Temporary verbose error for remote debugging
            String stackTrace = java.util.Arrays.toString(e.getStackTrace());
            String debugMessage = String.format("[%s] %s | Stack: %s", 
                e.getClass().getSimpleName(), 
                e.getMessage(), 
                stackTrace.substring(0, Math.min(stackTrace.length(), 200)));

            return ResponseEntity.status(500)
                    .body(ApiResponse.error("Debug Error: " + debugMessage));
        }
    }

    /**
     * Get important emails
     */
    @GetMapping("/important")
    public ResponseEntity<ApiResponse<InboxResponse>> getImportant(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get important emails request from: {}", email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/important: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getImportant(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();
            int unreadCount = (int) emails.stream().filter(e -> !e.isRead()).count();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(unreadCount)
                    .emails(emails)
                    .build();

            log.info("✓ Fetched {} important emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Important emails fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/important", userEmail, "Failed to fetch important emails", e);
        }
    }

    /**
     * Toggle or set important status
     */
    @PostMapping("/important/{uid}")
    public ResponseEntity<ApiResponse<Boolean>> toggleImportant(
            @PathVariable String uid,
            @RequestParam(defaultValue = "INBOX") String folder,
            @RequestParam(required = false) Boolean isImportant,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Toggle/set important request for {} in folder {} from {}. Requested: {}", uid, folder, email, isImportant);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            boolean updatedStatus = mailReceiveService.toggleImportant(email, password, folder, uid, isImportant);

            return ResponseEntity.ok(
                    ApiResponse.success(updatedStatus, "Important status updated successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/important/" + uid, userEmail, "Failed to update important status", e);
        }
    }

    /**
     * Get trash emails
     */
    @GetMapping("/trash")
    public ResponseEntity<ApiResponse<InboxResponse>> getTrash(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get trash emails request from: {}", email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/trash: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getTrash(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0)
                    .emails(emails)
                    .build();

            log.info("✓ Fetched {} trash emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Trash emails fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/trash", userEmail, "Failed to fetch trash emails", e);
        }
    }

    /**
     * Get spam emails
     */
    @GetMapping("/spam")
    public ResponseEntity<ApiResponse<InboxResponse>> getSpam(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get spam emails request from: {}", email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/spam: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getSpam(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0)
                    .emails(emails)
                    .build();

            log.info("✓ Fetched {} spam emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Spam emails fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/spam", userEmail, "Failed to fetch spam emails", e);
        }
    }

    /**
     * Get snoozed emails
     */
    @GetMapping("/snoozed")
    public ResponseEntity<ApiResponse<InboxResponse>> getSnoozed(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get snoozed emails request from: {}", email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/snoozed: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getSnoozed(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0)
                    .emails(emails)
                    .build();

            log.info("✓ Fetched {} snoozed emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Snoozed emails fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/snoozed", userEmail, "Failed to fetch snoozed emails", e);
        }
    }

    /**
     * Get archived emails
     */
    @GetMapping("/archive")
    public ResponseEntity<ApiResponse<InboxResponse>> getArchive(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get archive emails request from: {}", email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/archive: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getArchive(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0)
                    .emails(emails)
                    .build();

            log.info("✓ Fetched {} archived emails for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Archived emails fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/archive", userEmail, "Failed to fetch archived emails", e);
        }
    }

    /**
     * Get drafts from IMAP server
     */
    @GetMapping("/draft")
    public ResponseEntity<ApiResponse<InboxResponse>> getDrafts(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get drafts request from: {}", email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                log.warn("[MAIL DIAGNOSTIC] ✗ 401 REJECTION on /api/mail/draft: Session password is null for user: {}", email);
                return buildMailboxSessionMissingResponse();
            }

            com.btctech.mailapp.dto.FolderResult result = mailReceiveService.getDrafts(email, password, page, limit);
            List<EmailDTO> emails = result.getEmails() != null ? result.getEmails() : new java.util.ArrayList<>();
            int totalCount = result.getTotalCount();

            InboxResponse response = InboxResponse.builder()
                    .email(email)
                    .totalCount(totalCount)
                    .unreadCount(0)
                    .emails(emails)
                    .build();

            log.info("✓ Fetched {} drafts for {}", emails.size(), email);

            return ResponseEntity.ok(
                    ApiResponse.success(response, "Drafts fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/draft", userEmail, "Failed to fetch drafts", e);
        }
    }

    /**
     * Save draft to IMAP server
     */
    @PostMapping("/draft")
    public ResponseEntity<ApiResponse<EmailDTO>> saveDraft(
            @RequestBody SendMailRequest request,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Save draft request from: {} (existing UID: {})", email, request.getUid());

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            EmailDTO savedDraft = mailReceiveService.saveDraftToIMAP(email, password, request);

            return ResponseEntity.ok(
                    ApiResponse.success(savedDraft, "Draft saved successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/draft", userEmail, "Failed to save draft", e);
        }
    }




    /**
     * Move to trash
     */
    @PostMapping("/trash/{uid}")
    public ResponseEntity<ApiResponse<Void>> moveToTrash(
            @PathVariable String uid,
            @RequestParam(defaultValue = "INBOX") String folder,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Move to trash request for {} in folder {} from {}", uid, folder, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.moveToTrash(email, password, folder, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email moved to trash successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/trash/" + uid, userEmail, "Failed to move email to trash", e);
        }
    }

    /**
     * Clear all spam (move all to trash)
     */
    @PostMapping("/spam/clear")
    public ResponseEntity<ApiResponse<Void>> clearSpam(
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Clear all spam request from {}", email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.clearSpam(email, password);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "All spam moved to trash successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/spam/clear", userEmail, "Failed to clear spam", e);
        }
    }

    /**
     * Mark as spam
     */
    @PostMapping("/spam/{uid}")
    public ResponseEntity<ApiResponse<Void>> markAsSpam(
            @PathVariable String uid,
            @RequestParam(defaultValue = "INBOX") String folder,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Mark as spam request for {} in folder {} from {}", uid, folder, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.markAsSpam(email, password, folder, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email marked as spam successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/spam/" + uid, userEmail, "Failed to mark as spam", e);
        }
    }

    /**
     * Snooze or unsnooze email
     */
    @PostMapping("/snooze/{uid}")
    public ResponseEntity<ApiResponse<Void>> snoozeEmail(
            @PathVariable String uid,
            @RequestParam(required = false) String wakeUpAt,
            @RequestParam(defaultValue = "INBOX") String folder,
            @RequestParam(required = false, defaultValue = "false") boolean unsnooze,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);

            String effectiveWakeUpAt = wakeUpAt;
            String effectiveFolder = folder;
            boolean effectiveUnsnooze = unsnooze;

            if (body != null) {
                if (!effectiveUnsnooze && body.get("unsnooze") instanceof Boolean b) {
                    effectiveUnsnooze = b;
                }
                if ((effectiveWakeUpAt == null || effectiveWakeUpAt.isBlank()) && body.get("wakeUpAt") != null) {
                    effectiveWakeUpAt = String.valueOf(body.get("wakeUpAt"));
                }
                if ("INBOX".equals(effectiveFolder) && body.get("folder") != null) {
                    effectiveFolder = String.valueOf(body.get("folder"));
                }
            }

            log.info("Snooze/Unsnooze request for {} in folder {} (wakeUpAt={}, unsnooze={})",
                    uid, effectiveFolder, effectiveWakeUpAt, effectiveUnsnooze);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            boolean isWakeUpCleared = effectiveWakeUpAt == null
                    || effectiveWakeUpAt.isBlank()
                    || "null".equalsIgnoreCase(effectiveWakeUpAt.trim());

            if (effectiveUnsnooze || isWakeUpCleared) {
                mailReceiveService.unsnoozeEmail(email, password, uid);
                return ResponseEntity.ok(
                        ApiResponse.success(null, "Email unsnoozed successfully"));
            }

            java.time.LocalDateTime wakeTime;
            try {
                if (effectiveWakeUpAt.endsWith("Z")) {
                    wakeTime = java.time.Instant.parse(effectiveWakeUpAt)
                            .atZone(java.time.ZoneOffset.UTC)
                            .toLocalDateTime();
                } else if (effectiveWakeUpAt.contains("+") || (effectiveWakeUpAt.contains("-") && effectiveWakeUpAt.lastIndexOf('-') > effectiveWakeUpAt.indexOf('T'))) {
                    wakeTime = java.time.OffsetDateTime.parse(effectiveWakeUpAt)
                            .withOffsetSameInstant(java.time.ZoneOffset.UTC)
                            .toLocalDateTime();
                } else {
                    wakeTime = java.time.LocalDateTime.parse(effectiveWakeUpAt)
                            .atZone(java.time.ZoneId.systemDefault())
                            .withZoneSameInstant(java.time.ZoneOffset.UTC)
                            .toLocalDateTime();
                }
            } catch (Exception parseEx) {
                log.warn("Failed to parse wakeUpAt with standard format, attempting fallback for: {}", effectiveWakeUpAt, parseEx);
                String clean = effectiveWakeUpAt.replace("Z", "");
                wakeTime = java.time.LocalDateTime.parse(clean)
                        .atZone(java.time.ZoneId.systemDefault())
                        .withZoneSameInstant(java.time.ZoneOffset.UTC)
                        .toLocalDateTime();
            }

            boolean isSnoozedFolder = effectiveFolder != null && effectiveFolder.toUpperCase().contains("SNOOZE");
            if (isSnoozedFolder && !wakeTime.isAfter(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(5))) {
                mailReceiveService.unsnoozeEmail(email, password, uid);
                return ResponseEntity.ok(
                        ApiResponse.success(null, "Email unsnoozed successfully"));
            }

            mailReceiveService.snoozeEmail(email, password, effectiveFolder, uid, wakeTime);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email snoozed successfully"));

        } catch (Exception e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/snooze/" + uid, userEmail, "Failed to snooze email", e);
        }
    }

    /**
     * Move to archive
     */
    @PostMapping("/archive/{uid}")
    public ResponseEntity<ApiResponse<Void>> archiveEmail(
            @PathVariable String uid,
            @RequestParam(defaultValue = "INBOX") String folder,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Archive email request for {} in folder {} from {}", uid, folder, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.archiveEmail(email, password, folder, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email archived successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/archive/" + uid, userEmail, "Failed to archive email", e);
        }
    }

    /**
     * Restore from archive (Unarchive)
     */
    @PostMapping("/unarchive/{uid}")
    public ResponseEntity<ApiResponse<Void>> unarchiveEmail(
            @PathVariable String uid,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Unarchive email request for {} from {}", uid, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.unarchiveEmail(email, password, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email restored to Inbox successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/unarchive/" + uid, userEmail, "Failed to unarchive email", e);
        }
    }



    /**
     * Restore from trash
     */
    @PostMapping("/restore/{uid}")
    public ResponseEntity<ApiResponse<Void>> restoreFromTrash(
            @PathVariable String uid,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Restore from trash request for {} from {}", uid, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.restoreFromTrash(email, password, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email restored successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/restore/" + uid, userEmail, "Failed to restore email", e);
        }
    }

    /**
     * Restore from spam
     */
    @PostMapping("/restore-spam/{uid}")
    public ResponseEntity<ApiResponse<Void>> restoreFromSpam(
            @PathVariable String uid,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Restore from spam request for {} from {}", uid, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.restoreFromSpam(email, password, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email restored from spam successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/restore-spam/" + uid, userEmail, "Failed to restore from spam", e);
        }
    }

    /**
     * Delete permanently
     */
    @DeleteMapping("/permanent/{uid}")
    public ResponseEntity<ApiResponse<Void>> deletePermanently(
            @PathVariable String uid,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Permanent delete request for {} from {}", uid, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.deletePermanently(email, password, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email deleted permanently"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/permanent/" + uid, userEmail, "Failed to delete email permanently", e);
        }
    }

    /**
     * Get single email
     */
    @GetMapping("/email/{uid}")
    public ResponseEntity<ApiResponse<EmailDTO>> getEmail(
            @PathVariable String uid,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Get email {} request from: {}", uid, email);

            // Get password from session
            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            // Fetch email
            EmailDTO emailDTO = mailReceiveService.getEmail(email, password, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(emailDTO, "Email fetched successfully"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/email/" + uid, userEmail, "Failed to fetch email", e);
        }
    }

    /**
     * Mark email as read
     */
    @PostMapping("/read/{uid}")
    public ResponseEntity<ApiResponse<Void>> markAsRead(
            @PathVariable String uid,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Mark as read request for {} from {}", uid, email);

            // Get password from session
            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.markAsRead(email, password, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email marked as read"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/read/" + uid, userEmail, "Failed to mark email as read", e);
        }
    }

    /**
     * Mark email as unread
     */
    @PostMapping("/unread/{uid}")
    public ResponseEntity<ApiResponse<Void>> markAsUnread(
            @PathVariable String uid,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication) {

        try {
            String email = resolveEmail(authentication);
            log.info("Mark as unread request for {} from {}", uid, email);

            String token = authHeader.substring(7);
            String password = sessionService.getPasswordFromSession(token);

            if (password == null) {
                return buildMailboxSessionMissingResponse();
            }

            mailReceiveService.markAsUnread(email, password, uid);

            return ResponseEntity.ok(
                    ApiResponse.success(null, "Email marked as unread"));

        } catch (Throwable e) {
            String userEmail = (authentication != null) ? authentication.getName() : "Unknown User";
            return buildMailAuthOrServerErrorResponse("/api/mail/unread/" + uid, userEmail, "Failed to mark email as unread", e);
        }
    }

    /**
     * Download attachment from a received email
     */
    @GetMapping("/{uid}/attachments/{fileName}")
    public void downloadAttachment(
            @PathVariable String uid,
            @PathVariable String fileName,
            @RequestParam(defaultValue = "INBOX") String folder,
            @RequestHeader("Authorization") String authHeader,
            Authentication authentication,
            jakarta.servlet.http.HttpServletResponse response) {
        
        String email = resolveEmail(authentication);
        String token = authHeader.substring(7);
        String password = sessionService.getPasswordFromSession(token);
        
        log.info("Download attachment request: {} from email: {} (folder: {}) for user: {}", fileName, uid, folder, email);

        if (password == null) {
            log.warn("Unauthorized download attempt (expired session) by {}", email);
            response.setStatus(401);
            return;
        }

        try {
            // Set response headers
            response.setContentType("application/octet-stream");
            response.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
            
            // Stream the attachment
            mailReceiveService.downloadAttachment(
                email, 
                password, 
                folder,
                uid, 
                fileName, 
                response.getOutputStream()
            );
            
            response.flushBuffer();
        } catch (Exception e) {
            log.error("Failed to stream attachment: {}", e.getMessage());
            if (!response.isCommitted()) {
                response.setStatus(isImapConnectionLimitError(e) ? 503 : 500);
            }
        }
    }

    @PostMapping("/unsubscribe")
    public ResponseEntity<ApiResponse<Void>> unsubscribe(
            @RequestParam String senderEmail,
            Authentication authentication) {
        try {
            String userEmail = authentication.getName();
            log.info("Unsubscribe request from: {} for sender: {}", userEmail, senderEmail);
            mailReceiveService.unsubscribeSender(userEmail, senderEmail);
            return ResponseEntity.ok(ApiResponse.success(null, "Successfully unsubscribed from " + senderEmail));
        } catch (Exception e) {
            log.error("Error unsubscribing sender: {}", e.getMessage(), e);
            return ResponseEntity.status(500).body(ApiResponse.error("Failed to unsubscribe: " + e.getMessage()));
        }
    }

    @PostMapping("/subscribe")
    public ResponseEntity<ApiResponse<Void>> subscribe(
            @RequestParam String senderEmail,
            Authentication authentication) {
        try {
            String userEmail = authentication.getName();
            log.info("Subscribe request from: {} for sender: {}", userEmail, senderEmail);
            mailReceiveService.subscribeSender(userEmail, senderEmail);
            return ResponseEntity.ok(ApiResponse.success(null, "Successfully subscribed to " + senderEmail));
        } catch (Exception e) {
            log.error("Error subscribing sender: {}", e.getMessage(), e);
            return ResponseEntity.status(500).body(ApiResponse.error("Failed to subscribe: " + e.getMessage()));
        }
    }

    @GetMapping("/subscriptions")
    public ResponseEntity<ApiResponse<List<String>>> getSubscriptions(
            Authentication authentication) {
        try {
            String userEmail = authentication.getName();
            log.info("Get subscriptions request from: {}", userEmail);
            List<String> blockedSenders = mailReceiveService.getBlockedSenders(userEmail);
            return ResponseEntity.ok(ApiResponse.success(blockedSenders, "Subscriptions fetched successfully"));
        } catch (Exception e) {
            log.error("Error fetching subscriptions: {}", e.getMessage(), e);
            return ResponseEntity.status(500).body(ApiResponse.error("Failed to fetch subscriptions: " + e.getMessage()));
        }
    }

    /**
     * Smart recipient autocomplete endpoint
     * Stage 1: Previously contacted users (Inbox & Sent emails + Casbox)
     * Stage 2: Database lookup ONLY when complete valid email is provided
     */
    @GetMapping({"/recipients/autocomplete", "/autocomplete-recipients"})
    public ResponseEntity<ApiResponse<List<com.btctech.mailapp.dto.RecipientSuggestionDTO>>> autocompleteRecipients(
            @RequestParam(required = false, defaultValue = "") String query,
            @RequestParam(required = false, defaultValue = "10") int limit,
            @RequestParam(required = false, defaultValue = "") String mode,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            Authentication authentication) {
        try {
            String currentUserEmail = authentication != null ? authentication.getName() : "";
            List<com.btctech.mailapp.dto.RecipientSuggestionDTO> suggestions =
                    recipientSuggestionService.searchRecipients(currentUserEmail, authHeader, query, limit, mode);
            return ResponseEntity.ok(ApiResponse.success(suggestions, "Recipient suggestions retrieved successfully"));
        } catch (Exception e) {
            log.error("Error during recipient autocomplete for query '{}': {}", query, e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.success(java.util.Collections.emptyList(), "Failed to fetch recipient suggestions"));
        }
    }

    /**
     * Stage 2: Explicit lookup for a registered database user by exact complete email.
     */
    @GetMapping({"/recipients/lookup-user", "/lookup-user"})
    public ResponseEntity<ApiResponse<com.btctech.mailapp.dto.RecipientSuggestionDTO>> lookupRecipientUser(
            @RequestParam(required = false, defaultValue = "") String email,
            Authentication authentication) {
        try {
            String currentUserEmail = authentication != null ? authentication.getName() : "";
            java.util.Optional<com.btctech.mailapp.dto.RecipientSuggestionDTO> userOpt =
                    recipientSuggestionService.lookupRegisteredUser(email, currentUserEmail);
            return ResponseEntity.ok(ApiResponse.success(userOpt.orElse(null), "Recipient user lookup completed"));
        } catch (Exception e) {
            log.error("Error during recipient user lookup for email '{}': {}", email, e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.success(null, "Failed to lookup recipient user"));
        }
    }
}