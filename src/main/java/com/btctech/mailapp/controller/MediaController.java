package com.btctech.mailapp.controller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Controller for serving draft media (thumbnails).
 * Enforces security by resolving paths relative to the draft directory.
 */
@Slf4j
@RestController
@RequestMapping("/api/media")
@RequiredArgsConstructor
public class MediaController {

    @Value("${file.upload-dir:uploads/drafts}")
    private String uploadDir = "uploads/drafts";

    /**
     * Stream thumbnail preview for a draft attachment.
     * URI: /api/media/preview/{draftId}/{thumbFileName}
     */
    @GetMapping("/preview/{draftId}/{thumbFileName}")
    public ResponseEntity<Resource> getThumbnail(
            @PathVariable Long draftId,
            @PathVariable String thumbFileName) {
        
        try {
            if (thumbFileName == null || thumbFileName.isBlank() || thumbFileName.contains("..") || thumbFileName.contains("/") || thumbFileName.contains("\\")) {
                return ResponseEntity.badRequest().build();
            }

            Path thumbDir = Paths.get(uploadDir).toAbsolutePath().normalize()
                    .resolve(String.valueOf(draftId))
                    .resolve("thumbnails")
                    .normalize();
            Path filePath = thumbDir.resolve(thumbFileName).normalize();

            if (!filePath.startsWith(thumbDir) || !Files.isRegularFile(filePath)) {
                log.warn("Thumbnail not found: {}", filePath);
                return ResponseEntity.notFound().build();
            }

            Resource resource = new UrlResource(filePath.toUri());
            String contentType = Files.probeContentType(filePath);
            if (contentType == null || contentType.isBlank()) {
                contentType = "image/jpeg";
            }

            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(contentType))
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + thumbFileName + "\"")
                    .body(resource);

        } catch (Exception e) {
            log.error("Error streaming thumbnail: {}", e.getMessage());
            return ResponseEntity.internalServerError().build();
        }
    }
}
