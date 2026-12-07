package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.BusinessProfile;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Enforces per-mobile-number account creation limits:
 * - Maximum 1 primary account
 * - Maximum 1 secondary account
 * - Maximum 2 Sub-IDs
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MobileAccountLimitService {

    public static final int MAX_PRIMARY_ACCOUNTS = 1;
    public static final int MAX_SECONDARY_ACCOUNTS = 1;
    public static final int MAX_SUB_IDS_PER_PARENT = 1;
    public static final int MAX_SUB_IDS = 2;

    private final UserRepository userRepository;
    private final BusinessProfileRepository businessProfileRepository;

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

    public void validateRegistrationAllowed(String mobileNumber, boolean isPrimaryAccount) {
        String key = normalizeMobileKey(mobileNumber);
        if (key.isEmpty()) {
            return;
        }

        AccountCounts counts = countAccountsForMobile(key);
        if (isPrimaryAccount) {
            if (counts.primaryCount >= MAX_PRIMARY_ACCOUNTS) {
                log.warn("[ACCOUNT LIMIT] Blocked primary registration for mobile ****{}: primaryCount={}",
                        tail4(key), counts.primaryCount);
                throw new MailException("Only 1 primary account can be created for a mobile number.");
            }
        } else {
            if (counts.secondaryCount >= MAX_SECONDARY_ACCOUNTS) {
                log.warn("[ACCOUNT LIMIT] Blocked secondary registration for mobile ****{}: secondaryCount={}",
                        tail4(key), counts.secondaryCount);
                throw new MailException("Only 1 secondary account can be created for a mobile number.");
            }
        }
    }

    public void validateOtpSendAllowed(String mobileNumber) {
        String key = normalizeMobileKey(mobileNumber);
        if (key.isEmpty()) {
            return;
        }

        AccountCounts counts = countAccountsForMobile(key);
        if (counts.primaryCount >= MAX_PRIMARY_ACCOUNTS && counts.secondaryCount >= MAX_SECONDARY_ACCOUNTS) {
            log.warn("[ACCOUNT LIMIT] Blocked mobile OTP for ****{}: primaryCount={}, secondaryCount={}",
                    tail4(key), counts.primaryCount, counts.secondaryCount);
            throw new MailException(
                    "Maximum account limit reached for this mobile number (1 primary and 1 secondary account already exist).");
        }
    }

    public void validateSubIdCreationAllowed(User parent) {
        if (parent == null) {
            throw new MailException("Parent user not found");
        }
        if (Boolean.TRUE.equals(parent.getIsSubId())) {
            throw new MailException("A Sub-ID cannot create another Sub-ID.");
        }

        // 1 Sub-ID permitted per primary account and 1 Sub-ID permitted per secondary account
        List<User> parentChildren = userRepository.findByParent(parent);
        long parentSubIdCount = parentChildren == null ? 0
                : parentChildren.stream().filter(u -> Boolean.TRUE.equals(u.getIsSubId())).count();
        if (parentSubIdCount >= MAX_SUB_IDS_PER_PARENT) {
            String accountKind = isPrimaryUser(parent) ? "primary" : "secondary";
            log.warn("[ACCOUNT LIMIT] Blocked Sub-ID creation for {} parent={}: parentSubIdCount={}",
                    accountKind, parent.getUsername(), parentSubIdCount);
            throw new MailException("Only 1 Sub-ID can be created for a " + accountKind + " account.");
        }

        String parentPhoneKey = normalizeMobileKey(parent.getPhoneNumber());
        if (!parentPhoneKey.isEmpty()) {
            long mobileSubIdCount = countSubIdsForMobile(parentPhoneKey);
            if (mobileSubIdCount >= MAX_SUB_IDS) {
                log.warn("[ACCOUNT LIMIT] Blocked Sub-ID creation for parent={} (mobile ****{}): mobileSubIdCount={}",
                        parent.getUsername(), tail4(parentPhoneKey), mobileSubIdCount);
                throw new MailException("Only 2 Sub-IDs can be created for a mobile number.");
            }
        }
    }

    private AccountCounts countAccountsForMobile(String normalizedKey) {
        String tail = tail4(normalizedKey);
        List<User> candidates = userRepository.findByPhoneNumberContainingTail(tail);
        int primaryCount = 0;
        int secondaryCount = 0;

        if (candidates == null) {
            return new AccountCounts(0, 0);
        }

        for (User user : candidates) {
            if (!normalizedKey.equals(normalizeMobileKey(user.getPhoneNumber()))) {
                continue;
            }
            if (Boolean.TRUE.equals(user.getIsSubId())) {
                continue;
            }
            if (isPrimaryUser(user)) {
                primaryCount++;
            } else {
                secondaryCount++;
            }
        }
        return new AccountCounts(primaryCount, secondaryCount);
    }

    private long countSubIdsForMobile(String normalizedKey) {
        String tail = tail4(normalizedKey);
        List<User> candidates = userRepository.findSubIdsByPhoneTail(tail);
        if (candidates == null) {
            return 0;
        }

        Set<Long> seenIds = new HashSet<>();
        long count = 0;
        for (User sub : candidates) {
            if (!Boolean.TRUE.equals(sub.getIsSubId())) {
                continue;
            }
            String subKey = normalizeMobileKey(sub.getPhoneNumber());
            String parentKey = sub.getParent() != null ? normalizeMobileKey(sub.getParent().getPhoneNumber()) : "";
            if (normalizedKey.equals(subKey) || normalizedKey.equals(parentKey)) {
                if (sub.getId() == null || seenIds.add(sub.getId())) {
                    count++;
                }
            }
        }
        return count;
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

    private record AccountCounts(int primaryCount, int secondaryCount) {
    }
}
