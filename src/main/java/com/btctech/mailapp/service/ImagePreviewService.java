package com.btctech.mailapp.service;

import lombok.extern.slf4j.Slf4j;
import net.coobird.thumbnailator.Thumbnails;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * Service for generating image thumbnails for draft attachments.
 * Uses Thumbnailator for high-quality resizing.
 * Thumbnail generation is strictly optional and never fails the underlying upload.
 */
@Slf4j
@Service
public class ImagePreviewService {

    private static final int THUMB_WIDTH = 200;
    private static final int THUMB_HEIGHT = 200;
    private static final String THUMB_DIR = "thumbnails";

    /**
     * Generate a 200x200 JPEG thumbnail for a stored image file.
     *
     * @return The preview URI path for MediaController, or null if preview generation is skipped or fails.
     */
    public String generateThumbnail(Long draftId, String originalFilePath, String fileName) {
        if (draftId == null || originalFilePath == null || originalFilePath.isBlank()) {
            return null;
        }
        Path thumbPath = null;
        try {
            Path originalPath = Paths.get(originalFilePath);
            if (!Files.isRegularFile(originalPath)) {
                log.warn("Original file not found for thumbnail generation: {}", originalFilePath);
                return null;
            }

            // Create thumbnails directory if it doesn't exist
            Path draftDir = originalPath.getParent();
            if (draftDir == null) {
                return null;
            }
            Path thumbDir = draftDir.resolve(THUMB_DIR);
            if (!Files.exists(thumbDir)) {
                Files.createDirectories(thumbDir);
            }

            String baseSource = (fileName != null && !fileName.isBlank())
                    ? Paths.get(fileName.trim()).getFileName().toString()
                    : originalPath.getFileName().toString();
            int dotIdx = baseSource.lastIndexOf('.');
            String baseNoExt = dotIdx > 0 ? baseSource.substring(0, dotIdx) : baseSource;
            String safeBase = baseNoExt.replaceAll("[^a-zA-Z0-9._-]", "_");
            if (safeBase.isBlank()) {
                safeBase = "image";
            }

            String thumbFileName = "thumb_" + System.currentTimeMillis() + "_" + safeBase + ".jpg";
            thumbPath = thumbDir.resolve(thumbFileName);

            log.info("Generating thumbnail for {}: {}", baseSource, thumbPath);

            Thumbnails.of(originalPath.toFile())
                    .size(THUMB_WIDTH, THUMB_HEIGHT)
                    .outputFormat("jpg")
                    .toFile(thumbPath.toFile());

            if (!Files.isRegularFile(thumbPath)) {
                return null;
            }

            // Return predictable path structure for MediaController
            return "/api/media/preview/" + draftId + "/" + thumbFileName;

        } catch (Throwable ex) {
            log.warn("Optional thumbnail generation failed for {} (preserving original attachment): {}", fileName, ex.getMessage());
            if (thumbPath != null) {
                try {
                    Files.deleteIfExists(thumbPath);
                } catch (Exception ignored) {}
            }
            return null;
        }
    }

    /**
     * Delete a generated thumbnail referenced by /api/media/preview/{draftId}/{thumbFileName}.
     */
    public void deleteThumbnailFile(String uploadDir, Long draftId, String thumbnailPath) {
        if (uploadDir == null || draftId == null || thumbnailPath == null || thumbnailPath.isBlank()) {
            return;
        }
        try {
            String leaf = Paths.get(thumbnailPath.trim()).getFileName().toString();
            if (leaf.isBlank() || leaf.contains("..")) return;
            Path baseThumbDir = Paths.get(uploadDir).toAbsolutePath().normalize()
                    .resolve(String.valueOf(draftId))
                    .resolve(THUMB_DIR)
                    .normalize();
            Path target = baseThumbDir.resolve(leaf).normalize();
            if (target.startsWith(baseThumbDir)) {
                Files.deleteIfExists(target);
            }
        } catch (Exception ex) {
            log.debug("Failed to clean up thumbnail {}: {}", thumbnailPath, ex.getMessage());
        }
    }

    /**
     * Helper to check if a file is a supported image format for thumbnail preview.
     */
    public boolean isSupportedImage(String fileName) {
        if (fileName == null) return false;
        String ext = fileName.trim().toLowerCase(Locale.ROOT);
        return ext.endsWith(".jpg") || ext.endsWith(".jpeg") ||
               ext.endsWith(".png") || ext.endsWith(".gif") ||
               ext.endsWith(".webp");
    }
}
