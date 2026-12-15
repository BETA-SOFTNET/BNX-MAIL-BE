package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.DraftRequest;
import com.btctech.mailapp.dto.SendMailRequest;
import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.MailDraft;
import com.btctech.mailapp.entity.CollaboratorPermission;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.MailDraftRepository;
import com.btctech.mailapp.repository.PendingEmailRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class MailDraftService {

    private final MailDraftRepository draftRepository;
    private final MailAccountRepository mailAccountRepository;
    private final MailSendService mailSendService;
    private final FileStorageService fileStorageService;
    private final AttachmentSecurityService attachmentSecurityService;
    private final ImagePreviewService imagePreviewService;
    private final DraftCollaborationService collaborationService;
    private final ObjectMapper objectMapper;
    private final SessionService sessionService;

    @Autowired(required = false)
    private PendingEmailRepository pendingEmailRepository;

    private final ConcurrentHashMap<Long, Object> draftMutationLocks = new ConcurrentHashMap<>();

    private Object getDraftLock(Long draftId) {
        return draftMutationLocks.computeIfAbsent(draftId, k -> new Object());
    }

    /**
     * Upload attachment to draft
     */
    @Transactional
    public AttachmentInfo addAttachment(Long draftId, Long mailAccountId, Long userId, MultipartFile file) {
        synchronized (getDraftLock(draftId)) {
            MailDraft draft = draftRepository.findById(draftId)
                    .orElseThrow(() -> new MailException("Draft not found"));

            // Collaborative Security: Owner OR Collaborator with EDIT permission
            boolean isOwner = Objects.equals(draft.getMailAccountId(), mailAccountId);
            boolean hasEditAccess = collaborationService.hasPermission(draftId, userId, CollaboratorPermission.EDIT);

            if (!isOwner && !hasEditAccess) {
                log.warn("Unauthorized ATTACHMENT attempt on Draft {} by User {}", draftId, userId);
                throw new MailException("You do not have permission to modify this draft");
            }

            // 1. Validate file type/size and storage quota before writing to disk
            attachmentSecurityService.validateSupportedAttachment(file);
            attachmentSecurityService.validateQuota(mailAccountId, file.getSize());

            String safeDisplayName = fileStorageService.extractSafeDisplayFileName(file.getOriginalFilename());

            // 2. Save original file cleanly to disk before security scan or optional preview generation
            String filePath = fileStorageService.saveFile(draftId, file);
            String thumbnailPath = null;

            try {
                // 3. Scan stored file from disk so the upload stream is never double-consumed
                attachmentSecurityService.validateSavedFile(java.nio.file.Paths.get(filePath), safeDisplayName, file.getSize());

                // 4. Generate optional image thumbnail (non-fatal if preview generation fails)
                if (imagePreviewService.isSupportedImage(safeDisplayName)) {
                    try {
                        thumbnailPath = imagePreviewService.generateThumbnail(draftId, filePath, safeDisplayName);
                    } catch (Throwable thumbEx) {
                        log.warn("Optional thumbnail preview failed for draft {} ({}): {}", draftId, safeDisplayName, thumbEx.getMessage());
                        thumbnailPath = null;
                    }
                }

                // 5. Update Database (Atomic Storage Increase & JSON Manifest)
                mailAccountRepository.updateStorageUsed(mailAccountId, file.getSize());

                AttachmentInfo info = new AttachmentInfo(
                        safeDisplayName,
                        filePath,
                        thumbnailPath,
                        file.getSize()
                );

                // Reload latest draft inside per-draft lock to avoid lost updates under parallel uploads
                MailDraft latestDraft = draftRepository.findById(draftId).orElse(draft);
                List<AttachmentInfo> attachments = getAttachmentsList(latestDraft.getAttachmentsJson());
                attachments.add(info);
                latestDraft.setAttachmentsJson(objectMapper.writeValueAsString(attachments));
                draftRepository.save(latestDraft);

                return info;
            } catch (RuntimeException ex) {
                fileStorageService.deleteFile(filePath);
                imagePreviewService.deleteThumbnailFile(fileStorageService.getUploadDir(), draftId, thumbnailPath);
                throw ex;
            } catch (Exception e) {
                fileStorageService.deleteFile(filePath);
                imagePreviewService.deleteThumbnailFile(fileStorageService.getUploadDir(), draftId, thumbnailPath);
                log.error("Failed to update draft {} attachments JSON for {}: {}", draftId, safeDisplayName, e.getMessage(), e);
                throw new MailException("Failed to update attachment metadata");
            }
        }
    }

    /**
     * Remove attachment from draft
     */
    @Transactional
    public void removeAttachment(Long draftId, Long mailAccountId, Long userId, String fileName) {
        synchronized (getDraftLock(draftId)) {
            MailDraft draft = draftRepository.findById(draftId)
                    .orElseThrow(() -> new MailException("Draft not found"));

            // Collaborative Security: Owner OR Collaborator with EDIT permission
            boolean isOwner = Objects.equals(draft.getMailAccountId(), mailAccountId);
            boolean hasEditAccess = collaborationService.hasPermission(draftId, userId, CollaboratorPermission.EDIT);

            if (!isOwner && !hasEditAccess) {
                log.warn("Unauthorized ATTACHMENT REMOVAL attempt on Draft {} by User {}", draftId, userId);
                throw new MailException("You do not have permission to modify this draft");
            }

            try {
                List<AttachmentInfo> attachments = getAttachmentsList(draft.getAttachmentsJson());
                Optional<AttachmentInfo> toRemove = attachments.stream()
                        .filter(a -> a.getFileName().equals(fileName))
                        .findFirst();

                if (toRemove.isPresent()) {
                    fileStorageService.deleteFile(toRemove.get().getFilePath());
                    imagePreviewService.deleteThumbnailFile(fileStorageService.getUploadDir(), draftId, toRemove.get().getThumbnailPath());
                    attachments.remove(toRemove.get());
                    draft.setAttachmentsJson(objectMapper.writeValueAsString(attachments));
                    draftRepository.save(draft);

                    // Reclaim Storage Space
                    mailAccountRepository.updateStorageUsed(mailAccountId, -toRemove.get().getSize());
                }
            } catch (Exception e) {
                log.error("Failed to remove attachment: {}", e.getMessage());
                throw new MailException("Failed to remove attachment");
            }
        }
    }

    /**
     * Helper to deserialize attachments
     */
    private List<AttachmentInfo> getAttachmentsList(String json) throws Exception {
        if (json == null || json.isEmpty()) {
            return new ArrayList<>();
        }
        return objectMapper.readValue(json, new TypeReference<List<AttachmentInfo>>() {});
    }

    /**
     * Save or update a draft (Idempotent Autosave)
     */
    @Transactional
    public MailDraft saveOrUpdateDraft(DraftRequest request) {
        if (request.getId() != null) {
            synchronized (getDraftLock(request.getId())) {
                return saveOrUpdateDraftInternal(request);
            }
        }
        return saveOrUpdateDraftInternal(request);
    }

    private MailDraft saveOrUpdateDraftInternal(DraftRequest request) {
        MailDraft draft;
        
        if (request.getId() != null) {
            // 1. Initial lookup
            draft = draftRepository.findById(request.getId())
                    .orElseThrow(() -> new MailException("Draft not found"));

            // 2. Collaborative Security: Owner OR Collaborator with EDIT permission
            boolean isOwner = Objects.equals(draft.getMailAccountId(), request.getMailAccountId());
            boolean hasEditAccess = collaborationService.hasPermission(request.getId(), request.getUserId(), CollaboratorPermission.EDIT);

            if (!isOwner && !hasEditAccess) {
                log.warn("Unauthorized EDIT attempt on Draft {} by User {}", request.getId(), request.getUserId());
                throw new MailException("You do not have permission to edit this draft");
            }
        } else {
            draft = new MailDraft();
            draft.setMailAccountId(request.getMailAccountId());
        }

        draft.setTo(request.getTo());
        draft.setCc(request.getCc());
        draft.setBcc(request.getBcc());
        draft.setSubject(request.getSubject());
        draft.setBody(request.getBody());
        draft.setIsHtml(request.getIsHtml());

        draft = draftRepository.save(draft);
        log.info("✓ Draft saved successfully. ID: {}, accountId: {}", draft.getId(), draft.getMailAccountId());
        
        return draft;
    }

    /**
     * Get a draft for editing (Triggers UX LastOpened update)
     */
    @Transactional
    public MailDraft getDraftForEditing(Long id, Long mailAccountId, Long userId) {
        MailDraft draft = draftRepository.findById(id)
                .orElseThrow(() -> new MailException("Draft not found"));

        // Collaborative Security: Owner OR Collaborator with VIEW permission
        boolean isOwner = Objects.equals(draft.getMailAccountId(), mailAccountId);
        boolean hasViewAccess = collaborationService.hasPermission(id, userId, CollaboratorPermission.VIEW);

        if (!isOwner && !hasViewAccess) {
             log.warn("Unauthorized VIEW attempt on Draft {} by User {}", id, userId);
             throw new MailException("Draft not found"); // Stealth 404
        }
        
        draft.setLastOpenedAt(LocalDateTime.now());
        return draftRepository.save(draft);
    }

    /**
     * Get all drafts for a mail account
     */
    public List<MailDraft> getAccountDrafts(Long mailAccountId) {
        return draftRepository.findByMailAccountIdOrderByUpdatedAtDesc(mailAccountId);
    }

    /**
     * Secure delete a draft
     */
    @Transactional
    public void deleteDraft(Long id, Long mailAccountId) {
        MailDraft draft = draftRepository.findById(id)
                .orElseThrow(() -> new MailException("Draft not found"));

        if (!Objects.equals(draft.getMailAccountId(), mailAccountId)) {
            log.warn("Unauthorized DELETE attempt on Draft {} by Non-Owner account {}", id, mailAccountId);
            throw new MailException("Only the draft owner can delete this draft");
        }
        
        // 1. Calculate reclamation size
        try {
            List<AttachmentInfo> attachments = getAttachmentsList(draft.getAttachmentsJson());
            long totalSize = attachments.stream().mapToLong(AttachmentInfo::getSize).sum();
            if (totalSize > 0) {
                mailAccountRepository.updateStorageUsed(mailAccountId, -totalSize);
            }
        } catch (Exception e) {
            log.warn("Failed to calculate storage reclamation for draft {}: {}", id, e.getMessage());
        }

        // 2. Keep uploaded files on disk if an Undo Send delivery is still pending/sending for this draft
        boolean hasActivePendingDelivery = pendingEmailRepository != null
                && pendingEmailRepository.existsByDraftIdAndStatusIn(id, List.of("PENDING_UNDO", "SENDING"));
        if (!hasActivePendingDelivery) {
            fileStorageService.deleteDraftDirectory(id);
        } else {
            log.info("Deferring attachment directory deletion for draft {} while pending delivery is in progress", id);
        }
        
        // 3. Delete DB record
        draftRepository.delete(draft);
        draftMutationLocks.remove(id);
    }

    /**
     * Send a draft
     */
    @Transactional
    public void sendDraft(Long id, Long mailAccountId, Long userId) {
        // 1. Initial lookup
        MailDraft draft = draftRepository.findById(id)
                .orElseThrow(() -> new MailException("Draft not found"));

        // 2. Collaborative Security: Owner OR Collaborator with SEND permission
        boolean isOwner = Objects.equals(draft.getMailAccountId(), mailAccountId);
        boolean hasSendAccess = collaborationService.hasPermission(id, userId, CollaboratorPermission.SEND);

        if (!isOwner && !hasSendAccess) {
            log.warn("Unauthorized SEND attempt on Draft {} by User {}", id, userId);
            throw new MailException("You do not have permission to send this draft");
        }

        // 3. Get Mail Account for credentials
        MailAccount account = mailAccountRepository.findById(draft.getMailAccountId())
                .orElseThrow(() -> new MailException("Mail account not found"));

        // 4. Convert to SendMailRequest
        SendMailRequest sendRequest = new SendMailRequest();
        sendRequest.setTo(draft.getTo());
        sendRequest.setCc(draft.getCc());
        sendRequest.setBcc(draft.getBcc());
        sendRequest.setSubject(draft.getSubject());
        sendRequest.setBody(draft.getBody());
        sendRequest.setIsHtml(draft.getIsHtml());

        // 5. Attach Files from JSON manifest
        try {
            sendRequest.setAttachments(getAttachmentsList(draft.getAttachmentsJson()));
        } catch (Exception e) {
            log.warn("Failed to parse attachments for draft {}: {}", id, e.getMessage());
        }

        // 6. Lifecycle Check: Prevent duplicate sending
        if ("SENDING".equalsIgnoreCase(draft.getStatus())) {
            throw new MailException("Draft is already being sent. Please wait.");
        }

        // 7. Set Status to SENDING
        draft.setStatus("SENDING");
        draft.setFailureReason(null);
        draftRepository.save(draft);

        // Decrypt the mail account password for SMTP/IMAP send/archive copy
        String mailPassword = null;
        if (account.getEncryptedPassword() != null) {
            try {
                mailPassword = sessionService.decrypt(account.getEncryptedPassword());
            } catch (Exception e) {
                log.error("Failed to decrypt password for draft sending: {}", e.getMessage());
            }
        }
        if (mailPassword == null) {
            mailPassword = sessionService.getPasswordByUserId(userId);
        }
        if (mailPassword == null) {
            mailPassword = account.getPassword();
        }

        try {
            // 8. Send
            mailSendService.sendMail(account.getEmail(), mailPassword, sendRequest);

            // 9. Reclaim Storage (Total size of all attachments combined)
            long totalReclaim = sendRequest.getAttachments().stream().mapToLong(AttachmentInfo::getSize).sum();
            if (totalReclaim > 0) {
                mailAccountRepository.updateStorageUsed(mailAccountId, -totalReclaim);
            }

            // 10. Delete draft and files on success
            fileStorageService.deleteDraftDirectory(id);
            draftRepository.delete(draft);
            log.info("✓ Draft {} sent and cleaned up successfully", id);

        } catch (Exception e) {
            log.error("Failed to send draft {}: {}", id, e.getMessage());
            
            // 11. FAILURE RECOVERY: Restore to FAILED mode instead of deleting
            draft.setStatus("FAILED");
            draft.setFailureReason(e.getMessage());
            draftRepository.save(draft);
            
            throw new MailException("Failed to send draft: " + e.getMessage());
        }
    }
}
