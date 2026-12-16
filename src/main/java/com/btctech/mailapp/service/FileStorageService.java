package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;

@Slf4j
@Service
public class FileStorageService {

    @Value("${file.upload-dir:uploads/drafts}")
    private String uploadDir;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private S3AttachmentStorageService s3AttachmentStorageService;

    public String getUploadDir() {
        return uploadDir;
    }

    /**
     * Extract a safe display leaf filename without path traversal or directory components.
     */
    public String extractSafeDisplayFileName(String rawName) {
        String candidate = rawName != null ? rawName.replace('\\', '/').trim() : "";
        if (candidate.isEmpty()) {
            return "attachment";
        }
        String cleaned = StringUtils.cleanPath(candidate);
        if (cleaned.contains("..")) {
            throw new MailException("Invalid attachment filename.");
        }
        int lastSlash = cleaned.lastIndexOf('/');
        String leaf = lastSlash >= 0 ? cleaned.substring(lastSlash + 1).trim() : cleaned.trim();
        return leaf.isEmpty() ? "attachment" : leaf;
    }

    /**
     * Save file to disk
     */
    public String saveFile(Long draftId, MultipartFile file) {
        if (draftId == null) {
            throw new MailException("Draft ID is required to store attachment.");
        }
        if (file == null || file.isEmpty()) {
            throw new MailException("Cannot upload an empty attachment file.");
        }
        Path targetLocation = null;
        try {
            Path draftPath = Paths.get(uploadDir).toAbsolutePath().normalize().resolve(draftId.toString()).normalize();
            if (!Files.exists(draftPath)) {
                Files.createDirectories(draftPath);
            }

            String displayFileName = extractSafeDisplayFileName(file.getOriginalFilename());
            String safeDiskName = displayFileName.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "_");
            // Collision prevention: append timestamp while keeping suffix intact for attachment resolution
            String uniqueFileName = System.currentTimeMillis() + "_" + safeDiskName;
            targetLocation = draftPath.resolve(uniqueFileName).normalize();
            if (!targetLocation.startsWith(draftPath)) {
                throw new MailException("Invalid attachment storage path.");
            }

            try (InputStream inputStream = file.getInputStream()) {
                Files.copy(inputStream, targetLocation, StandardCopyOption.REPLACE_EXISTING);
            }

            if (s3AttachmentStorageService == null) {
                log.info("[S3] S3AttachmentStorageService is not injected; skipping S3 upload for draft {}", draftId);
            } else if (!s3AttachmentStorageService.isEnabled()) {
                log.info("[S3] S3 upload skipped for draft {} (enabled=false or missing bucket/accessKey/secretKey)", draftId);
            } else {
                try {
                    String objectKey = s3AttachmentStorageService.buildObjectKey(draftId, displayFileName);
                    byte[] bytes = Files.readAllBytes(targetLocation);
                    log.info("[S3] Uploading {} bytes for draft {} to key {}", bytes.length, draftId, objectKey);
                    String s3Url = s3AttachmentStorageService.uploadBytes(objectKey, bytes, file.getContentType());
                    return s3Url;
                } catch (Exception s3Ex) {
                    log.warn("[S3] Failed to upload attachment for draft {} ({}): {}",
                            draftId, displayFileName, s3Ex.getMessage(), s3Ex);
                }
            }

            return targetLocation.toString();
        } catch (MailException ex) {
            throw ex;
        } catch (IOException ex) {
            if (targetLocation != null) {
                try {
                    Files.deleteIfExists(targetLocation);
                } catch (IOException ignored) {}
            }
            log.error("Could not store file for draft {}. Error: {}", draftId, ex.getMessage(), ex);
            throw new MailException("Could not store attachment file. Please try again.");
        }
    }

    /**
     * Delete a specific file
     */
    public void deleteFile(String filePath) {
        try {
            Files.deleteIfExists(Paths.get(filePath));
        } catch (IOException ex) {
            log.error("Could not delete file: {}. Error: {}", filePath, ex.getMessage());
        }
    }

    /**
     * Resolve an uploaded draft attachment reliably even if the caller passed a relative path,
     * a path from a different working directory, or only draftId + fileName.
     */
    public java.io.File resolveAttachmentFile(String rawFilePath, Long draftId, String fileName) {
        Path baseUploadPath = Paths.get(uploadDir).toAbsolutePath().normalize();

        if (rawFilePath != null && !rawFilePath.trim().isEmpty()) {
            String trimmed = rawFilePath.trim();
            try {
                Path candidate = Paths.get(trimmed).normalize();
                if (Files.isRegularFile(candidate)) {
                    return candidate.toFile();
                }
                if (!candidate.isAbsolute()) {
                    Path baseParent = baseUploadPath.getParent();
                    if (baseParent != null) {
                        Path underParent = baseParent.resolve(candidate).normalize();
                        if (underParent.startsWith(baseUploadPath) && Files.isRegularFile(underParent)) {
                            return underParent.toFile();
                        }
                    }
                    Path underUpload = baseUploadPath.resolve(candidate).normalize();
                    if (underUpload.startsWith(baseUploadPath) && Files.isRegularFile(underUpload)) {
                        return underUpload.toFile();
                    }
                }
            } catch (Exception e) {
                log.debug("Failed direct attachment path check for '{}': {}", trimmed, e.getMessage());
            }
        }

        if (draftId != null) {
            Path draftDir = baseUploadPath.resolve(draftId.toString()).normalize();
            if (draftDir.startsWith(baseUploadPath) && Files.isDirectory(draftDir)) {
                if (rawFilePath != null && !rawFilePath.trim().isEmpty()) {
                    String rawBaseName = Paths.get(rawFilePath.trim()).getFileName() != null
                            ? Paths.get(rawFilePath.trim()).getFileName().toString()
                            : "";
                    if (!rawBaseName.isEmpty()) {
                        Path byRawBase = draftDir.resolve(rawBaseName).normalize();
                        if (byRawBase.startsWith(draftDir) && Files.isRegularFile(byRawBase)) {
                            return byRawBase.toFile();
                        }
                    }
                }

                if (fileName != null && !fileName.trim().isEmpty()) {
                    String cleanName = StringUtils.cleanPath(fileName.trim());
                    String leafName = Paths.get(cleanName).getFileName() != null
                            ? Paths.get(cleanName).getFileName().toString()
                            : cleanName;
                    Path exact = draftDir.resolve(leafName).normalize();
                    if (exact.startsWith(draftDir) && Files.isRegularFile(exact)) {
                        return exact.toFile();
                    }
                    try (var stream = Files.list(draftDir)) {
                        java.io.File matched = stream
                                .filter(Files::isRegularFile)
                                .filter(p -> {
                                    String fn = p.getFileName().toString();
                                    return fn.equals(leafName) || fn.endsWith("_" + leafName);
                                })
                                .max(java.util.Comparator.comparingLong(p -> p.toFile().lastModified()))
                                .map(Path::toFile)
                                .orElse(null);
                        if (matched != null) {
                            return matched;
                        }
                    } catch (IOException e) {
                        log.debug("Failed scanning draft directory {} for {}: {}", draftId, leafName, e.getMessage());
                    }
                }
            }
        }

        return null;
    }

    /**
     * Delete entire draft directory
     */
    public void deleteDraftDirectory(Long draftId) {
        try {
            Path draftPath = Paths.get(uploadDir).resolve(draftId.toString());
            if (Files.exists(draftPath)) {
                Files.walk(draftPath)
                    .sorted((p1, p2) -> p2.compareTo(p1)) // Delete files before directory
                    .forEach(path -> {
                        try {
                            Files.delete(path);
                        } catch (IOException e) {
                            log.error("Failed to delete path: {}", path);
                        }
                    });
            }
        } catch (IOException ex) {
            log.error("Could not delete draft directory for {}. Error: {}", draftId, ex.getMessage());
        }
    }
}
