package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enforces per-target OTP cooldown and daily request limits across all OTP flows.
 */
@Slf4j
@Service
public class OtpRateLimitService {

    public static final String ERR_OTP_COOLDOWN = "OTP_COOLDOWN";
    public static final String ERR_OTP_DAILY_LIMIT = "OTP_DAILY_LIMIT_EXCEEDED";

    @Value("${otp.rate-limit.cooldown-seconds:60}")
    private int cooldownSeconds = 60;

    @Value("${otp.rate-limit.max-per-day:5}")
    private int maxPerDay = 5;

    private final Map<String, OtpUsage> usageMap = new ConcurrentHashMap<>();

    public void setCooldownSeconds(int cooldownSeconds) {
        this.cooldownSeconds = cooldownSeconds;
    }

    public void setMaxPerDay(int maxPerDay) {
        this.maxPerDay = maxPerDay;
    }

    public void checkAndRecord(String flow, String target) {
        checkAndRecord(flow, target, LocalDate.now(), Instant.now());
    }

    void checkAndRecord(String flow, String target, LocalDate today, Instant now) {
        if (target == null || target.trim().isEmpty()) {
            return;
        }
        String key = (flow != null ? flow.toUpperCase() : "OTP") + ":" + target.trim().toLowerCase();

        usageMap.compute(key, (k, existing) -> {
            if (existing == null || !existing.date.equals(today)) {
                return new OtpUsage(today, 1, now);
            }

            long secondsSinceLast = Duration.between(existing.lastSentAt, now).getSeconds();
            if (secondsSinceLast < cooldownSeconds) {
                long wait = cooldownSeconds - secondsSinceLast;
                throw new MailException(
                        "Please wait " + wait + " seconds before requesting a new OTP.",
                        ERR_OTP_COOLDOWN);
            }

            if (existing.count >= maxPerDay) {
                log.warn("[OTP LIMIT] Daily limit reached for {}", k);
                throw new MailException(
                        "Daily OTP limit reached. Please try again tomorrow.",
                        ERR_OTP_DAILY_LIMIT);
            }

            return new OtpUsage(today, existing.count + 1, now);
        });
    }

    private record OtpUsage(LocalDate date, int count, Instant lastSentAt) {
    }
}
