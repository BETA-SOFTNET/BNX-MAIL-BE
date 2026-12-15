package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.DraftRequest;
import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.MailDraft;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.entity.UserSession;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.UserSessionRepository;
import com.btctech.mailapp.service.MailDraftService;
import com.btctech.mailapp.service.MailboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Slf4j
@RestController
@RequestMapping("/api/mail/drafts")
@RequiredArgsConstructor
public class MailDraftController {

    private final MailDraftService draftService;
    private final UserSessionRepository sessionRepository;

    @Autowired(required = false)
    private JwtUtil jwtUtil;

    @Autowired(required = false)
    private MailboxService mailboxService;

    @Autowired(required = false)
    private MailAccountRepository mailAccountRepository;

    @Autowired(required = false)
    private UserRepository userRepository;

    /**
     * Helper to get authorized session context from JWT.
     * Supports persisted UserSession rows as well as refreshed/SSO JWTs backed by an active MailAccount.
     */
    private UserSession getAuthorizedSession(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new MailException("Missing or invalid Authorization header");
        }
        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            throw new MailException("Missing or invalid Authorization header");
        }

        Long jwtUserId = jwtUtil != null ? jwtUtil.extractUserId(token) : null;
        Optional<UserSession> existingOpt = sessionRepository.findByJwtToken(token);
        if (existingOpt.isPresent()) {
            UserSession existing = existingOpt.get();
            boolean userMatches = jwtUserId == null || jwtUserId.equals(existing.getUserId());
            boolean notExpired = existing.getExpiresAt() == null || existing.getExpiresAt().isAfter(LocalDateTime.now());
            if (userMatches && notExpired && existing.getMailAccountId() != null) {
                return existing;
            }
        }

        String tokenEmail = null;
        if (jwtUtil != null) {
            try {
                tokenEmail = jwtUtil.extractEmail(token);
            } catch (Exception e) {
                throw new MailException("Session not found or expired");
            }
        }

        if (tokenEmail != null && !tokenEmail.trim().isEmpty()) {
            String resolvedEmail = mailboxService != null
                    ? mailboxService.resolveMailboxEmail(tokenEmail)
                    : tokenEmail.trim().toLowerCase();

            MailAccount acc = null;
            if (mailAccountRepository != null && resolvedEmail != null) {
                acc = mailAccountRepository.findByEmail(resolvedEmail).orElse(null);
                if (acc == null) {
                    List<MailAccount> matches = mailAccountRepository.findAllByEmailIgnoreCase(resolvedEmail);
                    if (matches != null && !matches.isEmpty()) {
                        acc = matches.stream()
                                .filter(m -> m != null && !Boolean.FALSE.equals(m.getActive()))
                                .findFirst()
                                .orElse(matches.get(0));
                    }
                }
            }
            if (acc == null && mailAccountRepository != null && jwtUserId != null) {
                List<MailAccount> userBoxes = mailAccountRepository.findByUserId(jwtUserId);
                if (userBoxes != null && !userBoxes.isEmpty()) {
                    acc = userBoxes.stream()
                            .filter(a -> a != null && !Boolean.FALSE.equals(a.getActive()) && Boolean.TRUE.equals(a.getIsPrimary()))
                            .findFirst()
                            .orElse(userBoxes.get(0));
                }
            }

            if (acc != null && (jwtUserId == null || jwtUserId.equals(acc.getUserId()))) {
                Long resolvedUserId = acc.getUserId();
                if (resolvedUserId == null && userRepository != null && acc.getEmail() != null) {
                    resolvedUserId = userRepository.findByEmail(acc.getEmail())
                            .map(User::getId)
                            .orElse(jwtUserId);
                }
                UserSession fallback = new UserSession();
                fallback.setId(existingOpt.map(UserSession::getId).orElse(null));
                fallback.setJwtToken(token);
                fallback.setMailAccountId(acc.getId());
                fallback.setUserId(resolvedUserId != null ? resolvedUserId : jwtUserId);
                return fallback;
            }
        }

        throw new MailException("Session not found or expired");
    }

    /**
     * Save or update draft (Idempotent Autosave)
     */
    @PostMapping
    public ResponseEntity<ApiResponse<MailDraft>> saveDraft(
            @RequestHeader("Authorization") String authHeader,
            @RequestBody DraftRequest request) {
        
        UserSession session = getAuthorizedSession(authHeader);
        
        log.info("Save/Autosave draft request for session: {}", session.getId());
        
        // Security: Override DTO context with Session data to prevent spoofing
        request.setMailAccountId(session.getMailAccountId());
        request.setUserId(session.getUserId());
        
        MailDraft savedDraft = draftService.saveOrUpdateDraft(request);
        return ResponseEntity.ok(ApiResponse.success(savedDraft, "Draft saved successfully"));
    }

    /**
     * Get draft for editing (Secure + UX Open update)
     */
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<MailDraft>> getDraft(
            @RequestHeader("Authorization") String authHeader,
            @PathVariable Long id) {
        
        UserSession session = getAuthorizedSession(authHeader);
        log.info("Opening draft {} for account: {}", id, session.getMailAccountId());
        
        MailDraft draft = draftService.getDraftForEditing(id, session.getMailAccountId(), session.getUserId());
        return ResponseEntity.ok(ApiResponse.success(draft, "Draft retrieved successfully"));
    }

    /**
     * List drafts for the authenticated account
     */
    @GetMapping
    public ResponseEntity<ApiResponse<List<MailDraft>>> listDrafts(
            @RequestHeader("Authorization") String authHeader) {
        
        UserSession session = getAuthorizedSession(authHeader);
        log.info("Listing drafts for account: {}", session.getMailAccountId());
        
        List<MailDraft> drafts = draftService.getAccountDrafts(session.getMailAccountId());
        return ResponseEntity.ok(ApiResponse.success(drafts, "Drafts retrieved successfully"));
    }

    /**
     * Secure Delete a draft
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteDraft(
            @RequestHeader("Authorization") String authHeader,
            @PathVariable Long id) {
        
        UserSession session = getAuthorizedSession(authHeader);
        log.info("Delete draft: {} for account: {}", id, session.getMailAccountId());
        
        draftService.deleteDraft(id, session.getMailAccountId());
        return ResponseEntity.ok(ApiResponse.success(null, "Draft deleted successfully"));
    }

    /**
     * Upload attachment to draft
     */
    @PostMapping("/{id}/attachments")
    public ResponseEntity<ApiResponse<AttachmentInfo>> uploadAttachment(
            @RequestHeader("Authorization") String authHeader,
            @PathVariable Long id,
            @RequestParam("file") MultipartFile file) {
        
        UserSession session = getAuthorizedSession(authHeader);
        log.info("Uploading attachment to draft: {} for account: {} (file='{}', type='{}', size={} bytes)",
                id, session.getMailAccountId(),
                file != null ? file.getOriginalFilename() : null,
                file != null ? file.getContentType() : null,
                file != null ? file.getSize() : -1L);
        
        AttachmentInfo info = draftService.addAttachment(id, session.getMailAccountId(), session.getUserId(), file);
        return ResponseEntity.ok(ApiResponse.success(info, "Attachment uploaded successfully"));
    }

    /**
     * Remove attachment from draft
     */
    @DeleteMapping("/{id}/attachments/{fileName}")
    public ResponseEntity<ApiResponse<Void>> removeAttachment(
            @RequestHeader("Authorization") String authHeader,
            @PathVariable Long id,
            @PathVariable String fileName) {
        
        UserSession session = getAuthorizedSession(authHeader);
        log.info("Removing attachment {} from draft: {} for account: {}", fileName, id, session.getMailAccountId());
        
        draftService.removeAttachment(id, session.getMailAccountId(), session.getUserId(), fileName);
        return ResponseEntity.ok(ApiResponse.success(null, "Attachment removed successfully"));
    }

    /**
     * Secure Send a draft
     */
    @PostMapping("/{id}/send")
    public ResponseEntity<ApiResponse<Void>> sendDraft(
            @RequestHeader("Authorization") String authHeader,
            @PathVariable Long id) {
        
        UserSession session = getAuthorizedSession(authHeader);
        log.info("Send draft request: {} for account: {}", id, session.getMailAccountId());
        
        draftService.sendDraft(id, session.getMailAccountId(), session.getUserId());
        return ResponseEntity.ok(ApiResponse.success(null, "Draft sent and deleted successfully"));
    }
}
