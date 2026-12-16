package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.service.ProfilePictureService;
import com.btctech.mailapp.service.RecipientSuggestionService;
import com.btctech.mailapp.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

@Slf4j
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ProfilePictureController {

    private final UserRepository userRepository;
    private final MailAccountRepository mailAccountRepository;
    private final UserService userService;
    private final JwtUtil jwtUtil;

    @Autowired(required = false)
    private ProfilePictureService profilePictureService;

    @Autowired(required = false)
    private RecipientSuggestionService recipientSuggestionService;

    private static final String UPLOAD_DIR = "uploads/profile-pictures";
    private static final long MAX_FILE_SIZE = 5 * 1024 * 1024; // 5 MB

    /**
     * POST: Upload a profile picture for the main user profile
     */
    @PostMapping("/users/profile-picture")
    public ResponseEntity<ApiResponse<Map<String, Object>>> uploadUserProfilePicture(
            @RequestParam("file") MultipartFile file,
            @RequestHeader("Authorization") String authHeader) {

        try {
            String token = authHeader.replace("Bearer ", "").trim();
            String identifier = jwtUtil.extractEmail(token);
            User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);

            validateFile(file);

            // Create upload directory if not exists
            Path uploadPath = Paths.get(UPLOAD_DIR);
            if (!Files.exists(uploadPath)) {
                Files.createDirectories(uploadPath);
            }

            // Delete old file if exists
            deleteStoredLocalFileIfExists(user.getProfilePicture());

            // Save new file
            String extension = getFileExtension(file.getOriginalFilename());
            String fileName = "user_" + user.getId() + "_" + System.currentTimeMillis() + extension;
            Path targetLocation = uploadPath.resolve(fileName);
            Files.copy(file.getInputStream(), targetLocation, StandardCopyOption.REPLACE_EXISTING);

            // Update user entity
            user.setProfilePicture(fileName);
            userRepository.save(user);
            invalidateProfilePictureCaches();

            String version = ProfilePictureService.computeVersionToken(fileName);
            Map<String, Object> data = new HashMap<>();
            data.put("profilePicture", fileName);
            data.put("profilePictureUrl", "/api/users/profile-picture/" + user.getUsername() + "?v=" + version);

            return ResponseEntity.ok(ApiResponse.success(data, "Profile picture uploaded successfully"));

        } catch (Exception e) {
            log.error("Failed to upload user profile picture: {}", e.getMessage(), e);
            return ResponseEntity.badRequest().body(ApiResponse.error("Failed to upload profile picture: " + e.getMessage()));
        }
    }

    /**
     * DELETE: Delete the user's main profile picture
     */
    @DeleteMapping("/users/profile-picture")
    public ResponseEntity<ApiResponse<Void>> deleteUserProfilePicture(
            @RequestHeader("Authorization") String authHeader) {

        try {
            String token = authHeader.replace("Bearer ", "").trim();
            String identifier = jwtUtil.extractEmail(token);
            User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);

            if (user.getProfilePicture() != null) {
                deleteStoredLocalFileIfExists(user.getProfilePicture());
                user.setProfilePicture(null);
                userRepository.save(user);
                invalidateProfilePictureCaches();
            }

            return ResponseEntity.ok(ApiResponse.success(null, "Profile picture deleted successfully"));
        } catch (Exception e) {
            log.error("Failed to delete user profile picture: {}", e.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error("Failed to delete profile picture: " + e.getMessage()));
        }
    }

    /**
     * POST: Upload a profile picture for a specific email account (identity)
     */
    @PostMapping("/emails/{emailId}/profile-picture")
    public ResponseEntity<ApiResponse<Map<String, Object>>> uploadEmailProfilePicture(
            @PathVariable Long emailId,
            @RequestParam("file") MultipartFile file,
            @RequestHeader("Authorization") String authHeader) {

        try {
            String token = authHeader.replace("Bearer ", "").trim();
            String identifier = jwtUtil.extractEmail(token);
            User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);

            MailAccount account = mailAccountRepository.findById(emailId)
                    .orElseThrow(() -> new IllegalArgumentException("Mail account not found"));

            if (!account.getUserId().equals(user.getId())) {
                return ResponseEntity.status(403).body(ApiResponse.error("Access denied. You do not own this email account."));
            }

            validateFile(file);

            // Create upload directory if not exists
            Path uploadPath = Paths.get(UPLOAD_DIR);
            if (!Files.exists(uploadPath)) {
                Files.createDirectories(uploadPath);
            }

            // Delete old file if exists
            deleteStoredLocalFileIfExists(account.getProfilePicture());

            // Save new file
            String extension = getFileExtension(file.getOriginalFilename());
            String fileName = "mail_" + account.getId() + "_" + System.currentTimeMillis() + extension;
            Path targetLocation = uploadPath.resolve(fileName);
            Files.copy(file.getInputStream(), targetLocation, StandardCopyOption.REPLACE_EXISTING);

            // Update mail account
            account.setProfilePicture(fileName);
            mailAccountRepository.save(account);
            invalidateProfilePictureCaches();

            String version = ProfilePictureService.computeVersionToken(fileName);
            Map<String, Object> data = new HashMap<>();
            data.put("profilePicture", fileName);
            data.put("profilePictureUrl", "/api/users/profile-picture/" + account.getEmail() + "?v=" + version);

            return ResponseEntity.ok(ApiResponse.success(data, "Email profile picture uploaded successfully"));

        } catch (Exception e) {
            log.error("Failed to upload email profile picture: {}", e.getMessage(), e);
            return ResponseEntity.badRequest().body(ApiResponse.error("Failed to upload profile picture: " + e.getMessage()));
        }
    }

    /**
     * DELETE: Delete a specific email account's profile picture
     */
    @DeleteMapping("/emails/{emailId}/profile-picture")
    public ResponseEntity<ApiResponse<Void>> deleteEmailProfilePicture(
            @PathVariable Long emailId,
            @RequestHeader("Authorization") String authHeader) {

        try {
            String token = authHeader.replace("Bearer ", "").trim();
            String identifier = jwtUtil.extractEmail(token);
            User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);

            MailAccount account = mailAccountRepository.findById(emailId)
                    .orElseThrow(() -> new IllegalArgumentException("Mail account not found"));

            if (!account.getUserId().equals(user.getId())) {
                return ResponseEntity.status(403).body(ApiResponse.error("Access denied. You do not own this email account."));
            }

            if (account.getProfilePicture() != null) {
                deleteStoredLocalFileIfExists(account.getProfilePicture());
                account.setProfilePicture(null);
                mailAccountRepository.save(account);
                invalidateProfilePictureCaches();
            }

            return ResponseEntity.ok(ApiResponse.success(null, "Email profile picture deleted successfully"));
        } catch (Exception e) {
            log.error("Failed to delete email profile picture: {}", e.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error("Failed to delete profile picture: " + e.getMessage()));
        }
    }

    /**
     * GET: Public retrieval of profile picture. Resolves mail account first, then falls back to user.
     * Returns 404 when no picture exists unless fallback=true is requested.
     */
    @GetMapping("/users/profile-picture/{usernameOrEmail:.+}")
    public ResponseEntity<?> getProfilePicture(
            @PathVariable String usernameOrEmail,
            @RequestParam(value = "fallback", required = false, defaultValue = "false") boolean fallback,
            @RequestParam(value = "v", required = false) String version) {
        try {
            ProfilePictureService resolver = profilePictureService != null
                    ? profilePictureService
                    : new ProfilePictureService(userRepository, mailAccountRepository);

            ProfilePictureService.ResolvedPictureData resolved = resolver.resolveForIdentifier(usernameOrEmail);
            String profilePictureValue = resolved != null ? resolved.pictureValue() : null;
            String displayName = (resolved != null && resolved.displayName() != null) ? resolved.displayName() : usernameOrEmail;

            if (profilePictureValue != null && !profilePictureValue.trim().isEmpty()) {
                String pic = profilePictureValue.trim();

                // 1. Data URI stored directly (e.g., onboarding upload)
                if (pic.startsWith("data:")) {
                    ResponseEntity<?> dataResponse = serveDataUriImage(pic, version);
                    if (dataResponse != null) {
                        return dataResponse;
                    }
                }

                // 2. External HTTP/HTTPS URL stored directly
                if (pic.startsWith("http://") || pic.startsWith("https://")) {
                    return ResponseEntity.status(HttpStatus.FOUND)
                            .location(URI.create(pic))
                            .header(HttpHeaders.CACHE_CONTROL, "no-cache, must-revalidate")
                            .build();
                }

                // 3. Stored local file under uploads/profile-pictures
                Path filePath = resolver.resolveSafeFilePath(pic);
                if (filePath != null) {
                    try {
                        File file = filePath.toFile();
                        if (file.exists() && file.isFile() && file.canRead() && file.length() > 0) {
                            byte[] fileBytes = Files.readAllBytes(filePath);
                            String contentType = resolveImageContentType(filePath, pic);
                            String cacheControl = (version != null && !version.isBlank())
                                    ? "public, max-age=3600"
                                    : "no-cache, must-revalidate";

                            return ResponseEntity.ok()
                                    .contentType(MediaType.parseMediaType(contentType))
                                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + file.getName() + "\"")
                                    .header(HttpHeaders.ETAG, "\"" + ProfilePictureService.computeVersionToken(pic) + "\"")
                                    .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                                    .body(fileBytes);
                        }
                    } catch (Exception fileEx) {
                        log.warn("Could not read profile picture file for {}: {}", usernameOrEmail, fileEx.getMessage());
                    }
                }
            }

            if (fallback) {
                return serveDefaultAvatar(displayName);
            }

            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .build();

        } catch (Exception e) {
            log.error("Error retrieving profile picture for {}: {}", usernameOrEmail, e.getMessage());
            if (fallback) {
                return serveDefaultAvatar(usernameOrEmail);
            }
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .build();
        }
    }

    private void invalidateProfilePictureCaches() {
        if (profilePictureService != null) {
            profilePictureService.clearCache();
        }
        if (recipientSuggestionService != null) {
            recipientSuggestionService.clearContactsCache();
        }
    }

    private void deleteStoredLocalFileIfExists(String rawPicture) {
        if (rawPicture == null || rawPicture.trim().isEmpty()) return;
        String pic = rawPicture.trim();
        if (pic.startsWith("data:") || pic.startsWith("http://") || pic.startsWith("https://") || pic.startsWith("/")) {
            return;
        }
        try {
            Path root = Paths.get(UPLOAD_DIR).toAbsolutePath().normalize();
            Path target = root.resolve(pic).normalize();
            if (target.startsWith(root)) {
                Files.deleteIfExists(target);
            }
        } catch (IOException e) {
            log.warn("Could not delete old profile picture file: {}", e.getMessage());
        }
    }

    private ResponseEntity<?> serveDataUriImage(String dataUri, String version) {
        try {
            int commaIdx = dataUri.indexOf(',');
            if (commaIdx <= 5) return null;
            String header = dataUri.substring(5, commaIdx);
            if (!header.contains(";base64")) return null;
            String mimeType = header.substring(0, header.indexOf(';')).trim();
            if (!mimeType.startsWith("image/")) return null;
            byte[] decoded = Base64.getDecoder().decode(dataUri.substring(commaIdx + 1).trim());
            if (decoded.length == 0) return null;
            String cacheControl = (version != null && !version.isBlank())
                    ? "public, max-age=3600"
                    : "no-cache, must-revalidate";
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(mimeType))
                    .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                    .body(decoded);
        } catch (Exception e) {
            log.debug("Failed to decode data URI profile picture: {}", e.getMessage());
            return null;
        }
    }

    private String resolveImageContentType(Path filePath, String fileName) throws IOException {
        String contentType = Files.probeContentType(filePath);
        if (contentType != null && contentType.startsWith("image/")) {
            return contentType;
        }
        String lower = fileName != null ? fileName.toLowerCase() : "";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        return "image/jpeg";
    }

    private void validateFile(MultipartFile file) {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("Uploaded file cannot be empty");
        }

        if (file.getSize() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("File size exceeds 5MB limit");
        }

        String contentType = file.getContentType();
        if (contentType == null || !contentType.startsWith("image/")) {
            throw new IllegalArgumentException("Only image files are allowed");
        }
    }

    private String getFileExtension(String fileName) {
        if (fileName == null) return ".jpg";
        int lastIndex = fileName.lastIndexOf('.');
        if (lastIndex == -1) return ".jpg";
        return fileName.substring(lastIndex);
    }

    private ResponseEntity<byte[]> serveDefaultAvatar(String name) {
        String initial = (name != null && !name.isEmpty()) ? name.substring(0, 1).toUpperCase() : "U";

        // Pick a nice color based on the initial
        String[] colors = {
                "#F87171", "#EC4899", "#D946EF", "#A855F7",
                "#6366F1", "#3B82F6", "#0EA5E9", "#14B8A6",
                "#10B981", "#22C55E", "#F59E0B", "#F97316"
        };
        int colorIndex = Math.abs(initial.hashCode()) % colors.length;
        String color = colors[colorIndex];

        String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 100\" width=\"100\" height=\"100\">" +
                "<rect width=\"100%\" height=\"100%\" fill=\"" + color + "\"/>" +
                "<text x=\"50%\" y=\"50%\" dominant-baseline=\"middle\" text-anchor=\"middle\" fill=\"#ffffff\" font-size=\"45\" font-family=\"Arial, sans-serif\" font-weight=\"bold\">" +
                initial + "</text></svg>";

        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("image/svg+xml"))
                .body(svg.getBytes());
    }
}
