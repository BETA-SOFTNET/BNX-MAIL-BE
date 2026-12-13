package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.BusinessProfile;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Centralized Account Types & Quota enforcement service.
 *
 * Quota Matrix:
 * 1. PUBLIC Primary: max 1/mobile, 1 free Sub-ID (extra paid via paidSubIdEnabled hook)
 * 2. PUBLIC Secondary: max 1/mobile, 1 free Sub-ID, 4-day cliks business trial
 * 3. CHILD Primary: Primary only, linked to Parent, 0 Sub-IDs, DigiLocker verified
 * 4. BUSINESS Primary: unlimited/mobile, 1 per unique GST, 1 free Sub-ID per Primary
 * 5. BUSINESS Secondary: max 1/mobile, 0 Sub-IDs, mobile-only signup
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MobileAccountLimitService {

    public static final String ERR_NUMBER_ALREADY_REGISTERED = "NUMBER_ALREADY_REGISTERED";
    public static final String ERR_QUOTA_EXCEEDED = "QUOTA_EXCEEDED";
    public static final String ERR_GST_ALREADY_REGISTERED = "GST_ALREADY_REGISTERED";
    public static final String ERR_CHILD_REQUIRES_PARENT = "CHILD_REQUIRES_PARENT";
    public static final String ERR_SECONDARY_NOT_ALLOWED = "SECONDARY_NOT_ALLOWED";
    public static final String ERR_SUBID_NOT_ALLOWED = "SUBID_NOT_ALLOWED";
    public static final String ERR_TRIAL_EXPIRED = "TRIAL_EXPIRED";

    public static final int SECONDARY_TRIAL_DAYS = 4;

    private final UserRepository userRepository;
    private final BusinessProfileRepository businessProfileRepository;

    @Value("${quota.enforcement.mode:LOG_ONLY}")
    private String enforcementMode = "LOG_ONLY";

    public void setEnforcementMode(String enforcementMode) {
        this.enforcementMode = enforcementMode;
    }

    public String getEnforcementMode() {
        return enforcementMode;
    }

    public record QuotaCheckResult(boolean allowed, String errorCode, String message) {
        public static QuotaCheckResult ok() {
            return new QuotaCheckResult(true, null, null);
        }

        public static QuotaCheckResult deny(String errorCode, String message) {
            return new QuotaCheckResult(false, errorCode, message);
        }
    }

    public record MobileAvailability(
            boolean alreadyRegistered,
            String message,
            List<String> availableTypes,
            Map<String, Integer> counts) {
    }

    public String normalizeMobileKey(String mobileNumber) {
        if (mobileNumber == null) {
            return "";
        }
        String digits = mobileNumber.replaceAll("[^0-9]", "");
        if (digits.length() == 12 && digits.startsWith("91")) {
            return digits.substring(2);
        }
        if (digits.length() == 11 && digits.startsWith("0")) {
            return digits.substring(1);
        }
        return digits;
    }

    public QuotaCheckResult canCreateAccount(
            String mobileNumber,
            AccountType accountType,
            boolean isPrimary,
            String gstin,
            Long parentUserId) {

        AccountType type = accountType != null ? accountType : AccountType.PUBLIC;

        if (type == AccountType.CHILD) {
            if (!isPrimary) {
                return QuotaCheckResult.deny(ERR_SECONDARY_NOT_ALLOWED,
                        "Child ID can only be a Primary account.");
            }
            if (parentUserId == null) {
                return QuotaCheckResult.deny(ERR_CHILD_REQUIRES_PARENT,
                        "Child ID requires a linked Parent account.");
            }
            return QuotaCheckResult.ok();
        }

        String key = normalizeMobileKey(mobileNumber);
        if (key.isEmpty()) {
            return QuotaCheckResult.ok();
        }

        List<User> existing = findNonSubIdAccountsForMobile(key);

        if (type == AccountType.PUBLIC) {
            if (isPrimary) {
                long publicPrimary = existing.stream()
                        .filter(u -> u.getAccountType() == AccountType.PUBLIC && isPrimaryUser(u))
                        .count();
                if (publicPrimary >= 1) {
                    return QuotaCheckResult.deny(ERR_QUOTA_EXCEEDED,
                            "Number already registered: only 1 Public Primary account is allowed per mobile number.");
                }
            } else {
                long publicSecondary = existing.stream()
                        .filter(u -> u.getAccountType() == AccountType.PUBLIC && !isPrimaryUser(u))
                        .count();
                if (publicSecondary >= 1) {
                    return QuotaCheckResult.deny(ERR_QUOTA_EXCEEDED,
                            "Number already registered: only 1 Public Secondary account is allowed per mobile number.");
                }
            }
            return QuotaCheckResult.ok();
        }

        if (type == AccountType.BUSINESS) {
            if (isPrimary) {
                if (gstin != null && !gstin.trim().isEmpty()) {
                    String cleanGstin = gstin.trim().toUpperCase(Locale.ROOT);
                    if (userRepository.existsByGstin(cleanGstin) || businessProfileRepository.existsByGstin(cleanGstin)) {
                        return QuotaCheckResult.deny(ERR_GST_ALREADY_REGISTERED,
                                "This GST number is already registered to another Business Primary account.");
                    }
                }
                // Unlimited Business Primary accounts per mobile as long as GST is unique
                return QuotaCheckResult.ok();
            } else {
                long businessSecondary = existing.stream()
                        .filter(u -> u.getAccountType() == AccountType.BUSINESS && !isPrimaryUser(u))
                        .count();
                if (businessSecondary >= 1) {
                    return QuotaCheckResult.deny(ERR_QUOTA_EXCEEDED,
                            "Number already registered: only 1 Business Secondary account is allowed per mobile number.");
                }
                return QuotaCheckResult.ok();
            }
        }

        return QuotaCheckResult.ok();
    }

    public void validateAccountCreation(
            String mobileNumber,
            AccountType accountType,
            boolean isPrimary,
            String gstin,
            Long parentUserId) {
        QuotaCheckResult result = canCreateAccount(mobileNumber, accountType, isPrimary, gstin, parentUserId);
        if (!result.allowed()) {
            handleViolation(result.errorCode(), result.message());
        }
    }

    /**
     * Backward-compatible wrapper used by existing callers/tests.
     */
    public void validateRegistrationAllowed(String mobileNumber, boolean isPrimaryAccount) {
        AccountType inferredType = isPrimaryAccount ? AccountType.BUSINESS : AccountType.PUBLIC;
        validateAccountCreation(mobileNumber, inferredType, isPrimaryAccount, null, null);
    }

    /**
     * Allow OTP send as long as at least one account type can still be created
     * (Business Primary is always available with a new GST).
     */
    public void validateOtpSendAllowed(String mobileNumber) {
        // Business Primary is unlimited per mobile (with unique GST), so OTP is never globally blocked.
        // We still log if all fixed slots are full.
        String key = normalizeMobileKey(mobileNumber);
        if (key.isEmpty()) {
            return;
        }
        MobileAvailability availability = getAvailableAccountTypes(key);
        if (availability.alreadyRegistered()) {
            log.info("[QUOTA] Mobile ****{} already has {} existing account(s); available types: {}",
                    tail4(key), availability.counts().getOrDefault("total", 0), availability.availableTypes());
        }
    }

    public QuotaCheckResult canCreateSubId(User parent) {
        if (parent == null) {
            return QuotaCheckResult.deny(ERR_SUBID_NOT_ALLOWED, "Parent user not found.");
        }
        if (Boolean.TRUE.equals(parent.getIsSubId())) {
            return QuotaCheckResult.deny(ERR_SUBID_NOT_ALLOWED, "A Sub-ID cannot create another Sub-ID.");
        }

        AccountType type = parent.getAccountType() != null ? parent.getAccountType() : AccountType.PUBLIC;
        boolean primary = isPrimaryUser(parent);

        if (type == AccountType.CHILD) {
            return QuotaCheckResult.deny(ERR_SUBID_NOT_ALLOWED, "Child accounts cannot create Sub-IDs.");
        }
        if (type == AccountType.BUSINESS && !primary) {
            return QuotaCheckResult.deny(ERR_SUBID_NOT_ALLOWED, "Business Secondary accounts cannot create Sub-IDs.");
        }

        List<User> parentChildren = userRepository.findByParent(parent);
        long parentSubIdCount = parentChildren == null ? 0
                : parentChildren.stream().filter(u -> Boolean.TRUE.equals(u.getIsSubId())).count();

        if (parentSubIdCount >= 1) {
            // Paid Sub-ID hook for Public Primary
            if (type == AccountType.PUBLIC && primary && Boolean.TRUE.equals(parent.getPaidSubIdEnabled())) {
                return QuotaCheckResult.ok();
            }
            return QuotaCheckResult.deny(ERR_QUOTA_EXCEEDED,
                    "Only 1 free Sub-ID is included for this account.");
        }

        return QuotaCheckResult.ok();
    }

    public void validateSubIdCreationAllowed(User parent) {
        QuotaCheckResult result = canCreateSubId(parent);
        if (!result.allowed()) {
            handleViolation(result.errorCode(), result.message());
        }
    }

    public MobileAvailability getAvailableAccountTypes(String mobileNumber) {
        String key = normalizeMobileKey(mobileNumber);
        List<User> existing = key.isEmpty() ? List.of() : findNonSubIdAccountsForMobile(key);

        int publicPrimary = 0;
        int publicSecondary = 0;
        int businessPrimary = 0;
        int businessSecondary = 0;
        int childPrimary = 0;

        for (User u : existing) {
            AccountType type = u.getAccountType() != null ? u.getAccountType() : AccountType.PUBLIC;
            boolean primary = isPrimaryUser(u);
            if (type == AccountType.PUBLIC) {
                if (primary) publicPrimary++; else publicSecondary++;
            } else if (type == AccountType.BUSINESS) {
                if (primary) businessPrimary++; else businessSecondary++;
            } else if (type == AccountType.CHILD) {
                childPrimary++;
            }
        }

        List<String> available = new ArrayList<>();
        if (publicPrimary < 1) available.add("PUBLIC_PRIMARY");
        if (publicSecondary < 1) available.add("PUBLIC_SECONDARY");
        available.add("CHILD_PRIMARY");
        available.add("BUSINESS_PRIMARY"); // Unlimited with unique GST
        if (businessSecondary < 1) available.add("BUSINESS_SECONDARY");

        boolean alreadyRegistered = !existing.isEmpty();
        String message = alreadyRegistered
                ? "Number already registered. You can still create: " + String.join(", ", available)
                : "Mobile number is available for all account types.";

        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("total", existing.size());
        counts.put("publicPrimary", publicPrimary);
        counts.put("publicSecondary", publicSecondary);
        counts.put("businessPrimary", businessPrimary);
        counts.put("businessSecondary", businessSecondary);
        counts.put("childPrimary", childPrimary);

        return new MobileAvailability(alreadyRegistered, message, available, counts);
    }

    public void initializeTrialIfSecondary(User user) {
        if (user == null || isPrimaryUser(user) || user.getAccountType() == AccountType.CHILD) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        if (user.getTrialStartedAt() == null) {
            user.setTrialStartedAt(now);
        }
        if (user.getTrialExpiresAt() == null) {
            user.setTrialExpiresAt(now.plusDays(SECONDARY_TRIAL_DAYS));
        }
    }

    public void enforceTrialStatus(User user) {
        if (user == null) {
            return;
        }
        if (isPrimaryUser(user)) {
            // Correct inconsistent trial fields on Primary accounts
            if (user.getTrialStartedAt() != null || user.getTrialExpiresAt() != null) {
                user.setTrialStartedAt(null);
                user.setTrialExpiresAt(null);
            }
            return;
        }
        if (user.getTrialExpiresAt() != null && LocalDateTime.now().isAfter(user.getTrialExpiresAt())) {
            handleViolation(ERR_TRIAL_EXPIRED,
                    "Your 4-day Secondary trial has expired. Please verify and upgrade to Primary.");
        }
    }

    private void handleViolation(String errorCode, String message) {
        if ("OFF".equalsIgnoreCase(enforcementMode)) {
            return;
        }
        if ("LOG_ONLY".equalsIgnoreCase(enforcementMode)) {
            log.warn("[QUOTA LOG_ONLY] {} - {}", errorCode, message);
            return;
        }
        log.warn("[QUOTA ENFORCE] {} - {}", errorCode, message);
        throw new MailException(message, errorCode);
    }

    private List<User> findNonSubIdAccountsForMobile(String normalizedKey) {
        String tail = tail4(normalizedKey);
        List<User> candidates = userRepository.findByPhoneNumberContainingTail(tail);
        if (candidates == null) {
            return List.of();
        }
        List<User> result = new ArrayList<>();
        for (User user : candidates) {
            if (!normalizedKey.equals(normalizeMobileKey(user.getPhoneNumber()))) {
                continue;
            }
            if (Boolean.TRUE.equals(user.getIsSubId())) {
                continue;
            }
            result.add(user);
        }
        return result;
    }

    private boolean isPrimaryUser(User user) {
        if (Boolean.TRUE.equals(user.getIsPrimary())) {
            return true;
        }
        if (user.getAccountType() == AccountType.BUSINESS && user.getId() != null) {
            Optional<BusinessProfile> profile = businessProfileRepository.findByUserId(user.getId());
            if (profile.isPresent() && "primary".equalsIgnoreCase(profile.get().getBusinessFlow())) {
                return true;
            }
        }
        return false;
    }

    private String tail4(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        return key.length() <= 4 ? key : key.substring(key.length() - 4);
    }
}
