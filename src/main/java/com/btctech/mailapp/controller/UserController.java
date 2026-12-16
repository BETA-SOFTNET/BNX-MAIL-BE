package com.btctech.mailapp.controller;

import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.UserSettings;
import com.btctech.mailapp.service.UserService;
import com.btctech.mailapp.config.JwtUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.servlet.http.HttpServletRequest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@RestController
@RequestMapping("/api/users")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;
    private final com.btctech.mailapp.repository.MailAccountRepository mailAccountRepository;
    private final JwtUtil jwtUtil;
    private final com.btctech.mailapp.repository.BusinessProfileRepository businessProfileRepository;
    private final com.btctech.mailapp.service.RecipientSuggestionService recipientSuggestionService;
    private final com.btctech.mailapp.service.AuthService authService;
    @GetMapping("/me")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getCurrentUser(
            @RequestHeader("Authorization") String authHeader) {
        
        String token = authHeader.replace("Bearer ", "").trim();
        String identifier = jwtUtil.extractEmail(token);
        Long userId = jwtUtil.extractUserId(token);
        User user = userService.resolveUserFromClaims(userId, identifier);
        
        // Find primary BNX Mail
        String bnxEmail = user.getEmail();
        List<MailAccount> allAccounts = mailAccountRepository.findByUserId(user.getId());
        var primaryAccount = allAccounts.stream()
                .filter(a -> Boolean.TRUE.equals(a.getIsPrimary()))
                .findFirst()
                .or(() -> allAccounts.stream().findFirst());
        
        if (primaryAccount.isPresent()) {
            bnxEmail = primaryAccount.get().getEmail();
        }

        String fullName = (user.getFirstName() != null ? user.getFirstName().trim() : "") + 
                         (user.getLastName() != null ? " " + user.getLastName().trim() : "");
        fullName = fullName.trim();
        if (fullName.isEmpty()) {
            fullName = user.getDisplayName() != null && !user.getDisplayName().trim().isEmpty()
                    ? user.getDisplayName().trim()
                    : (user.getUsername() != null && !user.getUsername().trim().isEmpty()
                            ? user.getUsername().trim()
                            : bnxEmail);
        }

        List<Map<String, Object>> mailboxSummaries = new ArrayList<>();
        for (MailAccount box : allAccounts) {
            Map<String, Object> mb = new HashMap<>();
            mb.put("emailId", box.getId());
            mb.put("email", box.getEmail());
            mb.put("isPrimary", Boolean.TRUE.equals(user.getIsPrimary()) && Boolean.TRUE.equals(box.getIsPrimary()));
            mailboxSummaries.add(mb);
        }

        Map<String, Object> data = new HashMap<>();
        data.put("id", user.getId());
        data.put("userId", user.getId());
        data.put("username", user.getUsername());
        data.put("firstName", user.getFirstName());
        data.put("lastName", user.getLastName());
        data.put("name", fullName);
        data.put("fullName", fullName);
        data.put("email", bnxEmail != null ? bnxEmail : user.getUsername() + "@bnxmail.com");
        data.put("mailboxes", mailboxSummaries);
        data.put("recoveryEmail", user.getRecoveryEmail());
        data.put("profilePicture", user.getProfilePicture());
        data.put("profilePictureUrl", com.btctech.mailapp.service.ProfilePictureService.buildPublicUrl(
                user.getProfilePicture(), user.getUsername(), true, null));
        data.put("phoneNumber", user.getPhoneNumber());
        data.put("dob", user.getDob());
        data.put("nickname", user.getNickname());
        data.put("displayName", user.getDisplayName());
        data.put("gender", user.getGender());
        data.put("homeAddress", user.getHomeAddress());
        data.put("workAddress", user.getWorkAddress());
        data.put("occupation", user.getOccupation());
        data.put("bio", user.getBio());
        data.put("accountType", user.getAccountType());
        data.put("isPrimary", Boolean.TRUE.equals(user.getIsPrimary()));
        data.put("role", user.getRole());
        data.put("active", user.getActive());
        data.put("approved", user.getApproved());
        data.put("createdAt", user.getCreatedAt());
        data.put("updatedAt", user.getUpdatedAt());
        data.put("lastLogin", user.getLastLogin());
        data.put("twoFactorEnabled", user.getTwoFactorEnabled());
        
        if (Boolean.TRUE.equals(user.getIsSubId()) && user.getParent() != null) {
            data.put("isSubId", true);
            String parentEmail = user.getParent().getEmail();
            if (parentEmail == null || !parentEmail.contains("@")) {
                parentEmail = user.getParent().getUsername() + "@bnxmail.com";
            }
            data.put("parentAccount", parentEmail);
        } else {
            data.put("isSubId", false);
        }
        data.put("branchId", user.getBranchId());
        data.put("branchName", user.getBranchName());
        
        boolean onboarded = true;
        if (user.getAccountType() == com.btctech.mailapp.entity.AccountType.BUSINESS) {
            onboarded = businessProfileRepository.findByUserId(user.getId())
                    .map(com.btctech.mailapp.entity.BusinessProfile::getOnboarded)
                    .orElse(false);
        }
        data.put("onboarded", onboarded);

        // Add storage info
        UserSettings settings = userService.getSettings(user);
        long totalUsed = allAccounts.stream().mapToLong(MailAccount::getStorageUsed).sum();
        
        data.put("storageUsed", totalUsed);
        data.put("storageLimit", settings.getStorageLimit());
        
        if (user.getOrganization() != null) {
            Map<String, Object> org = new HashMap<>();
            org.put("id", user.getOrganization().getId());
            org.put("name", user.getOrganization().getName());
            data.put("organization", org);
        }
        
        return ResponseEntity.ok(ApiResponse.success(data, "User profile retrieved successfully"));
    }

    /**
     * Parent Approval API
     * authenticated endpoint for parents to approve children
     */
    @PatchMapping("/{id}/approve")
    public ResponseEntity<ApiResponse<Map<String, Object>>> approveChild(
            @RequestHeader("Authorization") String authHeader,
            @PathVariable Long id) {
        
        String token = authHeader.replace("Bearer ", "").trim();
        String identifier = jwtUtil.extractEmail(token);
        User parent = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);
        
        log.info("Approval request for child userId: {} from parent: {}", id, parent.getUsername());
        
        User approvedChild = userService.approveChild(parent, id);
        
        Map<String, Object> data = new HashMap<>();
        data.put("userId", approvedChild.getId());
        data.put("username", approvedChild.getUsername());
        data.put("approved", approvedChild.getApproved());
        data.put("approvedAt", approvedChild.getApprovedAt());
        
        return ResponseEntity.ok(ApiResponse.success(data, "Child account approved successfully"));
    }

    @GetMapping("/settings")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.dto.UserSettingsDTO>> getSettings(
            @RequestHeader("Authorization") String authHeader) {
        
        String token = authHeader.replace("Bearer ", "").trim();
        String identifier = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);
        
        com.btctech.mailapp.entity.UserSettings settings = userService.getSettings(user);
        
        com.btctech.mailapp.dto.UserSettingsDTO dto = com.btctech.mailapp.dto.UserSettingsDTO.builder()
                .phoneNumber(settings.getPhoneNumber())
                .location(settings.getLocation())
                .jobTitle(settings.getJobTitle())
                .inboxNotifications(settings.getInboxNotifications())
                .sentNotifications(settings.getSentNotifications())
                .starredNotifications(settings.getStarredNotifications())
                .snoozedNotifications(settings.getSnoozedNotifications())
                .soundEnabled(settings.getSoundEnabled())
                .vibrationEnabled(settings.getVibrationEnabled())
                .quietHoursEnabled(settings.getQuietHoursEnabled())
                .quietHoursStart(settings.getQuietHoursStart())
                .quietHoursEnd(settings.getQuietHoursEnd())
                .themeMode(settings.getThemeMode())
                .accentColor(settings.getAccentColor())
                .fontSize(settings.getFontSize())
                .density(settings.getDensity())
                .wallpaper(settings.getWallpaper() != null ? settings.getWallpaper() : "default")
                .profilePictureUrl(com.btctech.mailapp.service.ProfilePictureService.buildPublicUrl(
                        user.getProfilePicture(), user.getUsername(), true, null))
                .storageLimit(settings.getStorageLimit())
                .undoSendDelay(settings.getUndoSendDelay())
                .spellingCheckEnabled(settings.getSpellingCheckEnabled())
                .grammarCheckEnabled(settings.getGrammarCheckEnabled())
                .autoCorrectEnabled(settings.getAutoCorrectEnabled())
                .smartComposeEnabled(settings.getSmartComposeEnabled())
                .readingPaneMode(settings.getReadingPaneMode())
                .twoFactorEnabled(user.getTwoFactorEnabled())
                .biometricsEnabled(settings.getBiometricsEnabled())
                .language(settings.getLanguage())
                .fontFamily(settings.getFontFamily())
                .textStyleFontSize(settings.getTextStyleFontSize())
                .textColor(settings.getTextColor())
                .casboxAccepted(settings.getCasboxAccepted())
                .build();
                
        return ResponseEntity.ok(ApiResponse.success(dto, "Settings retrieved successfully"));
    }

    @PatchMapping("/settings")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.dto.UserSettingsDTO>> updateSettings(
            HttpServletRequest request,
            @RequestHeader("Authorization") String authHeader,
            @RequestBody com.btctech.mailapp.dto.UserSettingsDTO settingsUpdate) {
        
        String token = authHeader.replace("Bearer ", "").trim();
        String identifier = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);
        
        String validatedWallpaper = null;
        if (settingsUpdate.getWallpaper() != null) {
            String trimmedWallpaper = settingsUpdate.getWallpaper().trim();
            if (trimmedWallpaper.isEmpty() || "default".equalsIgnoreCase(trimmedWallpaper)) {
                validatedWallpaper = "default";
            } else if (trimmedWallpaper.startsWith("/api/settings/wallpaper/file/")) {
                String remainder = trimmedWallpaper.substring("/api/settings/wallpaper/file/".length());
                int slashIdx = remainder.indexOf('/');
                if (slashIdx <= 0 || slashIdx >= remainder.length() - 1) {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("Invalid wallpaper file reference"));
                }
                String pathUserId = remainder.substring(0, slashIdx);
                String fileName = remainder.substring(slashIdx + 1);
                if (user.getId() == null || !String.valueOf(user.getId()).equals(pathUserId)) {
                    return ResponseEntity.status(403)
                            .body(ApiResponse.error("Access denied. You do not own this wallpaper."));
                }
                if (fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("Invalid wallpaper file reference"));
                }
                validatedWallpaper = trimmedWallpaper;
            } else {
                try {
                    java.net.URI uri = java.net.URI.create(trimmedWallpaper);
                    String scheme = uri.getScheme();
                    if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) || uri.getHost() == null || trimmedWallpaper.length() > 2048) {
                        return ResponseEntity.badRequest()
                                .body(ApiResponse.error("Invalid wallpaper URL"));
                    }
                    validatedWallpaper = trimmedWallpaper;
                } catch (Exception ex) {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("Invalid wallpaper URL"));
                }
            }
        }

        com.btctech.mailapp.entity.UserSettings update = com.btctech.mailapp.entity.UserSettings.builder()
                .phoneNumber(settingsUpdate.getPhoneNumber())
                .location(settingsUpdate.getLocation())
                .jobTitle(settingsUpdate.getJobTitle())
                .inboxNotifications(settingsUpdate.getInboxNotifications())
                .sentNotifications(settingsUpdate.getSentNotifications())
                .starredNotifications(settingsUpdate.getStarredNotifications())
                .snoozedNotifications(settingsUpdate.getSnoozedNotifications())
                .soundEnabled(settingsUpdate.getSoundEnabled())
                .vibrationEnabled(settingsUpdate.getVibrationEnabled())
                .quietHoursEnabled(settingsUpdate.getQuietHoursEnabled())
                .quietHoursStart(settingsUpdate.getQuietHoursStart())
                .quietHoursEnd(settingsUpdate.getQuietHoursEnd())
                .themeMode(settingsUpdate.getThemeMode())
                .accentColor(settingsUpdate.getAccentColor())
                .fontSize(settingsUpdate.getFontSize())
                .density(settingsUpdate.getDensity())
                .wallpaper(validatedWallpaper)
                .undoSendDelay(settingsUpdate.getUndoSendDelay())
                .spellingCheckEnabled(settingsUpdate.getSpellingCheckEnabled())
                .grammarCheckEnabled(settingsUpdate.getGrammarCheckEnabled())
                .autoCorrectEnabled(settingsUpdate.getAutoCorrectEnabled())
                .smartComposeEnabled(settingsUpdate.getSmartComposeEnabled())
                .readingPaneMode(settingsUpdate.getReadingPaneMode())
                .twoFactorEnabled(settingsUpdate.getTwoFactorEnabled())
                .biometricsEnabled(settingsUpdate.getBiometricsEnabled())
                .language(settingsUpdate.getLanguage())
                .fontFamily(settingsUpdate.getFontFamily())
                .textStyleFontSize(settingsUpdate.getTextStyleFontSize())
                .textColor(settingsUpdate.getTextColor())
                .casboxAccepted(settingsUpdate.getCasboxAccepted())
                .build();
                
        com.btctech.mailapp.entity.UserSettings saved = userService.updateSettings(user, update);
        
        // Log activity
        userService.logActivity(user, "Settings Updated", "Updated security/appearance settings", 
            request.getHeader("X-Forwarded-For"), request.getHeader("X-Device-Name"));
        
        // Re-build DTO
        com.btctech.mailapp.dto.UserSettingsDTO responseDto = com.btctech.mailapp.dto.UserSettingsDTO.builder()
                .phoneNumber(saved.getPhoneNumber())
                .location(saved.getLocation())
                .jobTitle(saved.getJobTitle())
                .inboxNotifications(saved.getInboxNotifications())
                .sentNotifications(saved.getSentNotifications())
                .starredNotifications(saved.getStarredNotifications())
                .snoozedNotifications(saved.getSnoozedNotifications())
                .soundEnabled(saved.getSoundEnabled())
                .vibrationEnabled(saved.getVibrationEnabled())
                .quietHoursEnabled(saved.getQuietHoursEnabled())
                .quietHoursStart(saved.getQuietHoursStart())
                .quietHoursEnd(saved.getQuietHoursEnd())
                .themeMode(saved.getThemeMode())
                .accentColor(saved.getAccentColor())
                .fontSize(saved.getFontSize())
                .density(saved.getDensity())
                .wallpaper(saved.getWallpaper() != null ? saved.getWallpaper() : "default")
                .profilePictureUrl(com.btctech.mailapp.service.ProfilePictureService.buildPublicUrl(
                        user.getProfilePicture(), user.getUsername(), true, null))
                .storageLimit(saved.getStorageLimit())
                .undoSendDelay(saved.getUndoSendDelay())
                .spellingCheckEnabled(saved.getSpellingCheckEnabled())
                .grammarCheckEnabled(saved.getGrammarCheckEnabled())
                .autoCorrectEnabled(saved.getAutoCorrectEnabled())
                .smartComposeEnabled(saved.getSmartComposeEnabled())
                .readingPaneMode(saved.getReadingPaneMode())
                .twoFactorEnabled(saved.getTwoFactorEnabled())
                .biometricsEnabled(saved.getBiometricsEnabled())
                .language(saved.getLanguage())
                .fontFamily(saved.getFontFamily())
                .textStyleFontSize(saved.getTextStyleFontSize())
                .textColor(saved.getTextColor())
                .casboxAccepted(saved.getCasboxAccepted())
                .build();
                
        return ResponseEntity.ok(ApiResponse.success(responseDto, "Settings updated successfully"));
    }

    @GetMapping("/activity-logs")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getActivityLogs(
            @RequestHeader("Authorization") String authHeader) {
        
        String token = authHeader.replace("Bearer ", "").trim();
        String identifier = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);
        
        List<com.btctech.mailapp.entity.ActivityLog> logs = userService.getActivityLogs(user);
        
        List<Map<String, Object>> result = logs.stream().map(l -> {
            Map<String, Object> map = new HashMap<>();
            map.put("activity", l.getActivity());
            map.put("details", l.getDetails());
            map.put("timestamp", l.getTimestamp().toString());
            map.put("ipAddress", l.getIpAddress());
            map.put("deviceName", l.getDeviceName());
            return map;
        }).collect(java.util.stream.Collectors.toList());
        
        return ResponseEntity.ok(ApiResponse.success(result, "Activity logs retrieved successfully"));
    }

    private User resolveAuthenticatedUser(HttpServletRequest httpRequest, String authHeader) {
        String token = null;
        if (authHeader != null && !authHeader.trim().isEmpty()) {
            token = authHeader.trim();
        } else if (httpRequest != null) {
            String header = httpRequest.getHeader("Authorization");
            if (header == null) header = httpRequest.getHeader("authorization");
            if (header != null && !header.trim().isEmpty()) {
                token = header.trim();
            }
        }

        String identifier = null;
        Long userId = null;
        if (token != null) {
            if (token.toLowerCase().startsWith("bearer ")) {
                token = token.substring(7).trim();
            }
            try {
                identifier = jwtUtil.extractEmail(token);
                userId = jwtUtil.extractUserId(token);
            } catch (Exception e) {
                log.warn("Failed to extract subject from token: {}", e.getMessage());
            }
        }

        if (identifier == null || identifier.trim().isEmpty()) {
            var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())) {
                identifier = auth.getName();
            }
        }

        if (identifier == null || identifier.trim().isEmpty()) {
            throw new com.btctech.mailapp.exception.MailSecurityException("Authentication required. Please log in again.");
        }

        User user = userService.resolveUserFromClaims(userId, identifier);
        if (user == null) {
            throw new com.btctech.mailapp.exception.MailSecurityException("User account not found");
        }
        return user;
    }

    @GetMapping("/recovery")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getRecoveryInfo(
            HttpServletRequest httpRequest,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        
        User user = resolveAuthenticatedUser(httpRequest, authHeader);
        
        boolean isEmailVerified = Boolean.TRUE.equals(user.getRecoveryEmailVerified()) || 
                (user.getRecoveryEmailVerified() == null && user.getRecoveryEmail() != null && !user.getRecoveryEmail().trim().isEmpty());
        boolean isPhoneVerified = Boolean.TRUE.equals(user.getRecoveryPhoneVerified()) || 
                (user.getRecoveryPhoneVerified() == null && user.getPhoneNumber() != null && !user.getPhoneNumber().trim().isEmpty());

        Map<String, Object> data = new HashMap<>();
        data.put("recoveryEmail", user.getRecoveryEmail());
        data.put("phoneNumber", user.getPhoneNumber());
        data.put("isRecoveryEmailVerified", isEmailVerified);
        data.put("isRecoveryPhoneVerified", isPhoneVerified);
        
        return ResponseEntity.ok(ApiResponse.success(data, "Recovery info retrieved successfully"));
    }

    @PostMapping("/recovery/send-otp")
    public ResponseEntity<ApiResponse<Void>> sendRecoveryOtp(
            HttpServletRequest httpRequest,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody(required = false) com.btctech.mailapp.dto.SendRecoveryOtpRequest request) {
        
        if (request == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Request body is required"));
        }

        User user = resolveAuthenticatedUser(httpRequest, authHeader);
        String target = request.resolveTarget();
        String contact = request.resolveContact();

        if (contact == null || contact.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Recovery email or mobile number is required"));
        }

        authService.sendRecoveryContactOtp(user, target, contact);
        return ResponseEntity.ok(ApiResponse.success(null, "Verification code sent successfully"));
    }

    @PostMapping("/recovery/verify-otp")
    public ResponseEntity<ApiResponse<Void>> verifyRecoveryOtp(
            HttpServletRequest httpRequest,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody(required = false) com.btctech.mailapp.dto.VerifyRecoveryOtpRequest request) {
        
        if (request == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Request body is required"));
        }

        User user = resolveAuthenticatedUser(httpRequest, authHeader);
        String target = request.resolveTarget();
        String contact = request.resolveContact();
        String otp = request.resolveOtp();

        if (contact == null || contact.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Recovery email or mobile number is required"));
        }
        if (otp == null || otp.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("OTP verification code is required"));
        }

        authService.verifyRecoveryContactOtp(user, target, contact, otp);
        return ResponseEntity.ok(ApiResponse.success(null, "Recovery contact verified successfully"));
    }

    @PatchMapping("/recovery")
    public ResponseEntity<ApiResponse<Void>> updateRecoveryInfo(
            HttpServletRequest httpRequest,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody com.btctech.mailapp.dto.RecoveryInfoDTO recoveryInfo) {
        
        User user = resolveAuthenticatedUser(httpRequest, authHeader);
        
        userService.updateRecoveryInfo(user, recoveryInfo.getRecoveryEmail(), recoveryInfo.getPhoneNumber());
        
        return ResponseEntity.ok(ApiResponse.success(null, "Recovery info updated successfully"));
    }

    @PatchMapping("/profile")
    public ResponseEntity<ApiResponse<Map<String, Object>>> updateProfile(
            HttpServletRequest request,
            @RequestHeader("Authorization") String authHeader,
            @RequestBody com.btctech.mailapp.dto.UserProfileDTO profileDto) {
        
        String token = authHeader.replace("Bearer ", "").trim();
        String identifier = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), identifier);
        
        User updatedUser = userService.updateProfile(user, profileDto);
        
        // Log activity
        userService.logActivity(updatedUser, "Profile Updated", "Updated personal info and contact details", 
            request.getHeader("X-Forwarded-For"), request.getHeader("X-Device-Name"));
        
        // Return updated data
        String fullName = (updatedUser.getFirstName() != null ? updatedUser.getFirstName() : "") + 
                         (updatedUser.getLastName() != null ? " " + updatedUser.getLastName() : "");
        fullName = fullName.trim();
        if (fullName.isEmpty()) fullName = updatedUser.getUsername();

        Map<String, Object> data = new HashMap<>();
        data.put("id", updatedUser.getId());
        data.put("firstName", updatedUser.getFirstName());
        data.put("lastName", updatedUser.getLastName());
        data.put("fullName", fullName);
        data.put("recoveryEmail", updatedUser.getRecoveryEmail());
        data.put("phoneNumber", updatedUser.getPhoneNumber());
        data.put("dob", updatedUser.getDob());
        data.put("nickname", updatedUser.getNickname());
        data.put("displayName", updatedUser.getDisplayName());
        data.put("gender", updatedUser.getGender());
        data.put("homeAddress", updatedUser.getHomeAddress());
        data.put("workAddress", updatedUser.getWorkAddress());
        data.put("occupation", updatedUser.getOccupation());
        data.put("bio", updatedUser.getBio());

        return ResponseEntity.ok(ApiResponse.success(data, "Profile updated successfully"));
    }

    /**
     * Recipient autocomplete endpoint
     */
    @GetMapping("/autocomplete-recipients")
    public ResponseEntity<ApiResponse<List<com.btctech.mailapp.dto.RecipientSuggestionDTO>>> autocompleteRecipients(
            @RequestParam(required = false, defaultValue = "") String query,
            @RequestParam(required = false, defaultValue = "10") int limit,
            @RequestParam(required = false, defaultValue = "") String mode,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            org.springframework.security.core.Authentication authentication) {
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
     * Lookup registered database user by exact complete email.
     */
    @GetMapping("/lookup-user")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.dto.RecipientSuggestionDTO>> lookupRecipientUser(
            @RequestParam(required = false, defaultValue = "") String email,
            org.springframework.security.core.Authentication authentication) {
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
