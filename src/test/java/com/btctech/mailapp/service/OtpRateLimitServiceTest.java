package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class OtpRateLimitServiceTest {

    private OtpRateLimitService service;

    @BeforeEach
    void setUp() {
        service = new OtpRateLimitService();
        service.setCooldownSeconds(60);
        service.setMaxPerDay(3);
    }

    @Test
    void enforcesCooldownAndDailyLimit_thenResetsTomorrow() {
        LocalDate today = LocalDate.of(2026, 12, 13);
        Instant t0 = Instant.parse("2026-12-13T10:00:00Z");

        assertDoesNotThrow(() -> service.checkAndRecord("MOBILE", "9876543210", today, t0));

        // Cooldown within 60s
        MailException cooldownEx = assertThrows(MailException.class, () ->
                service.checkAndRecord("MOBILE", "9876543210", today, t0.plusSeconds(10)));
        assertEquals(OtpRateLimitService.ERR_OTP_COOLDOWN, cooldownEx.getErrorCode());

        // 2nd and 3rd succeed after cooldown
        assertDoesNotThrow(() -> service.checkAndRecord("MOBILE", "9876543210", today, t0.plusSeconds(65)));
        assertDoesNotThrow(() -> service.checkAndRecord("MOBILE", "9876543210", today, t0.plusSeconds(130)));

        // 4th on same day blocked
        MailException dailyEx = assertThrows(MailException.class, () ->
                service.checkAndRecord("MOBILE", "9876543210", today, t0.plusSeconds(200)));
        assertEquals(OtpRateLimitService.ERR_OTP_DAILY_LIMIT, dailyEx.getErrorCode());

        // Resets tomorrow
        LocalDate tomorrow = today.plusDays(1);
        assertDoesNotThrow(() -> service.checkAndRecord("MOBILE", "9876543210", tomorrow, t0.plusSeconds(86400)));
    }
}
