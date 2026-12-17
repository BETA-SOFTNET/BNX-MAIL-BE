package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enforces reserved handles, non-recyclable deleted @bnxmail.com IDs,
 * and 2-year inactivity flagging for free Public IDs.
 */
@Service
public class AccountLifecyclePolicyService {

    public static final String ERR_RESERVED_HANDLE = "RESERVED_HANDLE";
    public static final String ERR_DELETED_HANDLE_NOT_RECYCLABLE = "DELETED_HANDLE_NOT_RECYCLABLE";

    private static final List<String> RESERVED_PREFIXES = List.of(
            "support", "admin", "security", "billing", "bnx", "cliks", "gov", "bank");

    private static final Set<String> SPECIAL_ADMIN_HANDLES = Set.of(
            "beta", "admin", "sales", "support", "test", "test1", "test2", "test3", "balajiravi", "mrb");

    private final Set<String> deletedHandles = ConcurrentHashMap.newKeySet();
    private final Map<String, DeletionRequestRecord> deletionRequests = new ConcurrentHashMap<>();

    public record DeletionRequestRecord(
            String id,
            Long userId,
            String email,
            String username,
            String reason,
            String status,
            LocalDateTime requestedAt) {
    }

    public DeletionRequestRecord submitDeletionRequest(Long userId, String email, String username, String reason) {
        String id = java.util.UUID.randomUUID().toString();
        DeletionRequestRecord rec = new DeletionRequestRecord(
                id, userId, email, username, reason, "PENDING", LocalDateTime.now());
        deletionRequests.put(id, rec);
        return rec;
    }

    public List<DeletionRequestRecord> listDeletionRequests() {
        return new java.util.ArrayList<>(deletionRequests.values());
    }

    public DeletionRequestRecord updateDeletionRequestStatus(String id, String status) {
        DeletionRequestRecord existing = deletionRequests.get(id);
        if (existing == null) {
            throw new MailException("Deletion request not found.");
        }
        DeletionRequestRecord updated = new DeletionRequestRecord(
                existing.id(), existing.userId(), existing.email(), existing.username(),
                existing.reason(), status, existing.requestedAt());
        deletionRequests.put(id, updated);
        return updated;
    }

    public void markHandleDeleted(String username) {
        if (username != null && !username.isBlank()) {
            deletedHandles.add(normalizeHandle(username));
        }
    }

    public void validateHandleAvailableForPublic(String username, AccountType accountType) {
        String handle = normalizeHandle(username);
        if (deletedHandles.contains(handle)) {
            throw new MailException(
                    "This @bnxmail.com ID was previously deleted and cannot be recycled.",
                    ERR_DELETED_HANDLE_NOT_RECYCLABLE);
        }
        if (SPECIAL_ADMIN_HANDLES.contains(handle)) {
            throw new MailException(
                    "This special ID is reserved and cannot be allocated to users.",
                    ERR_RESERVED_HANDLE);
        }
        if (accountType == AccountType.PUBLIC && isReservedPublicHandle(handle)) {
            throw new MailException(
                    "This handle is reserved and cannot be registered by public users.",
                    ERR_RESERVED_HANDLE);
        }
    }

    public boolean isReservedPublicHandle(String username) {
        String handle = normalizeHandle(username);
        for (String prefix : RESERVED_PREFIXES) {
            if (handle.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    public boolean isEligibleForInactivityCleanup(
            User user,
            boolean hasActiveSubscription,
            LocalDateTime lastActivityAt,
            LocalDateTime now) {
        if (user == null || hasActiveSubscription) {
            return false;
        }
        if (user.getAccountType() == AccountType.BUSINESS) {
            return false;
        }
        if (lastActivityAt == null) {
            return false;
        }
        return !lastActivityAt.isAfter(now.minusYears(2));
    }

    private String normalizeHandle(String username) {
        if (username == null) return "";
        String lower = username.trim().toLowerCase(Locale.ROOT);
        int at = lower.indexOf('@');
        return at >= 0 ? lower.substring(0, at) : lower;
    }
}
