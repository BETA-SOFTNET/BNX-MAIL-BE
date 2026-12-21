package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.dto.RegisterRequest;
import com.btctech.mailapp.dto.UserProfileDTO;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.entity.UserSettings;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.UserSettingsRepository;
import com.btctech.mailapp.entity.MailAccount;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import com.btctech.mailapp.strategy.RegistrationStrategy;
import org.springframework.beans.factory.annotation.Autowired;

@Slf4j
@Service
public class UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final MailAccountRepository mailAccountRepository;
    private final UserSettingsRepository userSettingsRepository;
    private final com.btctech.mailapp.repository.ActivityLogRepository activityLogRepository;
    private final Map<String, RegistrationStrategy> registrationStrategies;
    private final SessionService sessionService;

    @Autowired(required = false)
    private MobileAccountLimitService mobileAccountLimitService;

    @Autowired(required = false)
    private AccountLifecyclePolicyService accountLifecyclePolicyService;

    @Autowired(required = false)
    private SecurityPolicyService securityPolicyService;

    @Autowired
    public UserService(UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            MailAccountRepository mailAccountRepository,
            UserSettingsRepository userSettingsRepository,
            com.btctech.mailapp.repository.ActivityLogRepository activityLogRepository,
            List<RegistrationStrategy> strategies,
            SessionService sessionService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.mailAccountRepository = mailAccountRepository;
        this.userSettingsRepository = userSettingsRepository;
        this.activityLogRepository = activityLogRepository;
        this.sessionService = sessionService;
        this.registrationStrategies = strategies.stream()
                .collect(Collectors.toMap(RegistrationStrategy::getMode, Function.identity()));
    }

    /**
     * Get or create default user settings
     */
    @Transactional
    public UserSettings getSettings(User user) {
        return userSettingsRepository.findByUserId(user.getId())
                .orElseGet(() -> {
                    try {
                        log.info("Creating new default settings for user: {}", user.getEmail());
                        UserSettings settings = UserSettings.builder()
                                .user(user)
                                .inboxNotifications(true)
                                .sentNotifications(false)
                                .starredNotifications(true)
                                .snoozedNotifications(true)
                                .soundEnabled(true)
                                .vibrationEnabled(true)
                                .themeMode("Classic")
                                .accentColor("#4F46E5")
                                .fontSize(1.0)
                                .density("Default")
                                .storageLimit(16106127360L)
                                .fontFamily("Arial")
                                .textStyleFontSize("Normal")
                                .textColor("#000000")
                                .build();
                        return userSettingsRepository.save(settings);
                    } catch (org.springframework.dao.DataIntegrityViolationException e) {
                        log.warn("Settings already exist for user {} (race condition handled)", user.getEmail());
                        return userSettingsRepository.findByUserId(user.getId())
                                .orElseThrow(() -> new MailException("Failed to retrieve or create user settings"));
                    }
                });
    }

    /**
     * Update user settings
     */
    @Transactional
    public UserSettings updateSettings(User user, UserSettings newSettings) {
        UserSettings existing = getSettings(user);

        // Update User entity for recovery info (Sync phone number)
        if (newSettings.getPhoneNumber() != null) {
            existing.setPhoneNumber(newSettings.getPhoneNumber());
            user.setPhoneNumber(newSettings.getPhoneNumber());
            userRepository.save(user);
        }

        if (newSettings.getLocation() != null)
            existing.setLocation(newSettings.getLocation());
        if (newSettings.getJobTitle() != null)
            existing.setJobTitle(newSettings.getJobTitle());

        if (newSettings.getInboxNotifications() != null)
            existing.setInboxNotifications(newSettings.getInboxNotifications());
        if (newSettings.getSentNotifications() != null)
            existing.setSentNotifications(newSettings.getSentNotifications());
        if (newSettings.getStarredNotifications() != null)
            existing.setStarredNotifications(newSettings.getStarredNotifications());
        if (newSettings.getSnoozedNotifications() != null)
            existing.setSnoozedNotifications(newSettings.getSnoozedNotifications());
        if (newSettings.getSoundEnabled() != null)
            existing.setSoundEnabled(newSettings.getSoundEnabled());
        if (newSettings.getVibrationEnabled() != null)
            existing.setVibrationEnabled(newSettings.getVibrationEnabled());
        if (newSettings.getQuietHoursEnabled() != null)
            existing.setQuietHoursEnabled(newSettings.getQuietHoursEnabled());
        if (newSettings.getQuietHoursStart() != null)
            existing.setQuietHoursStart(newSettings.getQuietHoursStart());
        if (newSettings.getQuietHoursEnd() != null)
            existing.setQuietHoursEnd(newSettings.getQuietHoursEnd());

        if (newSettings.getThemeMode() != null)
            existing.setThemeMode(newSettings.getThemeMode());
        if (newSettings.getAccentColor() != null)
            existing.setAccentColor(newSettings.getAccentColor());
        if (newSettings.getFontSize() != null)
            existing.setFontSize(newSettings.getFontSize());
        if (newSettings.getDensity() != null)
            existing.setDensity(newSettings.getDensity());
        if (newSettings.getWallpaper() != null)
            existing.setWallpaper(newSettings.getWallpaper());
        if (newSettings.getUndoSendDelay() != null)
            existing.setUndoSendDelay(newSettings.getUndoSendDelay());
        if (newSettings.getSpellingCheckEnabled() != null)
            existing.setSpellingCheckEnabled(newSettings.getSpellingCheckEnabled());
        if (newSettings.getGrammarCheckEnabled() != null)
            existing.setGrammarCheckEnabled(newSettings.getGrammarCheckEnabled());
        if (newSettings.getAutoCorrectEnabled() != null)
            existing.setAutoCorrectEnabled(newSettings.getAutoCorrectEnabled());
        if (newSettings.getSmartComposeEnabled() != null)
            existing.setSmartComposeEnabled(newSettings.getSmartComposeEnabled());

        // Maintain 2FA synchronization strictly from the authoritative User entity
        existing.setTwoFactorEnabled(Boolean.TRUE.equals(user.getTwoFactorEnabled()));
        if (newSettings.getBiometricsEnabled() != null)
            existing.setBiometricsEnabled(newSettings.getBiometricsEnabled());
        if (newSettings.getLanguage() != null)
            existing.setLanguage(newSettings.getLanguage());
        if (newSettings.getReadingPaneMode() != null)
            existing.setReadingPaneMode(newSettings.getReadingPaneMode());
        if (newSettings.getFontFamily() != null)
            existing.setFontFamily(newSettings.getFontFamily());
        if (newSettings.getTextStyleFontSize() != null)
            existing.setTextStyleFontSize(newSettings.getTextStyleFontSize());
        if (newSettings.getTextColor() != null)
            existing.setTextColor(newSettings.getTextColor());
        if (newSettings.getCasboxAccepted() != null) {
            if (existing.getCasboxAccepted() == null) {
                existing.setCasboxAccepted(new java.util.ArrayList<>());
            }
            existing.getCasboxAccepted().clear();
            existing.getCasboxAccepted().addAll(newSettings.getCasboxAccepted());
        }

        return userSettingsRepository.save(existing);
    }

    /**
     * Reset ONLY the wallpaper preference to the application's default value for
     * the user.
     */
    @Transactional
    public UserSettings resetWallpaper(User user) {
        UserSettings existing = getSettings(user);
        existing.setWallpaper("default");
        return userSettingsRepository.save(existing);
    }

    /**
     * Update User recovery info
     */
    @Transactional
    public void updateRecoveryInfo(User user, String recoveryEmail, String phoneNumber) {
        if (recoveryEmail != null && !recoveryEmail.trim().isEmpty()) {
            String cleanEmail = recoveryEmail.trim().toLowerCase();
            if (!cleanEmail.equalsIgnoreCase(user.getRecoveryEmail())) {
                user.setRecoveryEmail(cleanEmail);
                user.setRecoveryEmailVerified(false);
            }
        }
        if (phoneNumber != null && !phoneNumber.trim().isEmpty()) {
            String cleanPhone = phoneNumber.replaceAll("[^0-9]", "");
            cleanPhone = cleanPhone.length() > 10 ? cleanPhone.substring(cleanPhone.length() - 10) : cleanPhone;
            if (!cleanPhone.equals(user.getPhoneNumber())) {
                user.setPhoneNumber(cleanPhone);
                user.setRecoveryPhoneVerified(false);
                UserSettings settings = getSettings(user);
                settings.setPhoneNumber(cleanPhone);
                userSettingsRepository.save(settings);
            }
        }
        userRepository.save(user);
        log.info("✓ Recovery info updated for user: {}", user.getUsername());
    }

    @Transactional
    public void markRecoveryEmailVerified(User user, String verifiedEmail) {
        user.setRecoveryEmail(verifiedEmail.trim().toLowerCase());
        user.setRecoveryEmailVerified(true);
        userRepository.save(user);
        log.info("✓ Recovery email verified and saved for user: {}", user.getUsername());
    }

    @Transactional
    public void markRecoveryPhoneVerified(User user, String verifiedPhone) {
        String cleanPhone = verifiedPhone.replaceAll("[^0-9]", "");
        cleanPhone = cleanPhone.length() > 10 ? cleanPhone.substring(cleanPhone.length() - 10) : cleanPhone;
        user.setPhoneNumber(cleanPhone);
        user.setRecoveryPhoneVerified(true);
        UserSettings settings = getSettings(user);
        settings.setPhoneNumber(cleanPhone);
        userSettingsRepository.save(settings);
        userRepository.save(user);
        log.info("✓ Recovery phone verified and saved for user: {}", user.getUsername());
    }

    /**
     * Log user activity
     */
    @Transactional
    public void logActivity(User user, String activity, String details, String ipAddress, String deviceName) {
        com.btctech.mailapp.entity.ActivityLog logEntry = com.btctech.mailapp.entity.ActivityLog.builder()
                .user(user)
                .activity(activity)
                .details(details)
                .ipAddress(ipAddress)
                .deviceName(deviceName)
                .build();
        activityLogRepository.save(logEntry);
        log.info("Activity logged for {}: {}", user.getUsername(), activity);
    }

    public List<com.btctech.mailapp.entity.ActivityLog> getActivityLogs(User user) {
        return activityLogRepository.findTop20ByUserIdOrderByTimestampDesc(user.getId());
    }

    /**
     * Validate username
     */
    public void validateUsername(String username) {
        if (userRepository.existsByUsername(username)) {
            throw new MailException("Username already exists");
        }

        if (!username.equals(username.toLowerCase())) {
            throw new MailException("Username must be lowercase");
        }

        if (!username.matches("^[a-z0-9._-]+$")) {
            throw new MailException(
                    "Username can only contain lowercase letters, numbers, dots, hyphens and underscores");
        }
    }

    /**
     * Enforces Standard ID format (at least 7 letters and 3 numbers)
     * or Primary Business handle rules (derived from PAN name, blocking generic short names).
     */
    public void validateAccountUsernameFormat(String username, AccountType accountType, boolean isPrimary) {
        validateUsername(username);
        if (accountType == AccountType.BUSINESS && isPrimary) {
            if (isBlockedGenericShortHandle(username)) {
                throw new MailException(
                        "Generic or short business handles are not allowed. Use your company PAN name.",
                        "INVALID_BUSINESS_HANDLE");
            }
            return;
        }
        long letters = username.chars().filter(Character::isLetter).count();
        long digits = username.chars().filter(Character::isDigit).count();
        if (letters < 7 || digits < 3) {
            throw new MailException(
                    "Standard ID must contain at least 7 letters and 3 numbers (e.g., rahulkm123).",
                    "INVALID_USERNAME_FORMAT");
        }
    }

    public static String generateBusinessHandleFromPanName(String panName) {
        if (panName == null || panName.trim().isEmpty()) {
            return "";
        }
        String cleaned = panName.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("\\b(private\\s+limited|pvt\\.?\\s*ltd\\.?|limited|ltd\\.?|llp|inc\\.?|corp\\.?)\\b", " ")
                .replaceAll("[^a-z0-9]", "");
        return cleaned;
    }

    public static boolean isBlockedGenericShortHandle(String handle) {
        if (handle == null || handle.length() < 6) {
            return true;
        }
        return java.util.Set.of("beta", "test", "admin", "info", "mail", "company", "business", "support", "office")
                .contains(handle.toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * Create user using strategies
     */
    @Transactional
    public User createUser(RegisterRequest request) {
        validateUsername(request.getUsername());

        RegistrationStrategy strategy = registrationStrategies.get(request.getMode().toUpperCase());
        if (strategy == null) {
            throw new MailException("Unsupported registration mode: " + request.getMode());
        }

        if (mobileAccountLimitService != null) {
            AccountType reqType = "BUSINESS".equalsIgnoreCase(request.getMode())
                    ? AccountType.BUSINESS
                    : ("CHILD".equalsIgnoreCase(request.getMode()) ? AccountType.CHILD : AccountType.PUBLIC);
            if (accountLifecyclePolicyService != null) {
                accountLifecyclePolicyService.validateHandleAvailableForPublic(request.getUsername(), reqType);
            }
            boolean isPrimaryRequest = reqType == AccountType.CHILD
                    || ("BUSINESS".equalsIgnoreCase(request.getMode()) && "primary".equalsIgnoreCase(request.getBusinessFlow()))
                    || (reqType == AccountType.PUBLIC && Boolean.TRUE.equals(request.getIsPrimary()));
            mobileAccountLimitService.validateAccountCreation(
                    request.getPhoneNumber(), reqType, isPrimaryRequest, request.getGstin(), request.getParentUserId());
        }

        User created = strategy.register(request);
        if (mobileAccountLimitService != null) {
            mobileAccountLimitService.initializeTrialIfSecondary(created);
            userRepository.save(created);
        }
        return created;
    }

    /**
     * Auth Result DTO
     */
    @lombok.Data
    @lombok.AllArgsConstructor
    public static class LoginResult {
        private User user;
        private boolean autoUpgraded;
        private String organizationDomain;

        public LoginResult(User user, boolean autoUpgraded) {
            this(user, autoUpgraded, null);
        }
    }

    /**
     * Authenticate user by email
     */
    @Transactional
    public LoginResult authenticate(String email, String password) {
        long authStartNs = System.nanoTime();
        if (securityPolicyService != null && email != null) {
            securityPolicyService.checkLockout(email.trim(), java.time.Instant.now());
        }
        if (email == null || email.trim().isEmpty() || password == null) {
            log.warn("[AUTH DIAGNOSTIC] Rejected authentication: email or password is null/empty");
            throw new MailException("Invalid credentials");
        }
        String cleanEmail = email.trim();
        String lowerEmail = cleanEmail.toLowerCase(java.util.Locale.ROOT);
        String usernamePart = cleanEmail.contains("@")
                ? cleanEmail.substring(0, cleanEmail.indexOf('@')).trim()
                : cleanEmail;
        String domainPart = cleanEmail.contains("@")
                ? lowerEmail.substring(lowerEmail.indexOf('@') + 1).trim()
                : "";

        log.info("[AUTH DIAGNOSTIC] Authenticating identifier: '{}', usernamePart: '{}'", cleanEmail, usernamePart);

        List<User> tier1MailOwners = resolveTier1MailAccountOwners(cleanEmail, lowerEmail);
        User user = null;

        // Fast path: when a Tier 1 MailAccount owner directly owns the login identifier and passes password check,
        // avoid redundant Tier 2-4 / username / recovery / mislinked-owner DB queries.
        for (User owner : tier1MailOwners) {
            if (isDirectlyOwnedByUser(owner, cleanEmail, usernamePart, domainPart)
                    && matchesUserOrMailboxPassword(owner, cleanEmail, lowerEmail, password)) {
                user = owner;
                break;
            }
        }

        if (user == null) {
            List<User> candidates = resolveLoginCandidates(cleanEmail, lowerEmail, usernamePart, domainPart, tier1MailOwners);

            if (candidates.isEmpty()) {
                log.warn("[AUTH DIAGNOSTIC] User lookup failed for identifier: '{}', usernamePart: '{}'", cleanEmail,
                        usernamePart);
                throw new MailException("Invalid credentials");
            }

            // If Tier 1 matched only a mislinked MailAccount owner while a direct User owner exists without mailboxes,
            // prevent the mislinked owner's password from authenticating and allow recovery only with the true owner's password.
            User mislinkedShadowOwner = detectMislinkedDirectOwner(cleanEmail, usernamePart, domainPart, tier1MailOwners);
            if (mislinkedShadowOwner != null) {
                user = attemptMislinkedMailboxRecovery(cleanEmail, lowerEmail, usernamePart, domainPart, password,
                        tier1MailOwners, true);
                if (user == null) {
                    log.warn("[AUTH DIAGNOSTIC] Password verification failed for identifier: '{}'", cleanEmail);
                    throw new MailException("Invalid credentials");
                }
            }

            if (user == null) {
                user = candidates.stream()
                        .filter(candidate -> matchesUserOrMailboxPassword(candidate, cleanEmail, lowerEmail, password))
                        .findFirst()
                        .orElse(null);

                if (user != null && !tier1MailOwners.isEmpty() && !containsUser(tier1MailOwners, user)) {
                    reassignMislinkedMailbox(cleanEmail, lowerEmail, password, user, tier1MailOwners);
                }
            }

            if (user == null) {
                user = attemptMislinkedMailboxRecovery(cleanEmail, lowerEmail, usernamePart, domainPart, password,
                        candidates, false);
            }

            if (user == null) {
                User primaryCandidate = candidates.get(0);
                log.warn("[AUTH DIAGNOSTIC] Password verification failed for user id={}", primaryCandidate.getId());
                throw new MailException("Invalid credentials");
            }
        }

        log.info("[AUTH DIAGNOSTIC] User found: id={}, username='{}', email='{}', active={}, accountType={}",
                user.getId(), user.getUsername(), user.getEmail(), user.getActive(), user.getAccountType());

        // Auto-heal ONLY when user.email is missing; preserve existing @btctech.shop or legacy mailbox bindings
        if (user.getEmail() == null || user.getEmail().trim().isEmpty()) {
            String healedUserEmail = null;
            if (user.getId() != null) {
                List<MailAccount> existingAccounts = mailAccountRepository.findByUserId(user.getId());
                if (existingAccounts != null && !existingAccounts.isEmpty()) {
                    MailAccount preferred = existingAccounts.stream()
                            .filter(a -> a != null && !Boolean.FALSE.equals(a.getActive()) && Boolean.TRUE.equals(a.getIsPrimary()))
                            .findFirst()
                            .orElseGet(() -> existingAccounts.stream()
                                    .filter(a -> a != null && !Boolean.FALSE.equals(a.getActive()))
                                    .findFirst()
                                    .orElse(existingAccounts.get(0)));
                    if (preferred != null && preferred.getEmail() != null && !preferred.getEmail().trim().isEmpty()) {
                        healedUserEmail = preferred.getEmail().trim().toLowerCase(java.util.Locale.ROOT);
                    }
                }
            }
            if (healedUserEmail == null) {
                healedUserEmail = buildCanonicalEmailForUser(user);
            }
            if (healedUserEmail != null && userRepository.findFirstByEmailIgnoreCase(healedUserEmail).isEmpty()) {
                user.setEmail(healedUserEmail);
                userRepository.save(user);
                log.info("[AUTH DIAGNOSTIC] Auto-healed missing User {} email to {}", user.getId(), user.getEmail());
            }
        }

        boolean autoUpgraded = false;

        // AUTO-UPGRADE: CHILD to PUBLIC if 18+
        if (user.getAccountType() == AccountType.CHILD && user.getDob() != null) {
            int age = Period.between(user.getDob(), LocalDate.now()).getYears();
            if (age >= 18) {
                log.info("Auto-upgrading user {} from CHILD to PUBLIC (Age: {})", user.getUsername(), age);
                user.setAccountType(AccountType.PUBLIC);
                user.setRole("PUBLIC_USER");
                user.setApproved(true);
                autoUpgraded = true;
            }
        }

        // Update last login
        user.setLastLogin(LocalDateTime.now());
        userRepository.save(user);

        // Pre-resolve lazy organization domain while Hibernate transaction is active
        String organizationDomain = user.getAccountType() == AccountType.BUSINESS
                ? getOrganizationDomain(user)
                : null;

        long authMs = (System.nanoTime() - authStartNs) / 1_000_000L;
        if (authMs > 1000L) {
            log.warn("[AUTH SLOW] authenticate completed for userId={} identifier='{}' in {}ms",
                    user.getId(), cleanEmail, authMs);
        } else {
            log.info("User authenticated: {} ({}ms)", email, authMs);
        }
        return new LoginResult(user, autoUpgraded, organizationDomain);
    }

    private List<User> resolveTier1MailAccountOwners(String cleanEmail, String lowerEmail) {
        java.util.Map<Long, User> byId = new java.util.LinkedHashMap<>();
        List<User> noIdFallbacks = new java.util.ArrayList<>();

        // Primary single-query case-insensitive JOIN lookup (loads User + Organization in one round trip)
        for (User u : safeList(() -> userRepository.findAllByMailAccountEmailIgnoreCase(lowerEmail))) {
            addCandidate(byId, noIdFallbacks, u);
        }
        if (byId.isEmpty() && noIdFallbacks.isEmpty() && !lowerEmail.equals(cleanEmail)) {
            for (User u : safeList(() -> userRepository.findAllByMailAccountEmailIgnoreCase(cleanEmail))) {
                addCandidate(byId, noIdFallbacks, u);
            }
        }
        if (!byId.isEmpty() || !noIdFallbacks.isEmpty()) {
            return combineCandidates(byId, noIdFallbacks);
        }

        // Progressive compatibility fallbacks for legacy query stubs or partial indexes
        safeOptional(() -> userRepository.findByEmail(cleanEmail)).ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
        if (!lowerEmail.equals(cleanEmail)) {
            safeOptional(() -> userRepository.findByEmail(lowerEmail))
                    .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
        }
        if (byId.isEmpty() && noIdFallbacks.isEmpty()) {
            safeOptional(() -> userRepository.findByMailAccountEmailIgnoreCase(cleanEmail))
                    .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
            if (!lowerEmail.equals(cleanEmail)) {
                safeOptional(() -> userRepository.findByMailAccountEmailIgnoreCase(lowerEmail))
                        .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
            }
        }
        if (!byId.isEmpty() || !noIdFallbacks.isEmpty()) {
            return combineCandidates(byId, noIdFallbacks);
        }

        java.util.List<MailAccount> matchingAccounts = new java.util.ArrayList<>(
                safeList(() -> mailAccountRepository.findAllByEmailIgnoreCase(lowerEmail)));
        if (matchingAccounts.isEmpty() && !lowerEmail.equals(cleanEmail)) {
            matchingAccounts.addAll(safeList(() -> mailAccountRepository.findAllByEmailIgnoreCase(cleanEmail)));
        }
        if (matchingAccounts.isEmpty()) {
            safeOptional(() -> mailAccountRepository.findByEmail(cleanEmail)).ifPresent(matchingAccounts::add);
            if (!lowerEmail.equals(cleanEmail)) {
                safeOptional(() -> mailAccountRepository.findByEmail(lowerEmail)).ifPresent(matchingAccounts::add);
            }
        }

        for (MailAccount ma : matchingAccounts) {
            if (ma != null && ma.getUserId() != null) {
                userRepository.findById(ma.getUserId())
                        .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
            }
        }

        return combineCandidates(byId, noIdFallbacks);
    }

    /**
     * Resolve login candidates in strict ownership priority:
     * 1. Exact MailAccount email owner
     * 2. Direct User.email owner
     * 3. Direct User.username owner (or bare/bnxmail/btctech.shop/matching-org-domain usernamePart)
     * 4. Recovery email owner(s) ONLY when no direct mailbox, email, or username owner exists
     */
    private List<User> resolveLoginCandidates(String cleanEmail, String lowerEmail,
            String usernamePart, String domainPart, List<User> tier1MailOwners) {
        java.util.Map<Long, User> byId = new java.util.LinkedHashMap<>();
        List<User> noIdFallbacks = new java.util.ArrayList<>();

        // Tier 1: MailAccount owner(s)
        for (User u : tier1MailOwners) {
            addCandidate(byId, noIdFallbacks, u);
        }

        // Tier 2 & 3 exact identifier match: User.email / User.username / User.recoveryEmail
        List<User> identifierMatches = safeList(() -> userRepository.findByIdentifierIgnoreCase(cleanEmail));
        boolean foundDirectEmailOrUsernameMatch = false;
        for (User u : identifierMatches) {
            boolean matchesEmail = u.getEmail() != null && u.getEmail().trim().equalsIgnoreCase(cleanEmail);
            boolean matchesUsername = u.getUsername() != null && u.getUsername().trim().equalsIgnoreCase(cleanEmail);
            if (matchesEmail || matchesUsername) {
                addCandidate(byId, noIdFallbacks, u);
                foundDirectEmailOrUsernameMatch = true;
            }
        }
        if (!foundDirectEmailOrUsernameMatch) {
            safeOptional(() -> userRepository.findFirstByEmailIgnoreCase(cleanEmail))
                    .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
            safeOptional(() -> userRepository.findByUsername(cleanEmail))
                    .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
            if (!lowerEmail.equals(cleanEmail)) {
                safeOptional(() -> userRepository.findByUsername(lowerEmail))
                        .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
            }
        }

        if (byId.isEmpty() && noIdFallbacks.isEmpty()) {
            boolean allowUsernameFallback = !cleanEmail.contains("@")
                    || "bnxmail.com".equals(domainPart)
                    || "btctech.shop".equals(domainPart);

            if (allowUsernameFallback) {
                safeOptional(() -> userRepository.findByUsernameIgnoreCase(usernamePart))
                        .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
                if (byId.isEmpty() && noIdFallbacks.isEmpty()) {
                    safeOptional(() -> userRepository.findByUsername(usernamePart))
                            .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
                }
                if (byId.isEmpty() && noIdFallbacks.isEmpty()) {
                    for (User u : safeList(() -> userRepository.findByIdentifierIgnoreCase(usernamePart))) {
                        if (u.getUsername() != null && u.getUsername().trim().equalsIgnoreCase(usernamePart)) {
                            addCandidate(byId, noIdFallbacks, u);
                        }
                    }
                }
            } else if (cleanEmail.contains("@") && !domainPart.isEmpty()) {
                // Allow custom business domain fallback only when the user's Organization owns that domain
                List<User> domainUsers = new java.util.ArrayList<>();
                safeOptional(() -> userRepository.findByUsernameIgnoreCase(usernamePart)).ifPresent(domainUsers::add);
                if (domainUsers.isEmpty()) {
                    safeOptional(() -> userRepository.findByUsername(usernamePart)).ifPresent(domainUsers::add);
                }
                if (domainUsers.isEmpty()) {
                    for (User u : safeList(() -> userRepository.findByIdentifierIgnoreCase(usernamePart))) {
                        if (u.getUsername() != null && u.getUsername().trim().equalsIgnoreCase(usernamePart)) {
                            domainUsers.add(u);
                        }
                    }
                }
                for (User u : domainUsers) {
                    String orgDomain = getOrganizationDomain(u);
                    if (orgDomain != null && orgDomain.equalsIgnoreCase(domainPart)) {
                        addCandidate(byId, noIdFallbacks, u);
                    }
                }
            }
        }

        if (!byId.isEmpty() || !noIdFallbacks.isEmpty()) {
            return combineCandidates(byId, noIdFallbacks);
        }

        // Tier 4: Recovery email owner(s) ONLY when no direct email/mailbox/username owner exists
        for (User u : identifierMatches) {
            if (u.getRecoveryEmail() != null && u.getRecoveryEmail().trim().equalsIgnoreCase(cleanEmail)) {
                addCandidate(byId, noIdFallbacks, u);
            }
        }
        if (byId.isEmpty() && noIdFallbacks.isEmpty()) {
            safeOptional(() -> userRepository.findFirstByRecoveryEmailIgnoreCase(cleanEmail))
                    .ifPresent(u -> addCandidate(byId, noIdFallbacks, u));
        }

        return combineCandidates(byId, noIdFallbacks);
    }

    private void addCandidate(java.util.Map<Long, User> byId, List<User> noIdFallbacks, User user) {
        if (user == null) {
            return;
        }
        if (user.getId() != null) {
            byId.putIfAbsent(user.getId(), user);
        } else if (!noIdFallbacks.contains(user)) {
            noIdFallbacks.add(user);
        }
    }

    private List<User> combineCandidates(java.util.Map<Long, User> byId, List<User> noIdFallbacks) {
        List<User> combined = new java.util.ArrayList<>(byId.values());
        combined.addAll(noIdFallbacks);
        return combined;
    }

    private boolean containsUser(List<User> list, User target) {
        if (list == null || target == null) {
            return false;
        }
        for (User u : list) {
            if (u == target) {
                return true;
            }
            if (u != null && target.getId() != null && target.getId().equals(u.getId())) {
                return true;
            }
        }
        return false;
    }

    private <T> Optional<T> safeOptional(java.util.function.Supplier<Optional<T>> query) {
        try {
            Optional<T> result = query.get();
            return result != null ? result : Optional.empty();
        } catch (org.springframework.dao.IncorrectResultSizeDataAccessException ex) {
            log.warn("[AUTH DIAGNOSTIC] Non-unique lookup result encountered; falling back safely: {}",
                    ex.getMessage());
            return Optional.empty();
        }
    }

    private <T> List<T> safeList(java.util.function.Supplier<List<T>> query) {
        List<T> result = query.get();
        return result != null ? result : java.util.Collections.emptyList();
    }

    private boolean matchesUserOrMailboxPassword(User user, String cleanEmail, String lowerEmail, String rawPassword) {
        if (matchesStoredPassword(rawPassword, user.getPassword())) {
            return true;
        }
        if (user.getId() == null) {
            return false;
        }
        List<MailAccount> accounts = mailAccountRepository.findByUserId(user.getId());
        if (accounts == null || accounts.isEmpty()) {
            return false;
        }
        for (MailAccount account : accounts) {
            if (Boolean.FALSE.equals(account.getActive()) || account.getPassword() == null) {
                continue;
            }
            String acctEmail = account.getEmail() != null ? account.getEmail().trim().toLowerCase(java.util.Locale.ROOT)
                    : "";
            boolean matchesIdentifier = cleanEmail.contains("@")
                    ? acctEmail.equals(lowerEmail)
                    : (Boolean.TRUE.equals(account.getIsPrimary())
                            || (account.getEmailName() != null
                                    && account.getEmailName().trim().equalsIgnoreCase(cleanEmail))
                            || (user.getEmail() != null
                                    && acctEmail.equals(user.getEmail().trim().toLowerCase(java.util.Locale.ROOT))));
            if (matchesIdentifier && matchesStoredPassword(rawPassword, account.getPassword())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Verifies raw password against BCrypt hash, normalizing optional Dovecot/Spring prefixes
     * such as {BLF-CRYPT}, {bcrypt}, or {CRYPT} and whitespace edge cases.
     */
    private boolean matchesStoredPassword(String rawPassword, String storedHash) {
        String normalizedHash = stripPasswordPrefix(storedHash);
        if (rawPassword == null || normalizedHash == null) {
            return false;
        }
        try {
            if (passwordEncoder.matches(rawPassword, normalizedHash)) {
                return true;
            }
            return !rawPassword.equals(rawPassword.trim())
                    && passwordEncoder.matches(rawPassword.trim(), normalizedHash);
        } catch (IllegalArgumentException ex) {
            log.warn("[AUTH DIAGNOSTIC] Invalid password hash format encountered during verification: {}",
                    ex.getMessage());
            return false;
        }
    }

    private String stripPasswordPrefix(String storedHash) {
        if (storedHash == null || storedHash.trim().isEmpty()) {
            return null;
        }
        String normalizedHash = storedHash.trim();
        String lowerPrefix = normalizedHash.toLowerCase(java.util.Locale.ROOT);
        if (lowerPrefix.startsWith("{blf-crypt}")) {
            normalizedHash = normalizedHash.substring("{BLF-CRYPT}".length()).trim();
        } else if (lowerPrefix.startsWith("{bcrypt}")) {
            normalizedHash = normalizedHash.substring("{bcrypt}".length()).trim();
        } else if (lowerPrefix.startsWith("{crypt}$2")) {
            normalizedHash = normalizedHash.substring("{crypt}".length()).trim();
        }
        return normalizedHash.isEmpty() ? null : normalizedHash;
    }

    private String extractLocalPart(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        String trimmed = value.trim().toLowerCase(java.util.Locale.ROOT);
        int at = trimmed.indexOf('@');
        return at >= 0 ? trimmed.substring(0, at).trim() : trimmed;
    }

    private String getOrganizationDomain(User user) {
        try {
            if (user != null && user.getOrganization() != null && user.getOrganization().getDomain() != null) {
                String dom = user.getOrganization().getDomain().trim().toLowerCase(java.util.Locale.ROOT);
                return dom.isEmpty() ? null : dom;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String resolveCanonicalDomain(User user) {
        if (user != null && user.getAccountType() == AccountType.BUSINESS) {
            String orgDomain = getOrganizationDomain(user);
            if (orgDomain != null) {
                return orgDomain;
            }
        }
        return "bnxmail.com";
    }

    private String buildCanonicalEmailForUser(User user) {
        if (user == null || user.getUsername() == null || user.getUsername().trim().isEmpty()) {
            return null;
        }
        String trimmedUsername = user.getUsername().trim().toLowerCase(java.util.Locale.ROOT);
        if (trimmedUsername.contains("@")) {
            if (trimmedUsername.endsWith("@btctech.shop")) {
                String local = extractLocalPart(trimmedUsername);
                return (local != null && !local.isEmpty()) ? local + "@" + resolveCanonicalDomain(user) : null;
            }
            return trimmedUsername;
        }
        return trimmedUsername + "@" + resolveCanonicalDomain(user);
    }

    private boolean isDirectlyOwnedByUser(User user, String cleanEmail, String usernamePart, String domainPart) {
        if (user == null) {
            return false;
        }
        if (user.getEmail() != null && user.getEmail().trim().equalsIgnoreCase(cleanEmail)) {
            return true;
        }
        if (user.getUsername() == null) {
            return false;
        }
        String trimmedUsername = user.getUsername().trim();
        if (trimmedUsername.equalsIgnoreCase(cleanEmail)) {
            return true;
        }
        if (!trimmedUsername.equalsIgnoreCase(usernamePart)) {
            return false;
        }
        if (!cleanEmail.contains("@") || "bnxmail.com".equals(domainPart) || "btctech.shop".equals(domainPart)) {
            return true;
        }
        String orgDomain = getOrganizationDomain(user);
        return orgDomain != null && orgDomain.equalsIgnoreCase(domainPart);
    }

    private java.util.Map<Long, User> findDirectOwnersExcluding(String cleanEmail, String usernamePart,
            String domainPart, List<User> excludedUsers) {
        java.util.Set<Long> excludedIds = new java.util.HashSet<>();
        if (excludedUsers != null) {
            for (User u : excludedUsers) {
                if (u != null && u.getId() != null) {
                    excludedIds.add(u.getId());
                }
            }
        }

        java.util.Map<Long, User> directOwners = new java.util.LinkedHashMap<>();
        for (User u : safeList(() -> userRepository.findByIdentifierIgnoreCase(cleanEmail))) {
            if (u.getId() != null && !excludedIds.contains(u.getId())
                    && isDirectlyOwnedByUser(u, cleanEmail, usernamePart, domainPart)) {
                directOwners.putIfAbsent(u.getId(), u);
            }
        }
        safeOptional(() -> userRepository.findFirstByEmailIgnoreCase(cleanEmail)).ifPresent(u -> {
            if (u.getId() != null && !excludedIds.contains(u.getId())
                    && isDirectlyOwnedByUser(u, cleanEmail, usernamePart, domainPart)) {
                directOwners.putIfAbsent(u.getId(), u);
            }
        });
        if (!usernamePart.isEmpty()) {
            safeOptional(() -> userRepository.findByUsernameIgnoreCase(usernamePart)).ifPresent(u -> {
                if (u.getId() != null && !excludedIds.contains(u.getId())
                        && isDirectlyOwnedByUser(u, cleanEmail, usernamePart, domainPart)) {
                    directOwners.putIfAbsent(u.getId(), u);
                }
            });
            for (User u : safeList(() -> userRepository.findByIdentifierIgnoreCase(usernamePart))) {
                if (u.getId() != null && !excludedIds.contains(u.getId())
                        && isDirectlyOwnedByUser(u, cleanEmail, usernamePart, domainPart)) {
                    directOwners.putIfAbsent(u.getId(), u);
                }
            }
        }
        return directOwners;
    }

    /**
     * Detects when Tier 1 returned only a User whose own email/username does not match cleanEmail,
     * while another distinct User record directly owns cleanEmail and currently has zero MailAccounts.
     */
    private User detectMislinkedDirectOwner(String cleanEmail, String usernamePart, String domainPart,
            List<User> tier1Owners) {
        if (!cleanEmail.contains("@") || tier1Owners == null || tier1Owners.isEmpty()) {
            return null;
        }
        for (User owner : tier1Owners) {
            if (isDirectlyOwnedByUser(owner, cleanEmail, usernamePart, domainPart)) {
                return null;
            }
        }
        java.util.Map<Long, User> directOwners = findDirectOwnersExcluding(cleanEmail, usernamePart, domainPart,
                tier1Owners);
        for (User u : directOwners.values()) {
            List<MailAccount> ownerBoxes = mailAccountRepository.findByUserId(u.getId());
            if (ownerBoxes == null || ownerBoxes.isEmpty()) {
                return u;
            }
        }
        return null;
    }

    /**
     * Safe recovery for previously registered new accounts whose MailAccount row was
     * accidentally created under another logged-in user's ID (when tempToken was overwritten).
     * Requires strict BCrypt password verification against the true User owner and never
     * overrides an account whose own User.email/username directly matches the identifier.
     */
    private User attemptMislinkedMailboxRecovery(String cleanEmail, String lowerEmail, String usernamePart,
            String domainPart, String rawPassword, List<User> failedCandidates, boolean requireEmptyOwnerBoxes) {
        if (!cleanEmail.contains("@")) {
            return null;
        }
        if (failedCandidates != null) {
            for (User failed : failedCandidates) {
                if (isDirectlyOwnedByUser(failed, cleanEmail, usernamePart, domainPart)) {
                    return null;
                }
            }
        }

        java.util.Map<Long, User> directOwners = findDirectOwnersExcluding(cleanEmail, usernamePart, domainPart,
                failedCandidates);
        for (User trueOwner : directOwners.values()) {
            if (!matchesStoredPassword(rawPassword, trueOwner.getPassword())) {
                continue;
            }
            List<MailAccount> ownerBoxes = mailAccountRepository.findByUserId(trueOwner.getId());
            if (requireEmptyOwnerBoxes && ownerBoxes != null && !ownerBoxes.isEmpty()) {
                continue;
            }
            reassignMislinkedMailbox(cleanEmail, lowerEmail, rawPassword, trueOwner, failedCandidates);
            return trueOwner;
        }
        return null;
    }

    private void reassignMislinkedMailbox(String cleanEmail, String lowerEmail, String rawPassword, User trueOwner,
            List<User> currentHolders) {
        java.util.Set<Long> holderIds = new java.util.HashSet<>();
        if (currentHolders != null) {
            for (User h : currentHolders) {
                if (h != null && h.getId() != null) {
                    holderIds.add(h.getId());
                }
            }
        }
        java.util.List<MailAccount> matches = new java.util.ArrayList<>();
        safeOptional(() -> mailAccountRepository.findByEmail(cleanEmail)).ifPresent(matches::add);
        if (matches.isEmpty() && !lowerEmail.equals(cleanEmail)) {
            safeOptional(() -> mailAccountRepository.findByEmail(lowerEmail)).ifPresent(matches::add);
        }
        if (matches.isEmpty()) {
            matches.addAll(safeList(() -> mailAccountRepository.findAllByEmailIgnoreCase(cleanEmail)));
        }

        List<MailAccount> ownerBoxes = mailAccountRepository.findByUserId(trueOwner.getId());
        boolean ownerHasNoBoxes = (ownerBoxes == null || ownerBoxes.isEmpty());
        String rawBcryptHash = stripPasswordPrefix(trueOwner.getPassword());

        for (MailAccount mislinked : matches) {
            if (mislinked == null || trueOwner.getId().equals(mislinked.getUserId())) {
                continue;
            }
            if (!holderIds.isEmpty() && !holderIds.contains(mislinked.getUserId())) {
                continue;
            }
            Long oldUserId = mislinked.getUserId();
            mislinked.setUserId(trueOwner.getId());
            if (ownerHasNoBoxes) {
                mislinked.setIsPrimary(true);
                ownerHasNoBoxes = false;
            }
            mislinked.setActive(true);
            if (rawBcryptHash != null) {
                mislinked.setPassword("{BLF-CRYPT}" + rawBcryptHash);
            }
            if (sessionService != null) {
                try {
                    mislinked.setEncryptedPassword(sessionService.encrypt(rawPassword));
                } catch (Exception ignored) {
                }
            }
            mailAccountRepository.save(mislinked);
            log.info(
                    "[AUTH DIAGNOSTIC] Recovered mislinked MailAccount '{}' from userId={} to verified owner userId={}",
                    mislinked.getEmail(), oldUserId, trueOwner.getId());
        }
    }

    /**
     * Get user by email
     */
    public User getUserByEmail(String email) {
        if (email == null || email.trim().isEmpty()) {
            throw new MailException("Email is required");
        }
        String cleanEmail = email.trim();
        return userRepository.findFirstByEmailIgnoreCase(cleanEmail)
                .or(() -> userRepository.findFirstByRecoveryEmailIgnoreCase(cleanEmail))
                .or(() -> userRepository.findByMailAccountEmailIgnoreCase(cleanEmail))
                .or(() -> userRepository.findByEmail(cleanEmail))
                .orElseThrow(() -> new MailException("User not found: " + cleanEmail));
    }

    public User getUserById(Long userId) {
        if (userId == null) {
            throw new MailException("User ID is required");
        }
        return userRepository.findById(userId)
                .orElseThrow(() -> new MailException("User not found: " + userId));
    }

    /**
     * Authoritatively resolve a User from JWT claims (userId + subject identifier).
     * Prevents cross-account resolution when recovery emails or handles overlap.
     */
    public User resolveUserFromClaims(Long userId, String identifier) {
        if (userId != null) {
            User user = userRepository.findById(userId)
                    .orElseThrow(() -> new MailException("User not found: " + userId));
            if (identifier != null && !identifier.trim().isEmpty()) {
                String cleanId = identifier.trim().toLowerCase();
                if (cleanId.startsWith("temp_")) {
                    cleanId = cleanId.substring(5).trim();
                }
                boolean matchesEmail = user.getEmail() != null && user.getEmail().trim().equalsIgnoreCase(cleanId);
                boolean matchesUsername = user.getUsername() != null
                        && user.getUsername().trim().equalsIgnoreCase(cleanId);
                boolean matchesMailbox = false;
                if (!matchesEmail && !matchesUsername) {
                    List<MailAccount> mailboxes = mailAccountRepository.findByUserId(user.getId());
                    if (mailboxes != null) {
                        for (MailAccount ma : mailboxes) {
                            if (ma.getEmail() != null && ma.getEmail().trim().equalsIgnoreCase(cleanId)) {
                                matchesMailbox = true;
                                break;
                            }
                        }
                    }
                }
                if (!matchesEmail && !matchesUsername && !matchesMailbox) {
                    log.error("[AUTH DIAGNOSTIC] JWT identity mismatch! Token userId={} ({}) does not own subject '{}'",
                            userId, user.getEmail(), identifier);
                    throw new MailException("Token identity mismatch");
                }
            }
            return user;
        }
        return getUserByEmailOrUsername(identifier);
    }

    /**
     * Get user by email or username
     * This handles cases where the identifier is a username, personal email,
     * recovery email,
     * or mail account address.
     */
    public User getUserByEmailOrUsername(String identifier) {
        if (identifier == null || identifier.trim().isEmpty()) {
            throw new MailException("Identifier is required");
        }
        String cleanId = identifier.trim();

        // 1. Direct match on User.email, User.recoveryEmail, or User.username
        // (case-insensitive)
        List<User> directMatches = userRepository.findByIdentifierIgnoreCase(cleanId);
        if (directMatches.isEmpty() && !cleanId.equals(cleanId.toLowerCase())) {
            directMatches = userRepository.findByIdentifierIgnoreCase(cleanId.toLowerCase());
        }
        if (!directMatches.isEmpty()) {
            // Strictly prioritize primary email or username matches over recoveryEmail
            // matches
            for (User candidate : directMatches) {
                if ((candidate.getEmail() != null && candidate.getEmail().trim().equalsIgnoreCase(cleanId))
                        || (candidate.getUsername() != null
                                && candidate.getUsername().trim().equalsIgnoreCase(cleanId))) {
                    return candidate;
                }
            }
            // Before returning a recoveryEmail-only match, check if a MailAccount
            // explicitly owns this email
            Optional<User> maOwner = safeOptional(() -> userRepository.findByMailAccountEmailIgnoreCase(cleanId));
            if (maOwner.isPresent()) {
                return maOwner.get();
            }
            for (User u : safeList(() -> userRepository.findAllByMailAccountEmailIgnoreCase(cleanId))) {
                return u;
            }
            return directMatches.get(0);
        }

        // 2. Match on MailAccount email (e.g. user@bnxmail.com)
        Optional<User> maUser = safeOptional(() -> userRepository.findByMailAccountEmailIgnoreCase(cleanId));
        if (maUser.isPresent()) {
            return maUser.get();
        }
        for (User u : safeList(() -> userRepository.findAllByMailAccountEmailIgnoreCase(cleanId))) {
            return u;
        }

        // 3. Fallback for MailAccount repository if needed
        Optional<MailAccount> mailAccountOpt = safeOptional(() -> mailAccountRepository.findByEmail(cleanId));
        if (mailAccountOpt.isPresent()) {
            Optional<User> userFromMa = userRepository.findById(mailAccountOpt.get().getUserId());
            if (userFromMa.isPresent()) {
                return userFromMa.get();
            }
        }
        for (MailAccount ma : safeList(() -> mailAccountRepository.findAllByEmailIgnoreCase(cleanId))) {
            if (ma != null && ma.getUserId() != null) {
                Optional<User> userFromMa = userRepository.findById(ma.getUserId());
                if (userFromMa.isPresent()) {
                    return userFromMa.get();
                }
            }
        }

        // 4. If identifier contains '@', check if the username part matches
        // User.username
        if (cleanId.contains("@")) {
            String usernamePart = cleanId.substring(0, cleanId.indexOf('@')).trim();
            if (!usernamePart.isEmpty()) {
                Optional<User> userByUsername = safeOptional(() -> userRepository.findByUsernameIgnoreCase(usernamePart));
                if (userByUsername.isPresent()) {
                    return userByUsername.get();
                }
            }
        }

        throw new MailException("User not found: " + cleanId);
    }

    /**
     * ATOMIC: Update both User and Mail Account passwords
     */
    @Transactional
    public void updateUserPassword(User user, String newPlainPassword) {
        log.info("Performing atomic password update for user: {}", user.getUsername());

        // 1. Update User password (Hashed for Spring Auth)
        String userHash = passwordEncoder.encode(newPlainPassword);
        user.setPassword(userHash);
        userRepository.save(user);

        // 2. Update all associated MailAccount passwords (Hashed with {BLF-CRYPT} for
        // Dovecot)
        String dovecotHash = "{BLF-CRYPT}" + userHash; // BCrypt hash is the same, just prefix it

        List<MailAccount> accounts = mailAccountRepository.findByUserId(user.getId());
        for (MailAccount account : accounts) {
            log.debug("Updating mail account: {}", account.getEmail());
            account.setPassword(dovecotHash);

            // 3. Store reversible encrypted password for background/app tasks (SMTP)
            try {
                account.setEncryptedPassword(sessionService.encrypt(newPlainPassword));
            } catch (Exception e) {
                log.error("Failed to encrypt SMTP password for account {}: {}", account.getEmail(), e.getMessage());
            }

            mailAccountRepository.save(account);
        }

        log.info("✓ Atomic password update complete for {} ({} mailboxes updated)",
                user.getUsername(), accounts.size());
    }

    /**
     * Get user by username
     */
    public User getUserByUsername(String username) {
        if (username == null || username.trim().isEmpty()) {
            throw new MailException("User not found");
        }
        String cleanUsername = username.trim();
        return safeOptional(() -> userRepository.findByUsername(cleanUsername))
                .or(() -> safeOptional(() -> userRepository.findByUsernameIgnoreCase(cleanUsername)))
                .or(() -> safeList(() -> userRepository.findByIdentifierIgnoreCase(cleanUsername)).stream()
                        .filter(u -> u.getUsername() != null && u.getUsername().trim().equalsIgnoreCase(cleanUsername))
                        .findFirst())
                .orElseThrow(() -> new MailException("User not found"));
    }

    /**
     * Approve a child account (Lifecycle Unlock)
     */
    @Transactional
    public User approveChild(User parent, Long childId) {
        // 1. Fetch child
        User child = userRepository.findById(childId)
                .orElseThrow(() -> new MailException("Child user not found"));

        if (!AccountType.CHILD.equals(child.getAccountType())) {
            throw new MailException("Target user is not a CHILD account");
        }

        // 2. Security Check: Parent ownership
        if (child.getParent() == null || !child.getParent().getId().equals(parent.getId())) {
            log.warn("Unauthorized approval attempt by user {} for child {}", parent.getUsername(), childId);
            throw new MailException("Unauthorized: You can only approve your own child accounts");
        }

        if (Boolean.TRUE.equals(child.getApproved())) {
            throw new MailException("Account is already approved");
        }

        // 3. Final Approval & Audit
        child.setApproved(true);
        child.setApprovedBy(parent.getId());
        child.setApprovedAt(LocalDateTime.now());

        User savedChild = userRepository.save(child);

        log.info("✓ CHILD account approved: {} by parent: {}", savedChild.getUsername(), parent.getUsername());

        return savedChild;
    }

    /**
     * Update user profile information (Google-like)
     */
    @Transactional
    public User updateProfile(User user, UserProfileDTO profileDto) {
        if (profileDto.getFirstName() != null)
            user.setFirstName(profileDto.getFirstName());
        if (profileDto.getLastName() != null)
            user.setLastName(profileDto.getLastName());
        if (profileDto.getNickname() != null)
            user.setNickname(profileDto.getNickname());
        if (profileDto.getDisplayName() != null)
            user.setDisplayName(profileDto.getDisplayName());
        if (profileDto.getGender() != null)
            user.setGender(profileDto.getGender());
        if (profileDto.getDob() != null && !profileDto.getDob().trim().isEmpty()) {
            try {
                user.setDob(LocalDate.parse(profileDto.getDob()));
            } catch (Exception e) {
                log.warn("Invalid dob format: {}", profileDto.getDob());
            }
        }
        if (profileDto.getPhoneNumber() != null) {
            user.setPhoneNumber(profileDto.getPhoneNumber());
            // Sync with UserSettings
            UserSettings settings = getSettings(user);
            settings.setPhoneNumber(profileDto.getPhoneNumber());
            userSettingsRepository.save(settings);
        }
        if (profileDto.getRecoveryEmail() != null)
            user.setRecoveryEmail(profileDto.getRecoveryEmail());
        if (profileDto.getHomeAddress() != null)
            user.setHomeAddress(profileDto.getHomeAddress());
        if (profileDto.getWorkAddress() != null)
            user.setWorkAddress(profileDto.getWorkAddress());
        if (profileDto.getOccupation() != null)
            user.setOccupation(profileDto.getOccupation());
        if (profileDto.getBio() != null)
            user.setBio(profileDto.getBio());

        return userRepository.save(user);
    }
}