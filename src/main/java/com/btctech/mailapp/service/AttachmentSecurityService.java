package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.exception.MailSecurityException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * Gatekeeper for file security and compliance.
 * Orchestrates File Validation, Virus Scanning, and Quota Enforcement.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AttachmentSecurityService {

    private static final Set<String> BLOCKED_EXTENSIONS = Set.of(
            "exe", "bat", "cmd", "sh", "msi", "scr", "com", "pif", "vbs", "vbe", "js", "jse", "wsf", "wsh", "ps1", "jar"
    );

    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(
            // Images
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg",
            // Videos
            "mp4", "mov", "webm", "avi", "mkv", "m4v", "3gp", "wmv", "flv", "ogv",
            // Documents & text
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "json", "html", "htm", "rtf", "odt", "ods", "odp",
            // Archives
            "zip", "rar", "7z", "tar", "gz",
            // Audio
            "mp3", "wav", "ogg", "m4a"
    );

    private final ClamAVService clamAVService;
    private final com.btctech.mailapp.repository.MailAccountRepository mailAccountRepository;

    /**
     * Validate file presence and supported extension/content policy across Compose, Reply, and Forward.
     */
    public void validateSupportedAttachment(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new MailException("Attachment file is missing or empty.");
        }

        String rawName = file.getOriginalFilename();
        if (rawName != null && !rawName.isBlank()) {
            String trimmed = rawName.trim();
            int dotIdx = trimmed.lastIndexOf('.');
            if (dotIdx >= 0 && dotIdx < trimmed.length() - 1) {
                String ext = trimmed.substring(dotIdx + 1).toLowerCase(Locale.ROOT);
                if (BLOCKED_EXTENSIONS.contains(ext)) {
                    throw new MailException("Executable or script file type '." + ext + "' is not permitted.");
                }
                if (!SUPPORTED_EXTENSIONS.contains(ext)) {
                    String contentType = file.getContentType() != null ? file.getContentType().toLowerCase(Locale.ROOT) : "";
                    boolean isMediaOrDocMime = contentType.startsWith("image/")
                            || contentType.startsWith("video/")
                            || contentType.startsWith("audio/")
                            || contentType.equals("application/pdf")
                            || contentType.startsWith("text/");
                    if (!isMediaOrDocMime) {
                        throw new MailException("Unsupported file type '." + ext + "'.");
                    }
                }
            }
        }
    }

    /**
     * Validate an already-stored file on disk for security threats (Virus Scan) without consuming
     * or corrupting the incoming MultipartFile upload stream.
     */
    public void validateSavedFile(Path savedPath, String fileName, long fileSize) {
        if (savedPath == null || !Files.isRegularFile(savedPath)) {
            return;
        }
        log.info("Security validation for stored file: {} (Size: {} bytes)", fileName, fileSize);
        try (InputStream is = Files.newInputStream(savedPath)) {
            clamAVService.scan(is);
        } catch (MailSecurityException mse) {
            throw mse;
        } catch (Exception e) {
            log.warn("Security scan bypassed or failed for {}: {}. Continuing upload.", fileName, e.getMessage());
        }
    }

    /**
     * Validate file for security threats (Virus Scan)
     */
    public void validateFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return;
        }

        log.info("Security validation for file: {} (Size: {} bytes)", file.getOriginalFilename(), file.getSize());

        try (InputStream is = file.getInputStream()) {
            clamAVService.scan(is);
        } catch (MailSecurityException mse) {
            throw mse;
        } catch (Exception e) {
            log.warn("Security scan bypassed or failed: {}. Continuing upload for UX parity.", e.getMessage());
        }
    }

    /**
     * Validate user storage quota
     */
    public void validateQuota(Long accountId, long fileSize) {
        com.btctech.mailapp.entity.MailAccount account = mailAccountRepository.findById(accountId)
                .orElseThrow(() -> new MailException("Mail account not found"));

        long used = account.getStorageUsed();
        long limit = account.getStorageLimit();

        log.debug("Quota Check for account {}: Used={}, Limit={}, Upload={}",
                accountId, used, limit, fileSize);

        if (used + fileSize > limit) {
            log.error("Quota Exceeded for account {}: Limit={}, Required={}",
                    accountId, limit, used + fileSize);
            throw new MailException("Storage quota exceeded. Please upgrade your plan or delete some emails.");
        }
    }
}
