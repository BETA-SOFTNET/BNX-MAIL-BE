package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.*;
import java.util.Objects;

@Slf4j
@Service
public class FileStorageService {

    @Value("${file.upload-dir:uploads/drafts}")
    private String uploadDir;

    /**
     * Save file to disk
     */
    public String saveFile(Long draftId, MultipartFile file) {
        try {
            Path draftPath = Paths.get(uploadDir).resolve(draftId.toString());
            if (!Files.exists(draftPath)) {
                Files.createDirectories(draftPath);
            }

            String fileName = StringUtils.cleanPath(Objects.requireNonNull(file.getOriginalFilename()));
            // Collision prevention: append timestamp
            String uniqueFileName = System.currentTimeMillis() + "_" + fileName;
            Path targetLocation = draftPath.resolve(uniqueFileName);

            Files.copy(file.getInputStream(), targetLocation, StandardCopyOption.REPLACE_EXISTING);
            
            return targetLocation.toString();
        } catch (IOException ex) {
            log.error("Could not store file for draft {}. Error: {}", draftId, ex.getMessage());
            throw new MailException("Could not store file. Please try again!");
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
