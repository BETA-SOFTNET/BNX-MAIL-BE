package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SecurityPolicyServiceTest {

    private SecurityPolicyService service;
    private BCryptPasswordEncoder encoder;

    @BeforeEach
    void setUp() {
        service = new SecurityPolicyService();
        encoder = new BCryptPasswordEncoder();
    }

    @Test
    void bruteForceLockout_locksAfter5Attempts_15MinThen24Hours() {
        Instant t0 = Instant.parse("2026-12-13T10:00:00Z");
        for (int i = 0; i < 5; i++) {
            service.recordFailedAttempt("user@bnxmail.com", t0);
        }
        MailException lock1 = assertThrows(MailException.class, () ->
                service.checkLockout("user@bnxmail.com", t0.plusSeconds(60)));
        assertEquals(SecurityPolicyService.ERR_ACCOUNT_LOCKED, lock1.getErrorCode());

        // After 16 mins, unlocked; 5 more failures -> 24h lock
        Instant t1 = t0.plusSeconds(16 * 60);
        assertDoesNotThrow(() -> service.checkLockout("user@bnxmail.com", t1));
        for (int i = 0; i < 5; i++) {
            service.recordFailedAttempt("user@bnxmail.com", t1);
        }
        MailException lock2 = assertThrows(MailException.class, () ->
                service.checkLockout("user@bnxmail.com", t1.plusSeconds(3600)));
        assertEquals(SecurityPolicyService.ERR_ACCOUNT_LOCKED, lock2.getErrorCode());
    }

    @Test
    void newDeviceLock_blocksFor7DaysUnlessTrusted() {
        Instant seen = Instant.parse("2026-12-10T10:00:00Z");
        MailException ex = assertThrows(MailException.class, () ->
                service.checkNewDeviceSensitiveActionAllowed(seen, false, seen.plusSeconds(86400)));
        assertEquals(SecurityPolicyService.ERR_NEW_DEVICE_LOCKED, ex.getErrorCode());

        assertDoesNotThrow(() -> service.checkNewDeviceSensitiveActionAllowed(seen, true, seen.plusSeconds(86400)));
        assertDoesNotThrow(() -> service.checkNewDeviceSensitiveActionAllowed(seen, false, seen.plusSeconds(8 * 86400)));
    }

    @Test
    void passwordPolicy_blocksCommonUsernameMobileAndLast5() {
        String hash1 = encoder.encode("StrongPass#1");
        assertThrows(MailException.class, () ->
                service.validatePasswordPolicy("password123", "rahulkm123", "9876543210", List.of(hash1), encoder));
        assertThrows(MailException.class, () ->
                service.validatePasswordPolicy("myrahulkm123!", "rahulkm123", "9876543210", List.of(hash1), encoder));
        assertThrows(MailException.class, () ->
                service.validatePasswordPolicy("Pass9876543210!", "rahulkm123", "9876543210", List.of(hash1), encoder));
        assertThrows(MailException.class, () ->
                service.validatePasswordPolicy("StrongPass#1", "rahulkm123", "9876543210", List.of(hash1), encoder));
        assertDoesNotThrow(() ->
                service.validatePasswordPolicy("BrandNew#2026!", "rahulkm123", "9876543210", List.of(hash1), encoder));
    }

    @Test
    void impossibleTravel_blocksDistantLoginWithin30Minutes() {
        Instant t0 = Instant.parse("2026-12-13T10:00:00Z");
        assertDoesNotThrow(() -> service.checkImpossibleTravel("u1", "IN-KA", t0));
        MailException ex = assertThrows(MailException.class, () ->
                service.checkImpossibleTravel("u1", "US-NY", t0.plusSeconds(300)));
        assertEquals(SecurityPolicyService.ERR_IMPOSSIBLE_TRAVEL, ex.getErrorCode());
    }
}
