package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class B2AuthPushChallengeServiceTest {

    private B2AuthPushChallengeService service;

    @BeforeEach
    void setUp() {
        service = new B2AuthPushChallengeService();
    }

    @Test
    void numberMatchingApproval_succeedsOnlyWithCorrectNumber() {
        var challenge = service.createChallenge(10L, "laptop-1", B2AuthPushChallengeService.DeviceType.LAPTOP);
        assertEquals(B2AuthPushChallengeService.ChallengeStatus.PENDING, challenge.status());
        assertEquals(3, challenge.options().size());
        assertTrue(challenge.options().contains(challenge.targetNumber()));

        int wrongNumber = challenge.options().stream()
                .filter(n -> n != challenge.targetNumber())
                .findFirst().orElseThrow();
        MailException ex = assertThrows(MailException.class, () ->
                service.respondToChallenge(challenge.challengeId(), true, wrongNumber));
        assertEquals(B2AuthPushChallengeService.ERR_NUMBER_MISMATCH, ex.getErrorCode());

        var approved = service.respondToChallenge(challenge.challengeId(), true, challenge.targetNumber());
        assertEquals(B2AuthPushChallengeService.ChallengeStatus.APPROVED, approved.status());
    }

    @Test
    void recoveryEmail_blocksGmail() {
        MailException ex = assertThrows(MailException.class, () ->
                service.validateRecoveryEmail("user@gmail.com"));
        assertEquals(B2AuthPushChallengeService.ERR_GMAIL_NOT_ALLOWED, ex.getErrorCode());
        assertDoesNotThrow(() -> service.validateRecoveryEmail("backup@bnxmail.com"));
    }

    @Test
    void deviceBinding_enforcesOnePhoneAndOneLaptop() {
        service.bindTrustedDevice(1L, "phone-1", B2AuthPushChallengeService.DeviceType.PHONE);
        service.bindTrustedDevice(1L, "laptop-1", B2AuthPushChallengeService.DeviceType.LAPTOP);

        MailException ex = assertThrows(MailException.class, () ->
                service.bindTrustedDevice(1L, "phone-2", B2AuthPushChallengeService.DeviceType.PHONE));
        assertEquals(B2AuthPushChallengeService.ERR_DEVICE_LIMIT_REACHED, ex.getErrorCode());
    }
}
