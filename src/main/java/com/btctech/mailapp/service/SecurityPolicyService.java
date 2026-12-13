package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enforces Brute-Force Lockout, 7-Day New-Device Lock, Password Rules, and Impossible Travel checks.
 */
@Slf4j
@Service
public class SecurityPolicyService {

    public static final String ERR_ACCOUNT_LOCKED = "ACCOUNT_LOCKED";
    public static final String ERR_NEW_DEVICE_LOCKED = "NEW_DEVICE_LOCKED";
    public static final String ERR_PASSWORD_POLICY = "PASSWORD_POLICY_VIOLATION";
    public static final String ERR_IMPOSSIBLE_TRAVEL = "IMPOSSIBLE_TRAVEL_DETECTED";

    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final Duration FIRST_LOCK_DURATION = Duration.ofMinutes(15);
    private static final Duration ESCALATED_LOCK_DURATION = Duration.ofHours(24);
    private static final Duration NEW_DEVICE_LOCK_DURATION = Duration.ofDays(7);
    private static final Duration IMPOSSIBLE_TRAVEL_WINDOW = Duration.ofMinutes(30);

    private static final Set<String> COMMON_LEAKED_PASSWORDS = Set.of(
            "password", "123456", "12345678", "123456789", "qwerty",
            "abc123", "password123", "admin123", "letmein", "welcome", "iloveyou");

    private final Map<String, LockoutState> lockouts = new ConcurrentHashMap<>();
    private final Map<String, LoginLocation> lastLogins = new ConcurrentHashMap<>();

    public void checkLockout(String key, Instant now) {
        if (key == null) return;
        LockoutState state = lockouts.get(key.toLowerCase(Locale.ROOT));
        if (state != null && state.lockedUntil != null && now.isBefore(state.lockedUntil)) {
            long mins = Math.max(1, Duration.between(now, state.lockedUntil).toMinutes());
            throw new MailException(
                    "Too many failed attempts. Account locked for " + mins + " minute(s).",
                    ERR_ACCOUNT_LOCKED);
        }
    }

    public void recordFailedAttempt(String key, Instant now) {
        if (key == null) return;
        lockouts.compute(key.toLowerCase(Locale.ROOT), (k, existing) -> {
            if (existing == null) {
                return new LockoutState(1, 0, null);
            }
            int nextAttempts = existing.attempts + 1;
            if (nextAttempts >= MAX_FAILED_ATTEMPTS) {
                int nextEscalations = existing.lockCount + 1;
                Duration lockDuration = nextEscalations == 1 ? FIRST_LOCK_DURATION : ESCALATED_LOCK_DURATION;
                log.warn("[SECURITY] Locking {} for {} (escalation #{})", k, lockDuration, nextEscalations);
                return new LockoutState(0, nextEscalations, now.plus(lockDuration));
            }
            return new LockoutState(nextAttempts, existing.lockCount, existing.lockedUntil);
        });
    }

    public void clearLockout(String key) {
        if (key != null) {
            lockouts.remove(key.toLowerCase(Locale.ROOT));
        }
    }

    public void checkNewDeviceSensitiveActionAllowed(Instant deviceFirstSeenAt, boolean trustedDeviceApproved, Instant now) {
        if (trustedDeviceApproved || deviceFirstSeenAt == null) {
            return;
        }
        if (Duration.between(deviceFirstSeenAt, now).compareTo(NEW_DEVICE_LOCK_DURATION) < 0) {
            throw new MailException(
                    "Sensitive actions (changing recovery contact, disabling 2FA, or transferring Business ID) are locked for 7 days on a new device unless approved by a trusted device.",
                    ERR_NEW_DEVICE_LOCKED);
        }
    }

    public void validatePasswordPolicy(
            String newPassword,
            String username,
            String mobileNumber,
            List<String> lastFivePasswordHashes,
            PasswordEncoder passwordEncoder) {

        if (newPassword == null || newPassword.length() < 8) {
            throw new MailException("Password must be at least 8 characters long.", ERR_PASSWORD_POLICY);
        }
        String lower = newPassword.toLowerCase(Locale.ROOT);
        if (COMMON_LEAKED_PASSWORDS.contains(lower)) {
            throw new MailException("This password is too common or leaked. Choose a stronger password.", ERR_PASSWORD_POLICY);
        }
        if (username != null && !username.isBlank() && lower.contains(username.toLowerCase(Locale.ROOT))) {
            throw new MailException("Password cannot contain your username.", ERR_PASSWORD_POLICY);
        }
        if (mobileNumber != null) {
            String digits = mobileNumber.replaceAll("[^0-9]", "");
            if (digits.length() >= 6 && newPassword.contains(digits.substring(digits.length() - 6))) {
                throw new MailException("Password cannot contain your mobile number.", ERR_PASSWORD_POLICY);
            }
        }
        if (lastFivePasswordHashes != null && passwordEncoder != null) {
            int limit = Math.min(5, lastFivePasswordHashes.size());
            for (int i = 0; i < limit; i++) {
                String oldHash = lastFivePasswordHashes.get(i);
                if (oldHash != null && passwordEncoder.matches(newPassword, oldHash)) {
                    throw new MailException("Cannot reuse any of your last 5 passwords.", ERR_PASSWORD_POLICY);
                }
            }
        }
    }

    public void checkImpossibleTravel(String userIdKey, String regionOrCountry, Instant now) {
        if (userIdKey == null || regionOrCountry == null || regionOrCountry.isBlank()) {
            return;
        }
        String key = userIdKey.toLowerCase(Locale.ROOT);
        String region = regionOrCountry.trim().toLowerCase(Locale.ROOT);
        LoginLocation prev = lastLogins.get(key);
        if (prev != null && !prev.region.equals(region)
                && Duration.between(prev.timestamp, now).compareTo(IMPOSSIBLE_TRAVEL_WINDOW) < 0) {
            log.warn("[SECURITY] Impossible travel for {}: {} -> {} within {}m",
                    key, prev.region, region, Duration.between(prev.timestamp, now).toMinutes());
            throw new MailException(
                    "Suspicious login from a distant location. OTP and 2FA verification required.",
                    ERR_IMPOSSIBLE_TRAVEL);
        }
        lastLogins.put(key, new LoginLocation(region, now));
    }

    private record LockoutState(int attempts, int lockCount, Instant lockedUntil) {
    }

    private record LoginLocation(String region, Instant timestamp) {
    }
}
