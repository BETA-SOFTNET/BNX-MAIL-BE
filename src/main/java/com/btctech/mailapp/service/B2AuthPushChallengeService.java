package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles B2Auth number-matching push approval ("Tap Yes" + number),
 * mandatory device binding (1 phone + 1 laptop), and no-Gmail recovery rules.
 */
@Slf4j
@Service
public class B2AuthPushChallengeService {

    public static final String ERR_GMAIL_NOT_ALLOWED = "GMAIL_RECOVERY_NOT_ALLOWED";
    public static final String ERR_DEVICE_LIMIT_REACHED = "TRUSTED_DEVICE_LIMIT_REACHED";
    public static final String ERR_CHALLENGE_NOT_FOUND = "B2AUTH_CHALLENGE_NOT_FOUND";
    public static final String ERR_CHALLENGE_EXPIRED = "B2AUTH_CHALLENGE_EXPIRED";
    public static final String ERR_NUMBER_MISMATCH = "B2AUTH_NUMBER_MISMATCH";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long CHALLENGE_TTL_SECONDS = 120;

    public enum ChallengeStatus {
        PENDING, APPROVED, DENIED, EXPIRED
    }

    public enum DeviceType {
        PHONE, LAPTOP
    }

    public record PushChallenge(
            String challengeId,
            Long userId,
            String newDeviceId,
            DeviceType deviceType,
            int targetNumber,
            List<Integer> options,
            ChallengeStatus status,
            Instant expiresAt) {
    }

    private final Map<String, PushChallenge> challenges = new ConcurrentHashMap<>();
    private final Map<Long, Map<DeviceType, String>> trustedDevices = new ConcurrentHashMap<>();

    public void validateRecoveryEmail(String recoveryEmail) {
        if (recoveryEmail == null || recoveryEmail.isBlank()) {
            return;
        }
        String lower = recoveryEmail.trim().toLowerCase(Locale.ROOT);
        if (lower.endsWith("@gmail.com") || lower.endsWith("@googlemail.com")) {
            throw new MailException(
                    "Gmail is not allowed for recovery. Use a secondary @bnxmail.com address, Beta Recovery Key, or trusted-device/admin approval.",
                    ERR_GMAIL_NOT_ALLOWED);
        }
    }

    public boolean isTrustedDevice(Long userId, String deviceId) {
        if (userId == null || deviceId == null) return false;
        Map<DeviceType, String> map = trustedDevices.get(userId);
        return map != null && map.containsValue(deviceId);
    }

    public void bindTrustedDevice(Long userId, String deviceId, DeviceType type) {
        if (userId == null || deviceId == null || type == null) {
            throw new MailException("Device details are required.", "INVALID_DEVICE");
        }
        trustedDevices.compute(userId, (id, existing) -> {
            Map<DeviceType, String> map = existing != null ? new EnumMap<>(existing) : new EnumMap<>(DeviceType.class);
            String current = map.get(type);
            if (current != null && !current.equals(deviceId)) {
                throw new MailException(
                        "Trusted device limit reached for " + type + " (max 1 phone + 1 laptop).",
                        ERR_DEVICE_LIMIT_REACHED);
            }
            map.put(type, deviceId);
            return map;
        });
    }

    public PushChallenge createChallenge(Long userId, String newDeviceId, DeviceType deviceType) {
        int target = 10 + RANDOM.nextInt(90);
        Set<Integer> optionSet = new LinkedHashSet<>();
        optionSet.add(target);
        while (optionSet.size() < 3) {
            optionSet.add(10 + RANDOM.nextInt(90));
        }
        List<Integer> options = new ArrayList<>(optionSet);
        Collections.shuffle(options, RANDOM);

        String challengeId = UUID.randomUUID().toString();
        PushChallenge challenge = new PushChallenge(
                challengeId, userId, newDeviceId, deviceType,
                target, options, ChallengeStatus.PENDING,
                Instant.now().plusSeconds(CHALLENGE_TTL_SECONDS));
        challenges.put(challengeId, challenge);
        log.info("[B2AUTH] Created push challenge {} for user {} (target={})", challengeId, userId, target);
        return challenge;
    }

    public PushChallenge getStatus(String challengeId) {
        PushChallenge c = challenges.get(challengeId);
        if (c == null) {
            throw new MailException("Challenge not found.", ERR_CHALLENGE_NOT_FOUND);
        }
        if (c.status() == ChallengeStatus.PENDING && Instant.now().isAfter(c.expiresAt())) {
            PushChallenge expired = new PushChallenge(
                    c.challengeId(), c.userId(), c.newDeviceId(), c.deviceType(),
                    c.targetNumber(), c.options(), ChallengeStatus.EXPIRED, c.expiresAt());
            challenges.put(challengeId, expired);
            return expired;
        }
        return c;
    }

    public PushChallenge respondToChallenge(String challengeId, boolean approved, Integer selectedNumber) {
        PushChallenge c = getStatus(challengeId);
        if (c.status() == ChallengeStatus.EXPIRED) {
            throw new MailException("Push approval request expired.", ERR_CHALLENGE_EXPIRED);
        }
        if (!approved) {
            PushChallenge denied = new PushChallenge(
                    c.challengeId(), c.userId(), c.newDeviceId(), c.deviceType(),
                    c.targetNumber(), c.options(), ChallengeStatus.DENIED, c.expiresAt());
            challenges.put(challengeId, denied);
            return denied;
        }
        if (selectedNumber == null || selectedNumber != c.targetNumber()) {
            throw new MailException("Selected number does not match.", ERR_NUMBER_MISMATCH);
        }
        PushChallenge ok = new PushChallenge(
                c.challengeId(), c.userId(), c.newDeviceId(), c.deviceType(),
                c.targetNumber(), c.options(), ChallengeStatus.APPROVED, c.expiresAt());
        challenges.put(challengeId, ok);
        return ok;
    }
}
