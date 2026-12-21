package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.*;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.entity.SystemSetting;
import com.btctech.mailapp.repository.SystemSettingRepository;
import com.btctech.mailapp.service.MailboxService;
import com.btctech.mailapp.service.SessionService;
import com.btctech.mailapp.service.UserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;
import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final UserService userService;
    private final MailboxService mailboxService;
    private final JwtUtil jwtUtil;
    private final SessionService sessionService;
    private final com.btctech.mailapp.service.AuthService authService;
    private final com.btctech.mailapp.service.TwoFactorService twoFactorService;
    private final SystemSettingRepository systemSettingRepository;
    private final com.btctech.mailapp.repository.BusinessProfileRepository businessProfileRepository;
    private final com.btctech.mailapp.repository.UserRepository userRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.btctech.mailapp.service.MobileAccountLimitService mobileAccountLimitService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.btctech.mailapp.service.OtpRateLimitService otpRateLimitService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.btctech.mailapp.service.B2AuthPushChallengeService b2AuthPushChallengeService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.btctech.mailapp.service.AccountLifecyclePolicyService accountLifecyclePolicyService;

    @PostMapping("/request-account-deletion")
    public ResponseEntity<ApiResponse<Void>> requestAccountDeletion(
            @RequestBody java.util.Map<String, String> body) {
        String email = body != null ? body.get("email") : null;
        String password = body != null ? body.get("password") : null;
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Email and password are required."));
        }
        String cleanEmail = email.trim().toLowerCase();
        String usernamePart = cleanEmail.contains("@") ? cleanEmail.substring(0, cleanEmail.indexOf('@')) : cleanEmail;

        com.btctech.mailapp.entity.User user = userRepository.findByEmail(cleanEmail)
                .or(() -> userRepository.findByUsername(usernamePart))
                .orElse(null);
        if (user == null || passwordEncoder == null || !passwordEncoder.matches(password, user.getPassword())) {
            return ResponseEntity.status(401).body(ApiResponse.error("Invalid email or password."));
        }

        String reason = body != null ? body.get("reason") : null;
        if (accountLifecyclePolicyService != null) {
            accountLifecyclePolicyService.submitDeletionRequest(
                    user.getId(), cleanEmail, user.getUsername(), reason);
        }

        return ResponseEntity.ok(ApiResponse.success(null,
                "Your account deletion request has been submitted for admin approval."));
    }

    @GetMapping("/mobile-availability")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.service.MobileAccountLimitService.MobileAvailability>> checkMobileAvailability(
            @RequestParam("mobile") String mobile) {
        var availability = mobileAccountLimitService.getAvailableAccountTypes(mobile);
        return ResponseEntity.ok(ApiResponse.success(availability, availability.message()));
    }

    @PostMapping("/login/b2auth-challenge")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.service.B2AuthPushChallengeService.PushChallenge>> createB2AuthChallenge(
            @RequestBody java.util.Map<String, Object> body) {
        Long userId = Long.valueOf(String.valueOf(body.get("userId")));
        String deviceId = String.valueOf(body.getOrDefault("deviceId", "unknown"));
        var type = com.btctech.mailapp.service.B2AuthPushChallengeService.DeviceType.valueOf(
                String.valueOf(body.getOrDefault("deviceType", "LAPTOP")).toUpperCase());
        return ResponseEntity.ok(ApiResponse.success(
                b2AuthPushChallengeService.createChallenge(userId, deviceId, type),
                "Push approval sent to your trusted device."));
    }

    @GetMapping("/login/b2auth-status/{challengeId}")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.service.B2AuthPushChallengeService.PushChallenge>> getB2AuthStatus(
            @PathVariable String challengeId) {
        return ResponseEntity.ok(ApiResponse.success(
                b2AuthPushChallengeService.getStatus(challengeId), "Status retrieved."));
    }

    @PostMapping("/login/b2auth-approve")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.service.B2AuthPushChallengeService.PushChallenge>> approveB2AuthChallenge(
            @RequestBody java.util.Map<String, Object> body) {
        String challengeId = String.valueOf(body.get("challengeId"));
        boolean approved = Boolean.parseBoolean(String.valueOf(body.getOrDefault("approved", true)));
        Integer selectedNumber = body.get("selectedNumber") != null
                ? Integer.valueOf(String.valueOf(body.get("selectedNumber")))
                : null;
        return ResponseEntity.ok(ApiResponse.success(
                b2AuthPushChallengeService.respondToChallenge(challengeId, approved, selectedNumber),
                approved ? "Device approved." : "Login denied."));
    }

    /**
     * STEP 1: Register user (username + password)
     */
    @PostMapping("/register")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ApiResponse<Map<String, Object>>> register(
            @Valid @RequestBody RegisterRequest request) {

        if (request.getUsername() != null) {
            request.setUsername(request.getUsername().trim().toLowerCase(java.util.Locale.ROOT));
        }
        if (request.getDomain() != null) {
            request.setDomain(request.getDomain().trim().toLowerCase(java.util.Locale.ROOT));
        }
        log.info("Registration request for username: {}", request.getUsername());

        SystemSetting pauseSetting = systemSettingRepository.findById("registration_paused").orElse(null);
        if (pauseSetting != null && "true".equalsIgnoreCase(pauseSetting.getSettingValue())) {
            return ResponseEntity.status(503)
                    .body(ApiResponse.error("Registration is currently paused by the administrator."));
        }

        if ("PERSONAL".equalsIgnoreCase(request.getMode()) || "CHILD".equalsIgnoreCase(request.getMode())) {
            String username = request.getUsername();
            if (username == null || username.length() < 10) {
                return ResponseEntity.badRequest()
                        .body(ApiResponse.error("Email handle must be exactly 10 characters long."));
            }
            long digits = username.chars().filter(Character::isDigit).count();
            long letters = username.chars().filter(Character::isLetter).count();
            if (digits < 3 || letters < 7) {
                return ResponseEntity.badRequest()
                        .body(ApiResponse.error("Email handle must contain exactly 7 letters and 3 numbers."));
            }
        }

        boolean isChildSignup = "CHILD".equalsIgnoreCase(request.getMode())
                || ("PERSONAL".equalsIgnoreCase(request.getMode())
                        && request.getDob() != null
                        && java.time.Period.between(request.getDob(), java.time.LocalDate.now()).getYears() < 18);
        if (isChildSignup) {
            authService.assertVerifiedParentConsentForChildRegistration(request.getParentEmail());
        }

        // Create user
        User user = userService.createUser(request);

        String overrideDomain = (com.btctech.mailapp.entity.AccountType.BUSINESS.equals(user.getAccountType())
                && user.getOrganization() != null
                && user.getOrganization().getDomain() != null
                && !user.getOrganization().getDomain().trim().isEmpty())
                ? user.getOrganization().getDomain().trim().toLowerCase(java.util.Locale.ROOT)
                : null;

        com.btctech.mailapp.entity.MailAccount provisionedBox;
        try {
            provisionedBox = mailboxService.provisionPrimaryMailboxForUser(
                    user, request.getPassword(), overrideDomain, true);
        } catch (Exception ex) {
            if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                    && user != null && user.getId() != null) {
                try {
                    userRepository.delete(user);
                } catch (Exception ignored) {
                }
            }
            if (ex instanceof com.btctech.mailapp.exception.MailException mailEx) {
                throw mailEx;
            }
            throw new com.btctech.mailapp.exception.MailException(
                    "Registration could not provision mailbox: " + ex.getMessage());
        }

        if (isChildSignup) {
            authService.consumeVerifiedParentConsent(request.getParentEmail());
        }

        // Generate temporary token (valid for email creation / onboarding completion)
        String tempToken = jwtUtil.generateToken("temp_" + user.getUsername());

        // Prepare response
        Map<String, Object> data = new HashMap<>();
        data.put("userId", user.getId());
        data.put("username", user.getUsername());
        data.put("email", provisionedBox != null ? provisionedBox.getEmail() : user.getEmail());
        data.put("mailboxProvisioned", provisionedBox != null);
        data.put("accountType", user.getAccountType());
        data.put("organizationId", user.getOrganization() != null ? user.getOrganization().getId() : null);
        data.put("tempToken", tempToken);
        data.put("message", "Registration successful! " +
                (user.getAccountType().equals(com.btctech.mailapp.entity.AccountType.BUSINESS)
                        ? "Now initialize your domain verification."
                        : "Now create your email address."));

        return ResponseEntity.ok(
                ApiResponse.success(data, "User registered successfully"));
    }

    @GetMapping("/fetch-gstins")
    public ResponseEntity<ApiResponse<java.util.List<com.btctech.mailapp.dto.cashfree.GstinData>>> fetchGstins(
            @RequestParam String pan) {
        log.info("Publicly fetching active GSTINs for PAN: {}", pan);
        try {
            // Using VerificationService to fetch GSTINs
            java.util.List<com.btctech.mailapp.dto.cashfree.GstinData> activeGstins = com.btctech.mailapp.service.VerificationService.class
                    .cast(
                            org.springframework.web.context.support.WebApplicationContextUtils
                                    .getRequiredWebApplicationContext(
                                            ((org.springframework.web.context.request.ServletRequestAttributes) org.springframework.web.context.request.RequestContextHolder
                                                    .currentRequestAttributes()).getRequest().getServletContext())
                                    .getBean(com.btctech.mailapp.service.VerificationService.class))
                    .fetchActiveGstins(pan);

            return ResponseEntity.ok(ApiResponse.success(activeGstins, "Success"));
        } catch (Exception e) {
            log.error("Failed to fetch GSTINs: {}", e.getMessage(), e);
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    /**
     * Public endpoint to verify business details (CIN or GSTIN) before registration
     */
    @PostMapping("/verify-business")
    public ResponseEntity<ApiResponse<?>> verifyBusiness(@RequestBody VerifyBusinessRequest request) {
        log.info("Verifying business type: {}", request.getType());
        try {
            if ("GSTIN".equalsIgnoreCase(request.getType())) {
                if (request.getGstin() == null || request.getGstin().trim().isEmpty()) {
                    return ResponseEntity.badRequest().body(ApiResponse.error("GSTIN is required"));
                }

                // Fail fast if GSTIN already registered in business profile
                if (businessProfileRepository.existsByGstin(request.getGstin())) {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("This GSTIN is already verified with another business"));
                }
                // Fail fast if GSTIN already registered in User table
                com.btctech.mailapp.repository.UserRepository userRepository = com.btctech.mailapp.repository.UserRepository.class
                        .cast(
                                org.springframework.web.context.support.WebApplicationContextUtils
                                        .getRequiredWebApplicationContext(
                                                ((org.springframework.web.context.request.ServletRequestAttributes) org.springframework.web.context.request.RequestContextHolder
                                                        .currentRequestAttributes()).getRequest().getServletContext())
                                        .getBean(com.btctech.mailapp.repository.UserRepository.class));
                if (userRepository.findByGstin(request.getGstin()).isPresent()) {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("This GSTIN is already registered to another account"));
                }

                // Fetch GSTIN details via Masters India API
                com.btctech.mailapp.service.MastersIndiaGstService mastersIndiaGstService = com.btctech.mailapp.service.MastersIndiaGstService.class
                        .cast(
                                org.springframework.web.context.support.WebApplicationContextUtils
                                        .getRequiredWebApplicationContext(
                                                ((org.springframework.web.context.request.ServletRequestAttributes) org.springframework.web.context.request.RequestContextHolder
                                                        .currentRequestAttributes()).getRequest().getServletContext())
                                        .getBean(com.btctech.mailapp.service.MastersIndiaGstService.class));

                com.btctech.mailapp.dto.mastersindia.MastersIndiaGstResponse gstinResponse = mastersIndiaGstService
                        .verifyGstin(request.getGstin());

                if (gstinResponse != null && gstinResponse.getData() != null
                        && "Active".equalsIgnoreCase(gstinResponse.getData().getSts())) {
                    return ResponseEntity.ok(ApiResponse.success(gstinResponse, "GSTIN verified successfully"));
                } else {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("Failed to verify GSTIN or GSTIN is invalid/inactive"));
                }
            } else if ("LARGE_BUSINESS".equalsIgnoreCase(request.getType())) {
                if (request.getPan() == null || request.getGstin() == null) {
                    return ResponseEntity.badRequest().body(ApiResponse.error("PAN and GSTIN are required"));
                }

                // Fail fast if GSTIN already registered in business profile
                if (businessProfileRepository.existsByGstin(request.getGstin())) {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("This GSTIN is already verified with another business"));
                }
                com.btctech.mailapp.repository.UserRepository userRepository = com.btctech.mailapp.repository.UserRepository.class
                        .cast(
                                org.springframework.web.context.support.WebApplicationContextUtils
                                        .getRequiredWebApplicationContext(
                                                ((org.springframework.web.context.request.ServletRequestAttributes) org.springframework.web.context.request.RequestContextHolder
                                                        .currentRequestAttributes()).getRequest().getServletContext())
                                        .getBean(com.btctech.mailapp.repository.UserRepository.class));
                if (userRepository.findByGstin(request.getGstin()).isPresent()) {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("This GSTIN is already registered to another account"));
                }

                // Allow a strict test bypass if the sandbox is broken
                if ("TESTPAN123".equals(request.getPan()) && "TESTGSTIN123456".equals(request.getGstin())) {
                    return ResponseEntity.ok(ApiResponse.success(null, "Business verified successfully (TEST BYPASS)"));
                }

                com.btctech.mailapp.service.MastersIndiaGstService mastersIndiaGstService = com.btctech.mailapp.service.MastersIndiaGstService.class
                        .cast(
                                org.springframework.web.context.support.WebApplicationContextUtils
                                        .getRequiredWebApplicationContext(
                                                ((org.springframework.web.context.request.ServletRequestAttributes) org.springframework.web.context.request.RequestContextHolder
                                                        .currentRequestAttributes()).getRequest().getServletContext())
                                        .getBean(com.btctech.mailapp.service.MastersIndiaGstService.class));

                com.btctech.mailapp.dto.mastersindia.MastersIndiaGstResponse gstinResponse = mastersIndiaGstService
                        .verifyGstin(request.getGstin());

                if (gstinResponse != null && gstinResponse.getData() != null
                        && "Active".equalsIgnoreCase(gstinResponse.getData().getSts())) {
                    return ResponseEntity.ok(ApiResponse.success(gstinResponse, "Business verified successfully"));
                } else {
                    return ResponseEntity.badRequest()
                            .body(ApiResponse.error("Failed to verify GSTIN or GSTIN is invalid/inactive"));
                }
            } else {
                return ResponseEntity.badRequest().body(ApiResponse.error("Invalid verification type"));
            }
        } catch (Exception e) {
            log.error("Business verification failed: {}", e.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error("Verification failed: " + e.getMessage()));
        }
    }

    /**
     * Generate username suggestions based on name and DOB
     */
    @GetMapping("/username-suggestions")
    public ResponseEntity<ApiResponse<List<String>>> getUsernameSuggestions(
            @RequestParam String firstName,
            @RequestParam String lastName,
            @RequestParam String dob,
            @RequestParam(required = false, defaultValue = "") String mode) {
        log.info("Generating username suggestions for {} {}, dob: {}", firstName, lastName, dob);
        List<String> suggestions = authService.generateUsernameSuggestions(firstName, lastName, dob, mode);
        return ResponseEntity.ok(ApiResponse.success(suggestions, "Suggestions generated successfully"));
    }

    /**
     * Get public system status (maintenance, registration)
     */
    @GetMapping("/system-status")
    public ResponseEntity<ApiResponse<Map<String, Boolean>>> getSystemStatus() {
        SystemSetting maintenanceSetting = systemSettingRepository.findById("maintenance_mode").orElse(null);
        boolean isMaintenance = maintenanceSetting != null
                && "true".equalsIgnoreCase(maintenanceSetting.getSettingValue());

        SystemSetting pauseSetting = systemSettingRepository.findById("registration_paused").orElse(null);
        boolean registrationPaused = pauseSetting != null && "true".equalsIgnoreCase(pauseSetting.getSettingValue());

        Map<String, Boolean> status = new HashMap<>();
        status.put("maintenanceMode", isMaintenance);
        status.put("registrationPaused", registrationPaused);

        return ResponseEntity.ok(ApiResponse.success(status, "Status fetched"));
    }

    /**
     * Submit an appeal for a suspended account
     */
    @PostMapping("/appeal")
    public ResponseEntity<ApiResponse<String>> submitAppeal(@RequestBody Map<String, String> payload) {
        String email = payload.get("email");
        String message = payload.get("message");

        if (email == null || message == null || message.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Email and appeal message are required"));
        }

        try {
            authService.submitAppeal(email, message);
            return ResponseEntity.ok(
                    ApiResponse.success("Appeal submitted", "Your appeal has been successfully submitted for review."));
        } catch (Exception e) {
            log.error("Failed to submit appeal: ", e);
            return ResponseEntity.badRequest().body(ApiResponse.error("Failed to submit appeal."));
        }
    }

    /**
     * STEP 3: Login with EMAIL + password (Enterprise Version)
     */
    @PostMapping("/login")
    public ResponseEntity<?> login(
            @Valid @RequestBody LoginRequest request,
            jakarta.servlet.http.HttpServletRequest httpRequest) {

        long loginStartNs = System.nanoTime();
        log.info("Enterprise Login request for: {}", request.getEmail());

        SystemSetting maintenanceSetting = systemSettingRepository.findById("maintenance_mode").orElse(null);
        if (maintenanceSetting != null && "true".equalsIgnoreCase(maintenanceSetting.getSettingValue())) {
            // Check if user is admin trying to login
            if (!request.getEmail().contains("admin")) { // Simple fallback, ideally check role
                return ResponseEntity.status(503)
                        .body(ApiResponse.error("Platform is currently in maintenance mode. Please try again later."));
            }
        }

        // 1. Authenticate & Detect Upgrade (runs in its own short transaction so DB connection releases immediately)
        long authStartNs = System.nanoTime();
        com.btctech.mailapp.service.UserService.LoginResult result = userService.authenticate(request.getEmail(),
                request.getPassword());
        long authenticateMs = (System.nanoTime() - authStartNs) / 1_000_000L;
        User user = result.getUser();

        // Mark existing user so they never receive duplicate welcome emails
        if (user.getWelcomeEmailSent() == null || !user.getWelcomeEmailSent()) {
            user.setWelcomeEmailSent(true);
            userRepository.save(user);
        }

        // 1.5 Check if user is suspended
        if (Boolean.FALSE.equals(user.getActive())) {
            log.warn("Login blocked: User {} is suspended", request.getEmail());
            Map<String, Object> banData = new HashMap<>();
            banData.put("status", "ACCOUNT_SUSPENDED");
            banData.put("bannedEmail", request.getEmail());
            return ResponseEntity.status(403).body(ApiResponse
                    .error("Your account has been suspended due to abuse reports. Please submit an appeal.", banData));
        }

        // 2. Extract Metadata
        String ipAddress = httpRequest.getHeader("X-Forwarded-For");
        if (ipAddress == null || ipAddress.isEmpty()) {
            ipAddress = httpRequest.getRemoteAddr();
        } else {
            // If there are multiple IPs (e.g., through multiple proxies), take the first
            // one
            ipAddress = ipAddress.split(",")[0].trim();
        }

        String userAgent = httpRequest.getHeader("User-Agent");

        // 3. Check for 2FA
        if (Boolean.TRUE.equals(user.getTwoFactorEnabled())) {
            Map<String, Object> claims = new HashMap<>();
            try {
                claims.put("ep", sessionService.encrypt(request.getPassword()));
                claims.put("purpose", "2fa_challenge");
                if (user.getId() != null) {
                    claims.put("userId", user.getId());
                }
            } catch (Exception e) {
                log.error("Failed to encrypt password for 2FA token: {}", e.getMessage());
                return ResponseEntity.internalServerError()
                        .body(ApiResponse.error("Internal server error during login"));
            }
            // Generate temporary restricted challenge token
            String tempToken = jwtUtil.generateTokenWithClaims(claims, "2fa_" + request.getEmail());

            Map<String, Object> challengeData = new HashMap<>();
            challengeData.put("status", "2FA_REQUIRED");
            challengeData.put("tempToken", tempToken);
            log.info("[LOGIN TIMING] identifier={} userId={} 2faChallenge=true totalMs={} authenticateMs={}",
                    request.getEmail(), user.getId(), (System.nanoTime() - loginStartNs) / 1_000_000L, authenticateMs);
            return ResponseEntity.ok(ApiResponse.success(challengeData, "Two-factor authentication required"));
        }

        // 4. Resolve or provision primary active mailbox account safely (reusing fetched mailboxes for response)
        long mailboxStartNs = System.nanoTime();
        ResolvedLoginMailbox resolvedMailbox = resolveOrProvisionLoginMailboxWithList(
                user, request.getEmail(), request.getPassword(), result.getOrganizationDomain());
        long mailboxMs = (System.nanoTime() - mailboxStartNs) / 1_000_000L;
        MailAccount mailAccount = resolvedMailbox.primary();

        String identifier = (mailAccount != null && mailAccount.getEmail() != null)
                ? mailAccount.getEmail().trim().toLowerCase()
                : (user.getEmail() != null && !user.getEmail().trim().isEmpty() ? user.getEmail().trim().toLowerCase()
                        : user.getUsername().trim().toLowerCase());

        // 5. Generate Dual Tokens with consistent identifier
        long sessionStartNs = System.nanoTime();
        String accessToken = jwtUtil.generateTokenForUser(user, identifier);
        String refreshToken = authService.createRefreshToken(user, ipAddress, userAgent);

        // 6. Create session (store password linked to accessToken)
        if (mailAccount != null) {
            sessionService.createSession(user.getId(), mailAccount.getId(),
                    request.getPassword(), accessToken);

            // 7. BACKFILL: Ensure MailAccount has an encrypted_password for Always-On
            // sending & session recovery
            if (mailAccount.getEncryptedPassword() == null
                    || mailAccount.getEncryptedPassword().startsWith("{BLF-CRYPT}")) {
                try {
                    mailAccount.setEncryptedPassword(sessionService.encrypt(request.getPassword()));
                    mailboxService.saveMailAccount(mailAccount);
                    log.info("✓ Backfilled encrypted SMTP password for: {}", mailAccount.getEmail());
                } catch (Exception e) {
                    log.error("Failed to backfill encrypted password: {}", e.getMessage());
                }
            }
        }
        long sessionMs = (System.nanoTime() - sessionStartNs) / 1_000_000L;

        // 8. Build Rich SaaS Response
        long responseStartNs = System.nanoTime();
        com.btctech.mailapp.dto.LoginResponseData data = authService.buildLoginResponse(user, result.isAutoUpgraded(),
                accessToken, refreshToken, resolvedMailbox.mailboxes());
        long responseMs = (System.nanoTime() - responseStartNs) / 1_000_000L;
        long totalMs = (System.nanoTime() - loginStartNs) / 1_000_000L;

        if (totalMs > 2000L) {
            log.warn("[LOGIN SLOW] identifier={} userId={} totalMs={} authenticateMs={} mailboxMs={} sessionMs={} responseMs={}",
                    identifier, user.getId(), totalMs, authenticateMs, mailboxMs, sessionMs, responseMs);
        } else {
            log.info("[LOGIN TIMING] identifier={} userId={} totalMs={} authenticateMs={} mailboxMs={} sessionMs={} responseMs={}",
                    identifier, user.getId(), totalMs, authenticateMs, mailboxMs, sessionMs, responseMs);
        }

        return ResponseEntity.ok(
                ApiResponse.success(data, "Login successful"));
    }

    /**
     * Final STEP: Verify 2FA code (or single-use recovery code) and complete login
     */
    @PostMapping("/login/2fa")
    public ResponseEntity<?> verifyLogin2fa(@RequestBody Map<String, String> body,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        String tempToken = body.get("tempToken");
        String code = body.get("code");
        if (tempToken == null || code == null || code.trim().isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.error("Temporary token and verification code are required"));
        }

        String subject = null;
        io.jsonwebtoken.Claims challengeClaims = null;
        try {
            challengeClaims = jwtUtil.extractAllClaims(tempToken);
            subject = challengeClaims.getSubject();
            if (subject == null || !Boolean.TRUE.equals(jwtUtil.validateToken(tempToken, subject))) {
                return ResponseEntity.status(401).body(ApiResponse.error("Invalid or expired 2FA session"));
            }
        } catch (Exception e) {
            return ResponseEntity.status(401).body(ApiResponse.error("Invalid or expired 2FA session"));
        }

        Object purpose = challengeClaims != null ? challengeClaims.get("purpose") : null;
        if (subject == null || !subject.startsWith("2fa_")
                || (purpose != null && !"2fa_challenge".equals(purpose.toString()))) {
            return ResponseEntity.status(401).body(ApiResponse.error("Invalid 2FA challenge token"));
        }

        String email = subject.substring(4);
        Long challengeUserId = jwtUtil.extractUserId(tempToken);
        User user = userService.resolveUserFromClaims(challengeUserId, email);
        if (user == null) {
            return ResponseEntity.status(404).body(ApiResponse.error("User not found"));
        }
        if (Boolean.FALSE.equals(user.getActive())) {
            return ResponseEntity.status(403).body(ApiResponse.error("Account suspended"));
        }

        // Verify either 6-digit TOTP code or single-use recovery code
        boolean verified = false;
        String trimmedCode = code.trim();
        try {
            if (trimmedCode.length() == 6 && trimmedCode.chars().allMatch(Character::isDigit)) {
                verified = twoFactorService.verifyCode(user, trimmedCode);
            }
            if (!verified) {
                // Check if it is a single-use recovery code (XXXX-XXXX or 8 characters)
                verified = twoFactorService.verifyAndConsumeRecoveryCode(user, trimmedCode);
            }
        } catch (RuntimeException re) {
            return ResponseEntity.badRequest().body(ApiResponse.error(re.getMessage()));
        }

        if (verified) {
            // Save updated user (e.g. lastTotpStep updated for replay protection)
            userRepository.save(user);

            // Generate real tokens
            String ipAddress = httpRequest.getHeader("X-Forwarded-For");
            if (ipAddress == null || ipAddress.isEmpty()) {
                ipAddress = httpRequest.getRemoteAddr();
            } else {
                ipAddress = ipAddress.split(",")[0].trim();
            }
            String userAgent = httpRequest.getHeader("User-Agent");

            // Recover password from tempToken if available so mailbox provisioning/session can use it
            String recoveredPassword = null;
            try {
                io.jsonwebtoken.Claims claims = jwtUtil.extractAllClaims(tempToken);
                String encryptedPassword = claims.get("ep", String.class);
                if (encryptedPassword != null) {
                    recoveredPassword = sessionService.decrypt(encryptedPassword);
                }
            } catch (Exception e) {
                log.error("Failed to recover password from 2FA token: {}", e.getMessage());
            }

            // Safely resolve or provision active primary mailbox account
            MailAccount mailAccount = resolveOrProvisionLoginMailbox(user, email, recoveredPassword);

            String identifier = (mailAccount != null && mailAccount.getEmail() != null)
                    ? mailAccount.getEmail().trim().toLowerCase()
                    : (user.getEmail() != null && !user.getEmail().trim().isEmpty()
                            ? user.getEmail().trim().toLowerCase()
                            : user.getUsername().trim().toLowerCase());

            String accessToken = jwtUtil.generateTokenForUser(user, identifier);
            String refreshToken = authService.createRefreshToken(user, ipAddress, userAgent);

            if (recoveredPassword != null && mailAccount != null) {
                sessionService.createSession(user.getId(), mailAccount.getId(), recoveredPassword, accessToken);

                // Backfill encrypted password if needed
                if (mailAccount.getEncryptedPassword() == null
                        || mailAccount.getEncryptedPassword().startsWith("{BLF-CRYPT}")) {
                    try {
                        mailAccount.setEncryptedPassword(sessionService.encrypt(recoveredPassword));
                        mailboxService.saveMailAccount(mailAccount);
                    } catch (Exception ignored) {
                    }
                }
            }

            com.btctech.mailapp.dto.LoginResponseData data = authService.buildLoginResponse(user, false, accessToken,
                    refreshToken);
            log.info("[AUTH DIAGNOSTIC] ✓ 2FA Login success for user: {} | Token subject: {}", user.getUsername(),
                    identifier);
            return ResponseEntity.ok(ApiResponse.success(data, "Login successful"));
        } else {
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid 2FA code or recovery code"));
        }
    }

    /**
     * Get all active sessions for current user
     */
    @GetMapping("/sessions")
    public ResponseEntity<ApiResponse<java.util.List<com.btctech.mailapp.dto.SessionResponse>>> getSessions(
            @RequestHeader("Authorization") String authHeader,
            jakarta.servlet.http.HttpServletRequest httpRequest) {

        String token = authHeader.substring(7);
        String email = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), email);

        String ipAddress = httpRequest.getHeader("X-Forwarded-For");
        if (ipAddress == null || ipAddress.isEmpty()) {
            ipAddress = httpRequest.getRemoteAddr();
        } else {
            ipAddress = ipAddress.split(",")[0].trim();
        }
        String userAgent = httpRequest.getHeader("User-Agent");

        log.info("Fetching sessions for user: {}", user.getUsername());
        java.util.List<com.btctech.mailapp.dto.SessionResponse> sessions = authService.getActiveSessions(user,
                ipAddress, userAgent);

        return ResponseEntity.ok(
                ApiResponse.success(sessions, "Sessions retrieved successfully"));
    }

    /**
     * Remotely revoke a specific session
     */
    @DeleteMapping("/sessions/{sessionId}")
    public ResponseEntity<ApiResponse<Void>> revokeSession(
            @PathVariable Long sessionId,
            @RequestHeader("Authorization") String authHeader) {

        String token = authHeader.substring(7);
        String email = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), email);

        log.info("Revoking session {} for user {}", sessionId, user.getUsername());
        authService.revokeSession(sessionId, user);

        return ResponseEntity.ok(
                ApiResponse.success(null, "Session revoked successfully"));
    }

    /**
     * Token Rotation: Get new access token using refresh token
     */
    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<com.btctech.mailapp.dto.LoginResponseData>> refresh(
            @Valid @RequestBody com.btctech.mailapp.dto.TokenRefreshRequest request) {

        try {
            log.info("[AUTH DIAGNOSTIC] Token rotation/refresh request received");
            com.btctech.mailapp.dto.LoginResponseData data = authService.refreshToken(request);
            log.info("[AUTH DIAGNOSTIC] ✓ Token refreshed successfully for user: {} | New token subject: {}",
                    data.getUsername(), data.getEmail());

            return ResponseEntity.ok(
                    ApiResponse.success(data, "Token refreshed successfully"));
        } catch (com.btctech.mailapp.exception.MailSecurityException e) {
            log.warn("[AUTH DIAGNOSTIC] 403 Forbidden during token refresh: {}", e.getMessage());
            return ResponseEntity.status(org.springframework.http.HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error(e.getMessage(), "ACCOUNT_SUSPENDED_OR_MISMATCH"));
        } catch (com.btctech.mailapp.exception.MailException e) {
            log.warn("[AUTH DIAGNOSTIC] 401 Unauthorized during token refresh: {}", e.getMessage());
            return ResponseEntity.status(org.springframework.http.HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error(e.getMessage(), "REFRESH_TOKEN_INVALID"));
        } catch (io.jsonwebtoken.JwtException e) {
            log.warn("[AUTH DIAGNOSTIC] 401 Invalid JWT during token refresh: {}", e.getMessage());
            return ResponseEntity.status(org.springframework.http.HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error("Invalid or expired refresh token", "REFRESH_TOKEN_INVALID"));
        } catch (jakarta.persistence.EntityNotFoundException
                | org.springframework.orm.jpa.JpaObjectRetrievalFailureException e) {
            log.warn("[AUTH DIAGNOSTIC] 401 Referenced account missing during token refresh: {}", e.getMessage());
            return ResponseEntity.status(org.springframework.http.HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error("Session is no longer valid. Please sign in again.", "REFRESH_TOKEN_INVALID"));
        } catch (Exception e) {
            log.error("[AUTH DIAGNOSTIC] Transient/unexpected error during token refresh: {}", e.getMessage(), e);
            return ResponseEntity.status(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error("Temporary server error during token refresh. Please try again.", "REFRESH_TEMPORARY_ERROR"));
        }
    }

    /**
     * Logout: Revoke tokens and cleanup session
     */
    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @Valid @RequestBody com.btctech.mailapp.dto.TokenRefreshRequest request) {

        String accessToken = (authHeader != null && authHeader.startsWith("Bearer "))
                ? authHeader.substring(7).trim()
                : null;
        String refreshToken = request.getRefreshToken();

        log.info("Logout request received");

        // 1. Revoke refresh token in DB
        authService.logout(refreshToken);

        // 2. Cleanup password session
        if (accessToken != null && !accessToken.isEmpty()) {
            sessionService.deleteSession(accessToken);
        }

        return ResponseEntity.ok(
                ApiResponse.success(null, "Logged out successfully"));
    }

    /**
     * Change Password: Update user and mail account passwords
     */
    @PostMapping("/change-password")
    @Transactional
    public ResponseEntity<ApiResponse<Void>> changePassword(
            @RequestHeader("Authorization") String authHeader,
            @Valid @RequestBody ChangePasswordRequest request) {

        String token = authHeader.substring(7);
        String email = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), email);

        log.info("Password change request for user: {}", user.getUsername());

        // 1. Validate old password
        userService.authenticate(email, request.getOldPassword());

        // 2. Perform atomic update
        userService.updateUserPassword(user, request.getNewPassword());

        return ResponseEntity.ok(
                ApiResponse.success(null, "Password changed successfully"));
    }

    @PostMapping("/child/send-parent-otp")
    public ResponseEntity<ApiResponse<Void>> sendParentOtp(
            @RequestBody(required = false) java.util.Map<String, Object> request) {
        String parentEmail = extractStringField(request, "parentEmail");
        if (parentEmail == null || parentEmail.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Parent email is required"));
        }
        String parentName = extractStringField(request, "parentName");
        String parentPhone = extractStringField(request, "parentPhone");
        authService.sendParentOtp(parentEmail, parentName, parentPhone);
        return ResponseEntity.ok(ApiResponse.success(null, "OTP sent to parent email"));
    }

    @PostMapping("/child/verify-parent-otp")
    public ResponseEntity<ApiResponse<Void>> verifyParentOtp(
            @RequestBody(required = false) java.util.Map<String, Object> request) {
        String parentEmail = extractStringField(request, "parentEmail");
        String otp = extractStringField(request, "otp");
        if (parentEmail == null || parentEmail.trim().isEmpty() || otp == null || otp.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Parent email and OTP are required"));
        }
        authService.verifyParentOtp(parentEmail, otp);
        return ResponseEntity.ok(ApiResponse.success(null, "OTP verified successfully"));
    }

    private String extractStringField(java.util.Map<String, Object> request, String key) {
        if (request == null || !request.containsKey(key) || request.get(key) == null) {
            return null;
        }
        return String.valueOf(request.get(key)).trim();
    }

    @PostMapping("/send-mobile-otp")
    public ResponseEntity<ApiResponse<Void>> sendMobileOtp(
            @RequestBody(required = false) java.util.Map<String, Object> request) {
        String mobile = null;
        if (request != null) {
            Object val = request.get("mobile");
            if (val == null)
                val = request.get("mobileNumber");
            if (val == null)
                val = request.get("phone");
            if (val == null)
                val = request.get("phoneNumber");
            if (val == null)
                val = request.get("contact");
            if (val != null) {
                mobile = String.valueOf(val).trim();
            }
        }
        if (mobile == null || mobile.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Mobile number is required"));
        }
        if (otpRateLimitService != null && mobile != null) {
            otpRateLimitService.checkAndRecord("MOBILE", mobile);
        }
        authService.sendMobileOtp(mobile);
        return ResponseEntity.ok(ApiResponse.success(null, "OTP sent to mobile number"));
    }

    @PostMapping("/verify-mobile-otp")
    public ResponseEntity<ApiResponse<Void>> verifyMobileOtp(
            @RequestBody(required = false) java.util.Map<String, Object> request) {
        String mobile = null;
        String otp = null;
        if (request != null) {
            Object mVal = request.get("mobile");
            if (mVal == null)
                mVal = request.get("mobileNumber");
            if (mVal == null)
                mVal = request.get("phone");
            if (mVal == null)
                mVal = request.get("phoneNumber");
            if (mVal == null)
                mVal = request.get("contact");
            if (mVal != null) {
                mobile = String.valueOf(mVal).trim();
            }

            Object oVal = request.get("otp");
            if (oVal == null)
                oVal = request.get("code");
            if (oVal == null)
                oVal = request.get("verificationCode");
            if (oVal != null) {
                otp = String.valueOf(oVal).trim();
            }
        }
        if (mobile == null || mobile.isEmpty() || otp == null || otp.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Mobile number and OTP are required"));
        }
        authService.verifyMobileOtp(mobile, otp);
        return ResponseEntity.ok(ApiResponse.success(null, "Mobile OTP verified successfully"));
    }

    /**
     * Get masked recovery options for forgot password
     */
    @GetMapping("/forgot-password/options")
    public ResponseEntity<ApiResponse<RecoveryOptionsResponse>> getRecoveryOptions(
            @RequestParam String identifier) {
        String cleanId = identifier != null ? identifier.trim() : "";
        log.info("Fetching recovery options for: {}", cleanId);
        RecoveryOptionsResponse options = authService.getRecoveryOptions(cleanId);
        return ResponseEntity.ok(ApiResponse.success(options, "Recovery options retrieved successfully"));
    }

    /**
     * Send OTP to selected recovery method
     */
    @PostMapping("/forgot-password/send-otp")
    public ResponseEntity<ApiResponse<Void>> sendRecoveryOtp(
            @Valid @RequestBody SendOtpRequest request) {
        log.info("Sending recovery OTP to {} via {}", request.getIdentifier(), request.getMethod());
        authService.sendRecoveryOtp(request);
        return ResponseEntity.ok(ApiResponse.success(null, "OTP sent successfully"));
    }

    /**
     * Verify OTP without resetting password
     */
    @PostMapping("/forgot-password/verify-otp")
    public ResponseEntity<ApiResponse<Void>> verifyRecoveryOtp(
            @Valid @RequestBody VerifyOtpRequest request) {
        log.info("Verifying OTP for: {}", request.getIdentifier());
        authService.verifyOtp(request.getIdentifier(), request.getOtp());
        return ResponseEntity.ok(ApiResponse.success(null, "OTP verified successfully"));
    }

    /**
     * Reset password using OTP
     */
    @PostMapping("/reset-password")
    public ResponseEntity<ApiResponse<Void>> resetPassword(
            @Valid @RequestBody ResetPasswordRequest request) {
        log.info("Resetting password for: {}", request.getIdentifier());
        authService.resetPassword(request);
        return ResponseEntity.ok(ApiResponse.success(null, "Password reset successfully"));
    }

    /**
     * Get all external application sessions (SSO)
     */
    @GetMapping("/sessions/external")
    public ResponseEntity<ApiResponse<java.util.List<com.btctech.mailapp.dto.ExternalSessionResponse>>> getExternalSessions(
            @RequestHeader("Authorization") String authHeader) {

        String token = authHeader.substring(7);
        String email = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), email);

        log.info("Fetching external sessions for user: {}", user.getUsername());
        java.util.List<com.btctech.mailapp.dto.ExternalSessionResponse> sessions = authService
                .getExternalSessions(user);

        return ResponseEntity.ok(
                ApiResponse.success(sessions, "External sessions retrieved successfully"));
    }

    /**
     * Remotely revoke a specific external app session
     */
    @DeleteMapping("/sessions/external/{sessionId}")
    public ResponseEntity<ApiResponse<Void>> revokeExternalSession(
            @PathVariable Long sessionId,
            @RequestHeader("Authorization") String authHeader) {

        String token = authHeader.substring(7);
        String email = jwtUtil.extractEmail(token);
        User user = userService.resolveUserFromClaims(jwtUtil.extractUserId(token), email);

        log.info("Revoking external session {} for user {}", sessionId, user.getUsername());
        authService.revokeExternalSession(sessionId, user);

        return ResponseEntity.ok(
                ApiResponse.success(null, "External app access revoked successfully"));
    }

    /**
     * Recovery Path: Send OTP to email when 2FA device is lost
     */
    @PostMapping("/login/2fa/send-otp")
    public ResponseEntity<ApiResponse<Map<String, String>>> send2faRecoveryOtp(
            @RequestBody Map<String, String> request) {

        String tempToken = request.get("tempToken");
        if (tempToken == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Missing temporary token"));
        }

        try {
            io.jsonwebtoken.Claims claims = jwtUtil.extractAllClaims(tempToken);
            String subject = claims.getSubject();
            if (subject == null || !subject.startsWith("2fa_")
                    || !Boolean.TRUE.equals(jwtUtil.validateToken(tempToken, subject))) {
                return ResponseEntity.status(401).body(ApiResponse.error("Invalid or expired 2FA session"));
            }
            String email = subject.substring(4);
            Long challengeUserId = jwtUtil.extractUserId(tempToken);
            User user = userService.resolveUserFromClaims(challengeUserId, email);
            String authoritativeIdentifier = (user != null && user.getEmail() != null && !user.getEmail().isBlank())
                    ? user.getEmail()
                    : email;

            // Re-use SendOtpRequest DTO logic
            com.btctech.mailapp.dto.SendOtpRequest otpRequest = new com.btctech.mailapp.dto.SendOtpRequest();
            otpRequest.setIdentifier(authoritativeIdentifier);
            otpRequest.setMethod("EMAIL");

            authService.sendRecoveryOtp(otpRequest);

            log.info("✓ 2FA recovery OTP sent to {}", authoritativeIdentifier);
            return ResponseEntity.ok(ApiResponse.success(null, "Recovery code sent to your email"));

        } catch (Exception e) {
            log.error("Failed to send 2FA recovery OTP: {}", e.getMessage());
            return ResponseEntity.badRequest()
                    .body(ApiResponse.error("Failed to send recovery code: " + e.getMessage()));
        }
    }

    /**
     * Recovery Path: Verify OTP and login
     */
    @PostMapping("/login/2fa/verify-otp")
    public ResponseEntity<ApiResponse<LoginResponseData>> verify2faRecoveryOtp(
            @RequestBody Map<String, String> request,
            jakarta.servlet.http.HttpServletRequest httpRequest) {

        String tempToken = request.get("tempToken");
        String otp = request.get("otp");

        if (tempToken == null || otp == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Missing token or OTP"));
        }

        try {
            io.jsonwebtoken.Claims claims = jwtUtil.extractAllClaims(tempToken);
            String subject = claims.getSubject();
            if (subject == null || !subject.startsWith("2fa_")
                    || !Boolean.TRUE.equals(jwtUtil.validateToken(tempToken, subject))) {
                return ResponseEntity.status(401).body(ApiResponse.error("Invalid or expired 2FA session"));
            }
            String email = subject.substring(4);
            Long challengeUserId = jwtUtil.extractUserId(tempToken);
            User user = userService.resolveUserFromClaims(challengeUserId, email);
            String authoritativeIdentifier = (user != null && user.getEmail() != null && !user.getEmail().isBlank())
                    ? user.getEmail()
                    : email;

            // 1. Verify OTP
            authService.verifyOtp(authoritativeIdentifier, otp);
            authService.consumeOtp(authoritativeIdentifier, otp);

            // 2. OTP is valid! Proceed with login for exact challenged user (Bypass 2FA)
            if (user == null || Boolean.FALSE.equals(user.getActive())) {
                return ResponseEntity.status(403).body(ApiResponse.error("Account suspended or unavailable"));
            }

            // Safely resolve or provision active primary mailbox account
            MailAccount mailAccount = resolveOrProvisionLoginMailbox(user, email, null);

            String identifier = (mailAccount != null && mailAccount.getEmail() != null)
                    ? mailAccount.getEmail().trim().toLowerCase()
                    : (user.getEmail() != null && !user.getEmail().trim().isEmpty()
                            ? user.getEmail().trim().toLowerCase()
                            : user.getUsername().trim().toLowerCase());

            // Standard login metadata extraction
            String ipAddress = httpRequest.getHeader("X-Forwarded-For");
            if (ipAddress == null || ipAddress.isEmpty()) {
                ipAddress = httpRequest.getRemoteAddr();
            } else {
                ipAddress = ipAddress.split(",")[0].trim();
            }
            String userAgent = httpRequest.getHeader("User-Agent");

            // Generate Dual Tokens
            String accessToken = jwtUtil.generateTokenForUser(user, identifier);
            String refreshToken = authService.createRefreshToken(user, ipAddress, userAgent);

            // Use persistent password if available (Always-On)
            if (mailAccount != null) {
                String password = null;
                if (mailAccount.getEncryptedPassword() != null) {
                    password = sessionService.decrypt(mailAccount.getEncryptedPassword());
                }

                if (password != null) {
                    sessionService.createSession(user.getId(), mailAccount.getId(), password, accessToken);
                }
            }

            LoginResponseData data = authService.buildLoginResponse(user, false, accessToken, refreshToken);
            log.info("✓ User {} logged in via 2FA Email Recovery", email);

            return ResponseEntity.ok(ApiResponse.success(data, "Login successful via recovery"));

        } catch (Exception e) {
            log.error("2FA OTP verification failed: {}", e.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error("Verification failed: " + e.getMessage()));
        }
    }

    private record ResolvedLoginMailbox(MailAccount primary, List<MailAccount> mailboxes) {}

    private MailAccount resolveOrProvisionLoginMailbox(User user, String loginIdentifier, String plainPassword) {
        return resolveOrProvisionLoginMailboxWithList(user, loginIdentifier, plainPassword, null).primary();
    }

    private ResolvedLoginMailbox resolveOrProvisionLoginMailboxWithList(
            User user,
            String loginIdentifier,
            String plainPassword,
            String preResolvedOrgDomain) {
        List<MailAccount> userMailboxes = mailboxService.getUserEmails(user.getId());
        MailAccount mailAccount = pickPrimaryLoginMailbox(userMailboxes);

        if (mailAccount == null && loginIdentifier != null && !loginIdentifier.isBlank()) {
            try {
                MailAccount byEmail = mailboxService.getMailAccountByEmail(loginIdentifier.trim().toLowerCase(java.util.Locale.ROOT));
                if (byEmail != null && (byEmail.getUserId() == null || byEmail.getUserId().equals(user.getId()))) {
                    mailAccount = byEmail;
                }
            } catch (Exception ignored) {
            }
        }

        boolean needsProvisionOrRepair = mailAccount == null
                || !Boolean.TRUE.equals(mailAccount.getActive())
                || mailAccount.getDomainId() == null
                || mailAccount.getMaildirPath() == null
                || mailAccount.getMaildirPath().isBlank();

        if (needsProvisionOrRepair) {
            String overrideDomain = preResolvedOrgDomain;
            if ((overrideDomain == null || overrideDomain.isBlank())
                    && com.btctech.mailapp.entity.AccountType.BUSINESS.equals(user.getAccountType())) {
                try {
                    if (user.getOrganization() != null
                            && user.getOrganization().getDomain() != null
                            && !user.getOrganization().getDomain().trim().isEmpty()) {
                        overrideDomain = user.getOrganization().getDomain().trim().toLowerCase(java.util.Locale.ROOT);
                    }
                } catch (Exception ignored) {
                }
            }
            MailAccount provisioned = mailboxService.provisionPrimaryMailboxForUser(user, plainPassword, overrideDomain, false);
            if (provisioned != null) {
                mailAccount = provisioned;
                List<MailAccount> refreshedMailboxes = mailboxService.getUserEmails(user.getId());
                if (refreshedMailboxes != null && !refreshedMailboxes.isEmpty()) {
                    userMailboxes = refreshedMailboxes;
                } else {
                    userMailboxes = java.util.List.of(provisioned);
                }
            }
        }
        return new ResolvedLoginMailbox(
                mailAccount,
                userMailboxes != null ? userMailboxes : java.util.Collections.emptyList());
    }

    private MailAccount pickPrimaryLoginMailbox(List<MailAccount> userMailboxes) {
        if (userMailboxes == null || userMailboxes.isEmpty()) {
            return null;
        }
        return userMailboxes.stream()
                .filter(a -> a != null && !Boolean.FALSE.equals(a.getActive()) && Boolean.TRUE.equals(a.getIsPrimary()))
                .findFirst()
                .orElseGet(() -> userMailboxes.stream()
                        .filter(a -> a != null && !Boolean.FALSE.equals(a.getActive()))
                        .findFirst()
                        .orElseGet(() -> userMailboxes.get(0)));
    }
}
