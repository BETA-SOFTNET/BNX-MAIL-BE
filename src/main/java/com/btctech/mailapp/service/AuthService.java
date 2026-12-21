package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.LoginResponseData;
import com.btctech.mailapp.dto.TokenRefreshRequest;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.RefreshToken;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.RefreshTokenRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import com.btctech.mailapp.dto.RecoveryOptionsResponse;
import com.btctech.mailapp.dto.SendOtpRequest;
import com.btctech.mailapp.dto.ResetPasswordRequest;
import com.btctech.mailapp.entity.PasswordResetToken;
import com.btctech.mailapp.repository.PasswordResetTokenRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import java.security.SecureRandom;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Service
public class AuthService {

    @Value("${spring.mail.from:${SPRING_MAIL_FROM:${mail.from:${MAIL_FROM:${spring.mail.username:${SPRING_MAIL_USERNAME:noreply@bnxmail.com}}}}}}")
    private String mailFrom;

    @Value("${spring.mail.host:${SPRING_MAIL_HOST:${mail.smtp.host:${SMTP_HOST:}}}}")
    private String smtpHost;

    @Value("${spring.mail.username:${SPRING_MAIL_USERNAME:${mail.smtp.username:${SMTP_USERNAME:}}}}")
    private String smtpUsername;

    @Value("${spring.mail.password:${SPRING_MAIL_PASSWORD:${mail.smtp.password:${SMTP_PASSWORD:}}}}")
    private String smtpPassword;

    @Value("${spring.mail.properties.mail.smtp.auth:${SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH:${SPRING_MAIL_AUTH:${mail.smtp.auth:${SMTP_AUTH:true}}}}}")
    private boolean smtpAuth;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private B2AuthRecoveryDeliveryService b2AuthRecoveryDeliveryService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private OAuthRevocationSseService oAuthRevocationSseService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private OAuthService oAuthService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MobileAccountLimitService mobileAccountLimitService;

    private boolean isSmtpConfigMissing() {
        if (smtpHost == null || smtpHost.trim().isEmpty()
                || "localhost".equalsIgnoreCase(smtpHost.trim())
                || "127.0.0.1".equals(smtpHost.trim())) {
            return true;
        }
        if (smtpAuth && (smtpUsername == null || smtpUsername.trim().isEmpty() || smtpPassword == null
                || smtpPassword.trim().isEmpty())) {
            return true;
        }
        return false;
    }

    @Value("${sms.provider.authkey:${SMS_PROVIDER_AUTHKEY:${SMS_AUTH_KEY:${MSG91_AUTH_KEY:${MSG91_AUTHKEY:${MSG91_KEY:${sms.auth.key:${sms_auth_key:}}}}}}}}")
    private String smsAuthKey;

    @Value("${sms.provider.templateId:${SMS_PROVIDER_TEMPLATEID:${SMS_TEMPLATE_ID:${MSG91_TEMPLATE_ID:${MSG91_FLOW_TEMPLATE_ID:${sms.template.id:${sms_template_id:}}}}}}}")
    private String smsTemplateId;

    @Value("${sms.provider.forgotPasswordTemplateId:${SMS_PROVIDER_FORGOTPASSWORDTEMPLATEID:${SMS_FORGOT_PASSWORD_TEMPLATE_ID:${MSG91_FORGOT_PASSWORD_TEMPLATE_ID:${sms.forgot.password.template.id:${sms_forgot_password_template_id:}}}}}}}")
    private String smsForgotPasswordTemplateId;

    @Value("${sms.provider.senderId:${SMS_PROVIDER_SENDERID:${SMS_SENDER_ID:${MSG91_SENDER_ID:${sms.sender.id:${sms_sender_id:BNXML}}}}}}")
    private String smsSenderId;

    public static final String ERR_PARENT_BUSINESS_BLOCKED =
            "This is a Business Account. You cannot create a Child Account using this account.";
    public static final String ERR_PARENT_CHILD_BLOCKED =
            "A child account cannot be used as a parent email address.";
    public static final String ERR_PARENT_INELIGIBLE =
            "Only eligible Personal Accounts can create a Child Account.";
    public static final String ERR_PARENT_OTP_DELIVERY =
            "Unable to send the verification code. Please try again later.";

    private final java.util.Map<String, ParentOtpData> parentOtpCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, VerifiedParentConsent> verifiedParentConsentCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> parentOtpInFlightEmails = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, MobileOtpData> mobileOtpCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, RecoveryContactOtpData> recoveryContactOtpCache = new java.util.concurrent.ConcurrentHashMap<>();

    private static class VerifiedParentConsent {
        private final Long parentUserId;
        private final java.time.Instant expiryTime;

        private VerifiedParentConsent(Long parentUserId, int minutesToLive) {
            this.parentUserId = parentUserId;
            this.expiryTime = java.time.Instant.now().plus(java.time.Duration.ofMinutes(minutesToLive));
        }

        private boolean isExpired() {
            return java.time.Instant.now().isAfter(expiryTime);
        }
    }

    private static class RecoveryContactOtpData {
        private final Long userId;
        private final String target;
        private final String contact;
        private final String otp;
        private final java.time.LocalDateTime expiryTime;
        private final java.time.Instant createdAt;
        private int attempts;

        public RecoveryContactOtpData(Long userId, String target, String contact, String otp, int minutesToLive) {
            this.userId = userId;
            this.target = target;
            this.contact = contact;
            this.otp = otp;
            this.expiryTime = java.time.LocalDateTime.now().plusMinutes(minutesToLive);
            this.createdAt = java.time.Instant.now();
            this.attempts = 0;
        }

        public boolean isExpired() {
            return java.time.LocalDateTime.now().isAfter(expiryTime);
        }
    }

    private static class ParentOtpData {
        private final String otp;
        private final java.time.LocalDateTime expiryTime;
        private final java.time.Instant createdAt;
        private int attempts;

        public ParentOtpData(String otp, int minutesToLive) {
            this.otp = otp;
            this.expiryTime = java.time.LocalDateTime.now().plusMinutes(minutesToLive);
            this.createdAt = java.time.Instant.now();
            this.attempts = 0;
        }

        public boolean isExpired() {
            return java.time.LocalDateTime.now().isAfter(expiryTime);
        }
    }

    private static class MobileOtpData {
        private final String otp;
        private final java.time.LocalDateTime expiryTime;
        private final java.time.Instant createdAt;

        public MobileOtpData(String otp, int minutesToLive) {
            this.otp = otp;
            this.expiryTime = java.time.LocalDateTime.now().plusMinutes(minutesToLive);
            this.createdAt = java.time.Instant.now();
        }

        public boolean isExpired() {
            return java.time.LocalDateTime.now().isAfter(expiryTime);
        }
    }

    public void sendParentOtp(String parentEmail) {
        sendParentOtp(parentEmail, null, null);
    }

    public void sendParentOtp(String parentEmail, String parentName, String parentPhone) {
        if (parentEmail == null || parentEmail.trim().isEmpty()) {
            throw new MailException("Parent email is required");
        }
        String normalizedEmail = parentEmail.trim().toLowerCase(java.util.Locale.ROOT);
        if (!normalizedEmail.matches("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")) {
            throw new MailException("Please enter a valid parent email address.");
        }
        if (parentPhone != null && !parentPhone.trim().isEmpty()) {
            String digitsOnly = parentPhone.replaceAll("[^0-9]", "");
            if (digitsOnly.length() < 7 || digitsOnly.length() > 15) {
                throw new MailException("Please enter a valid parent phone number.");
            }
        }

        validateAndResolveEligibleParent(normalizedEmail);

        if (!parentOtpInFlightEmails.add(normalizedEmail)) {
            throw new MailException("A verification code request is already in progress. Please wait a moment.");
        }

        try {
            // Enforce 60-second cooldown per normalized parent email after a successful dispatch
            ParentOtpData existing = parentOtpCache.get(normalizedEmail);
            if (existing != null && !existing.isExpired()) {
                long secondsPassed = java.time.Duration.between(existing.createdAt, java.time.Instant.now()).getSeconds();
                if (secondsPassed < 60) {
                    long waitTime = 60 - secondsPassed;
                    throw new MailException(
                            "Please wait " + waitTime + " seconds before requesting a new verification code.",
                            OtpRateLimitService.ERR_OTP_COOLDOWN);
                }
            }

            java.security.SecureRandom random = new java.security.SecureRandom();
            int otpValue = 100000 + random.nextInt(900000);
            String otp = String.valueOf(otpValue);

            // Dispatch strictly to the entered parentEmail BEFORE caching OTP so failed sends never lock out retries
            sendParentOtpEmail(normalizedEmail, otp, parentName);
            verifiedParentConsentCache.remove(normalizedEmail);
            parentOtpCache.put(normalizedEmail, new ParentOtpData(otp, 15));
            log.info("✓ Parent signup OTP sent to masked recipient: {}", maskEmail(normalizedEmail));
        } finally {
            parentOtpInFlightEmails.remove(normalizedEmail);
        }
    }

    public static User resolveEligiblePersonalParent(java.util.List<User> matchedUsers) {
        if (matchedUsers == null || matchedUsers.isEmpty()) {
            throw new MailException(ERR_PARENT_INELIGIBLE);
        }

        User eligiblePersonal = matchedUsers.stream()
                .filter(u -> u != null
                        && Boolean.TRUE.equals(u.getActive())
                        && u.getAccountType() == com.btctech.mailapp.entity.AccountType.PUBLIC
                        && !Boolean.TRUE.equals(u.getIsSubId()))
                .findFirst()
                .orElse(null);
        if (eligiblePersonal != null) {
            return eligiblePersonal;
        }

        boolean hasBusinessMatch = matchedUsers.stream()
                .anyMatch(u -> u != null && u.getAccountType() == com.btctech.mailapp.entity.AccountType.BUSINESS);
        if (hasBusinessMatch) {
            throw new MailException(ERR_PARENT_BUSINESS_BLOCKED);
        }

        boolean hasChildMatch = matchedUsers.stream()
                .anyMatch(u -> u != null && u.getAccountType() == com.btctech.mailapp.entity.AccountType.CHILD);
        if (hasChildMatch) {
            throw new MailException(ERR_PARENT_CHILD_BLOCKED);
        }

        throw new MailException(ERR_PARENT_INELIGIBLE);
    }

    public User validateAndResolveEligibleParent(String normalizedEmail) {
        if (userRepository == null || normalizedEmail == null || normalizedEmail.trim().isEmpty()) {
            throw new MailException(ERR_PARENT_INELIGIBLE);
        }
        String cleanEmail = normalizedEmail.trim().toLowerCase(java.util.Locale.ROOT);
        java.util.List<User> matchedUsers = new java.util.ArrayList<>();
        java.util.List<User> mailOwners = userRepository.findAllByMailAccountEmailIgnoreCase(cleanEmail);
        if (mailOwners != null) {
            matchedUsers.addAll(mailOwners);
        }
        userRepository.findFirstByEmailIgnoreCase(cleanEmail).ifPresent(directUser -> {
            boolean alreadyIncluded = matchedUsers.stream()
                    .anyMatch(u -> u != null && u.getId() != null && u.getId().equals(directUser.getId()));
            if (!alreadyIncluded) {
                matchedUsers.add(directUser);
            }
        });

        boolean hasInactiveMailbox = false;
        if (mailAccountRepository != null) {
            java.util.List<MailAccount> mailboxes = new java.util.ArrayList<>();
            mailAccountRepository.findByEmail(cleanEmail).ifPresent(mailboxes::add);
            java.util.List<MailAccount> ignoreCaseBoxes = mailAccountRepository.findAllByEmailIgnoreCase(cleanEmail);
            if (ignoreCaseBoxes != null) {
                for (MailAccount box : ignoreCaseBoxes) {
                    if (box != null && mailboxes.stream().noneMatch(m -> java.util.Objects.equals(m.getId(), box.getId()))) {
                        mailboxes.add(box);
                    }
                }
            }
            if (!mailboxes.isEmpty()) {
                boolean anyActiveBox = mailboxes.stream().anyMatch(box -> !Boolean.FALSE.equals(box.getActive()));
                if (!anyActiveBox) {
                    hasInactiveMailbox = true;
                }
                for (MailAccount box : mailboxes) {
                    if (box != null && box.getUserId() != null) {
                        userRepository.findById(box.getUserId()).ifPresent(boxOwner -> {
                            boolean alreadyIncluded = matchedUsers.stream()
                                    .anyMatch(u -> u != null && u.getId() != null && u.getId().equals(boxOwner.getId()));
                            if (!alreadyIncluded) {
                                matchedUsers.add(boxOwner);
                            }
                        });
                    }
                }
            }
        }

        if (hasInactiveMailbox && matchedUsers.stream().allMatch(u -> u == null || u.getAccountType() == com.btctech.mailapp.entity.AccountType.PUBLIC)) {
            throw new MailException(ERR_PARENT_INELIGIBLE);
        }

        return resolveEligiblePersonalParent(matchedUsers);
    }

    private boolean hasConfiguredParentJavaMailTransport() {
        if (smtpHost == null || smtpHost.trim().isEmpty()) {
            return false;
        }
        String trimmedHost = smtpHost.trim();
        boolean hasCredentials = smtpUsername != null && !smtpUsername.trim().isEmpty()
                && smtpPassword != null && !smtpPassword.trim().isEmpty();
        if (("localhost".equalsIgnoreCase(trimmedHost) || "127.0.0.1".equals(trimmedHost)) && !hasCredentials) {
            return false;
        }
        return !smtpAuth || hasCredentials;
    }

    private void sendParentOtpEmail(String toAddress, String otp, String parentName) {
        String recipient = toAddress.trim().toLowerCase(java.util.Locale.ROOT);
        String fromAddress = (mailFrom != null && !mailFrom.trim().isEmpty()) ? mailFrom.trim()
                : "noreply@bnxmail.com";
        String greeting = (parentName != null && !parentName.trim().isEmpty())
                ? "Hello " + parentName.trim() + ",\n\n"
                : "";
        String subject = "BNX Mail Parent Consent Verification";
        String body = greeting
                + "Your verification code is: " + otp
                + "\nUse this code to verify your contact details and approve your child's BNX Mail account registration.\nThis code will expire in 15 minutes.";
        String failureMessage = ERR_PARENT_OTP_DELIVERY;

        if (b2AuthRecoveryDeliveryService != null
                && (b2AuthRecoveryDeliveryService.hasDedicatedSmtpConfig() || !hasConfiguredParentJavaMailTransport())) {
            b2AuthRecoveryDeliveryService.sendCustomOtpEmail(recipient, subject, body, fromAddress, failureMessage);
            return;
        }

        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(fromAddress);
            message.setTo(recipient);
            message.setSubject(subject);
            message.setText(body);
            javaMailSender.send(message);
            log.info("Sent parent OTP verification email via primary JavaMailSender to masked recipient: {}",
                    maskEmail(recipient));
        } catch (Exception primaryEx) {
            // If configured SMTP username is an email different from MAIL_FROM (e.g. noreply@bnxmail.com), retry with smtpUsername
            if (smtpUsername != null && !smtpUsername.trim().isEmpty() && smtpUsername.contains("@")
                    && !smtpUsername.trim().equalsIgnoreCase(fromAddress)) {
                String authFrom = smtpUsername.trim();
                try {
                    SimpleMailMessage retryMsg = new SimpleMailMessage();
                    retryMsg.setFrom(authFrom);
                    retryMsg.setTo(recipient);
                    retryMsg.setSubject(subject);
                    retryMsg.setText(body);
                    javaMailSender.send(retryMsg);
                    log.info("Sent parent OTP verification email via primary JavaMailSender (auth sender) to masked recipient: {}",
                            maskEmail(recipient));
                    return;
                } catch (Exception authSenderEx) {
                    primaryEx = authSenderEx;
                }
            }
            log.warn("Primary JavaMailSender failed for parent verification email (host={}, from={}) to {}: {}",
                    smtpHost, maskEmail(fromAddress), maskEmail(recipient), describeMailErrorChain(primaryEx));
            if (b2AuthRecoveryDeliveryService != null) {
                b2AuthRecoveryDeliveryService.sendCustomOtpEmail(recipient, subject, body, fromAddress, failureMessage);
                return;
            }
            log.error("Failed to send parent verification email to {}: {}",
                    maskEmail(recipient), describeMailErrorChain(primaryEx));
            throw new MailException(failureMessage, "EMAIL_DELIVERY_UNAVAILABLE",
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private String describeMailErrorChain(Throwable throwable) {
        if (throwable == null) {
            return "unknown error";
        }
        StringBuilder sb = new StringBuilder();
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth < 5) {
            if (depth > 0) {
                sb.append(" <- ");
            }
            sb.append(current.getClass().getSimpleName());
            if (current.getMessage() != null && !current.getMessage().isBlank()) {
                sb.append(": ").append(current.getMessage());
            }
            if (current instanceof jakarta.mail.MessagingException me && me.getNextException() != null) {
                current = me.getNextException();
            } else {
                current = current.getCause();
            }
            depth++;
        }
        return sb.toString();
    }

    public boolean verifyParentOtp(String parentEmail, String otp) {
        if (parentEmail == null || parentEmail.trim().isEmpty() || otp == null || otp.trim().isEmpty()) {
            throw new MailException("Parent email and OTP are required");
        }
        String key = parentEmail.trim().toLowerCase(java.util.Locale.ROOT);
        User eligibleParent = validateAndResolveEligibleParent(key);

        String cleanOtp = otp.trim();
        ParentOtpData data = parentOtpCache.get(key);
        if (data == null) {
            throw new MailException("OTP not found or expired");
        }
        if (data.isExpired()) {
            parentOtpCache.remove(key);
            throw new MailException("OTP has expired");
        }
        if (!data.otp.equals(cleanOtp)) {
            data.attempts++;
            if (data.attempts >= 5) {
                parentOtpCache.remove(key);
                throw new MailException("Too many incorrect attempts. Please request a new verification code.");
            }
            throw new MailException("Invalid OTP code");
        }
        parentOtpCache.remove(key);
        verifiedParentConsentCache.put(key, new VerifiedParentConsent(eligibleParent.getId(), 30));
        return true;
    }

    public void assertVerifiedParentConsentForChildRegistration(String parentEmail) {
        if (parentEmail == null || parentEmail.trim().isEmpty()) {
            throw new MailException("Verified parent email is required to create a Child Account.");
        }
        String key = parentEmail.trim().toLowerCase(java.util.Locale.ROOT);
        VerifiedParentConsent consent = verifiedParentConsentCache.get(key);
        if (consent == null) {
            throw new MailException("Please verify your parent email with OTP before creating a Child Account.");
        }
        if (consent.isExpired()) {
            verifiedParentConsentCache.remove(key);
            throw new MailException("Parent email verification has expired. Please request and verify a new OTP.");
        }
        User eligibleParent = validateAndResolveEligibleParent(key);
        if (consent.parentUserId != null && !consent.parentUserId.equals(eligibleParent.getId())) {
            throw new MailException("Verified parent account does not match the submitted parent email.");
        }
    }

    public void consumeVerifiedParentConsent(String parentEmail) {
        if (parentEmail == null || parentEmail.trim().isEmpty()) {
            return;
        }
        verifiedParentConsentCache.remove(parentEmail.trim().toLowerCase(java.util.Locale.ROOT));
    }

    private void sendSmsViaMsg91(String cleanMobile, String otp) {
        sendSmsViaMsg91(cleanMobile, otp, null);
    }

    /**
     * Resiliently resolve SMS authentication key from @Value injection or direct
     * environment lookup.
     * Prevents empty application.properties property (sms.provider.authkey="") from
     * masking
     * valid environment variables defined on host or container.
     */
    private String resolveSmsAuthKey() {
        if (smsAuthKey != null && !smsAuthKey.trim().isEmpty()) {
            return smsAuthKey.trim();
        }
        String[] candidateEnvVars = {
                "SMS_PROVIDER_AUTHKEY",
                "SMS_PROVIDER_AUTH_KEY",
                "SMS_AUTH_KEY",
                "MSG91_AUTH_KEY",
                "MSG91_AUTHKEY",
                "MSG91_KEY",
                "sms.provider.authkey",
                "sms.auth.key",
                "sms_auth_key"
        };
        for (String varName : candidateEnvVars) {
            String val = System.getenv(varName);
            if (val == null || val.trim().isEmpty()) {
                val = System.getProperty(varName);
            }
            if (val != null && !val.trim().isEmpty()) {
                log.info("[SMS CONFIG] Resolved SMS auth key from '{}'", varName);
                return val.trim();
            }
        }
        return null;
    }

    /**
     * Resiliently resolve Registration SMS Template ID / Flow ID.
     * Checks specificTemplateId, injected smsTemplateId, and queries OS environment
     * variables directly
     * to prevent empty application.properties property (sms.provider.templateId="")
     * from overriding valid environment variables.
     */
    private String resolveSmsTemplateId(String specificTemplateId) {
        if (specificTemplateId != null && !specificTemplateId.trim().isEmpty()) {
            return specificTemplateId.trim();
        }
        if (smsTemplateId != null && !smsTemplateId.trim().isEmpty()) {
            return smsTemplateId.trim();
        }
        String[] candidateEnvVars = {
                "SMS_PROVIDER_TEMPLATEID",
                "SMS_PROVIDER_TEMPLATE_ID",
                "SMS_TEMPLATE_ID",
                "MSG91_TEMPLATE_ID",
                "MSG91_FLOW_TEMPLATE_ID",
                "MSG91_FLOW_ID",
                "sms.provider.templateId",
                "sms.template.id",
                "sms_template_id"
        };
        for (String varName : candidateEnvVars) {
            String val = System.getenv(varName);
            if (val == null || val.trim().isEmpty()) {
                val = System.getProperty(varName);
            }
            if (val != null && !val.trim().isEmpty()) {
                log.info("[SMS CONFIG] Resolved Registration SMS Template ID from '{}'", varName);
                return val.trim();
            }
        }
        return null;
    }

    /**
     * Resiliently resolve Forgot Password / Recovery SMS Template ID.
     */
    private String resolveSmsForgotPasswordTemplateId() {
        if (smsForgotPasswordTemplateId != null && !smsForgotPasswordTemplateId.trim().isEmpty()) {
            return smsForgotPasswordTemplateId.trim();
        }
        String[] candidateEnvVars = {
                "SMS_PROVIDER_FORGOTPASSWORDTEMPLATEID",
                "SMS_PROVIDER_FORGOT_PASSWORD_TEMPLATE_ID",
                "SMS_FORGOT_PASSWORD_TEMPLATE_ID",
                "MSG91_FORGOT_PASSWORD_TEMPLATE_ID",
                "sms.provider.forgotPasswordTemplateId",
                "sms.forgot.password.template.id",
                "sms_forgot_password_template_id"
        };
        for (String varName : candidateEnvVars) {
            String val = System.getenv(varName);
            if (val == null || val.trim().isEmpty()) {
                val = System.getProperty(varName);
            }
            if (val != null && !val.trim().isEmpty()) {
                log.info("[SMS CONFIG] Resolved Forgot Password SMS Template ID from '{}'", varName);
                return val.trim();
            }
        }
        return null;
    }

    /**
     * Resiliently resolve SMS Template ID specifically for Recovery Phone
     * verification in Settings.
     * 1. Checks dedicated recovery environment variables
     * (SMS_PROVIDER_RECOVERYTEMPLATEID, etc.).
     * 2. Reuses the active, verified SMS template ID (resolveSmsTemplateId(null))
     * used by working mobile verification.
     * 3. Falls back to forgot password template only if no working registration
     * template is configured.
     */
    private String resolveRecoveryContactSmsTemplateId() {
        String[] candidateEnvVars = {
                "SMS_PROVIDER_RECOVERYTEMPLATEID",
                "SMS_PROVIDER_RECOVERY_TEMPLATE_ID",
                "SMS_RECOVERY_TEMPLATE_ID",
                "MSG91_RECOVERY_TEMPLATE_ID",
                "sms.provider.recoveryTemplateId",
                "sms.recovery.template.id"
        };
        for (String varName : candidateEnvVars) {
            String val = System.getenv(varName);
            if (val == null || val.trim().isEmpty()) {
                val = System.getProperty(varName);
            }
            if (val != null && !val.trim().isEmpty()) {
                log.info("[SMS CONFIG] Resolved dedicated Recovery SMS Template ID from '{}'", varName);
                return val.trim();
            }
        }
        // Reuse the verified active working SMS template ID (same MSG91 Flow ID
        // powering mobile verification)
        String workingTemplate = resolveSmsTemplateId(null);
        if (workingTemplate != null && !workingTemplate.trim().isEmpty()) {
            log.info("[SMS CONFIG] Reusing active working SMS template ID for recovery contact OTP");
            return workingTemplate.trim();
        }
        // Fallback to forgot password template if registration template is absent
        return resolveSmsForgotPasswordTemplateId();
    }

    void sendSmsViaMsg91(String cleanMobile, String otp, String specificTemplateId) {
        String templateIdToUse = resolveSmsTemplateId(specificTemplateId);
        String authKeyToUse = resolveSmsAuthKey();

        if (templateIdToUse == null || templateIdToUse.trim().isEmpty()) {
            log.error(
                    "[MSG91 DIAGNOSTIC] MSG91 Delivery blocked: Template ID is not configured (checked sms.provider.templateId and environment variables [SMS_PROVIDER_TEMPLATEID, SMS_PROVIDER_TEMPLATE_ID, SMS_TEMPLATE_ID, MSG91_TEMPLATE_ID, MSG91_FLOW_TEMPLATE_ID, MSG91_FLOW_ID]).");
            throw new MailException(
                    "SMS template ID is missing. Please configure 'SMS_PROVIDER_TEMPLATEID' in the server environment.");
        }

        if (authKeyToUse == null || authKeyToUse.trim().isEmpty()) {
            log.error("[MSG91 DIAGNOSTIC] MSG91 Delivery blocked: Auth key is not configured.");
            throw new MailException(
                    "SMS service authentication is not configured. Please contact support or use Email recovery.");
        }

        try {
            RestTemplate restTemplate = new RestTemplate();
            String url = "https://control.msg91.com/api/v5/flow";

            HttpHeaders headers = new HttpHeaders();
            headers.set("authkey", authKeyToUse);
            headers.set("Accept", "application/json");
            headers.set("Content-Type", "application/json");

            // Omit sender field if default "BNXML" or empty to allow MSG91 Flow's native
            // approved sender ID to handle delivery without rejection
            String senderField = (smsSenderId != null && !smsSenderId.trim().isEmpty()
                    && !"BNXML".equalsIgnoreCase(smsSenderId.trim()))
                            ? "  \"sender\": \"" + smsSenderId.trim() + "\",\n"
                            : "";

            String templateField = templateIdToUse.trim();

            String requestBody = "{\n" +
                    "  \"template_id\": \"" + templateField + "\",\n" +
                    "  \"short_url\": \"0\",\n" +
                    senderField +
                    "  \"recipients\": [\n" +
                    "    {\n" +
                    "      \"mobiles\": \"" + cleanMobile + "\",\n" +
                    "      \"num\": \"" + otp + "\",\n" +
                    "      \"NUM\": \"" + otp + "\",\n" +
                    "      \"VAR1\": \"" + otp + "\",\n" +
                    "      \"var1\": \"" + otp + "\",\n" +
                    "      \"OTP\": \"" + otp + "\",\n" +
                    "      \"otp\": \"" + otp + "\"\n" +
                    "    }\n" +
                    "  ]\n" +
                    "}";

            log.info(
                    "[MSG91 DIAGNOSTIC] Dispatching Flow API request -> URL: {}, Template ID: {}, Mobile: {}, Sender: {}",
                    url, templateField, maskPhone(cleanMobile),
                    (senderField.isEmpty() ? "Flow Native" : smsSenderId.trim()));

            HttpEntity<String> entity = new HttpEntity<>(requestBody, headers);
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            String responseBody = response.getBody();
            log.info("[MSG91 DIAGNOSTIC] MSG91 Flow Response -> Status: {}, Body: {}", response.getStatusCode(),
                    responseBody);

            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            if (responseBody != null) {
                com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(responseBody);
                if (root.has("type") && "error".equalsIgnoreCase(root.get("type").asText())) {
                    String errorMessage = root.has("message") ? root.get("message").asText() : "Unknown MSG91 Error";
                    log.error("[MSG91 DIAGNOSTIC] MSG91 rejected OTP SMS delivery: {}", errorMessage);
                    throw new MailException(errorMessage);
                }
            }
            log.info("✓ OTP SMS successfully dispatched via MSG91 to: {}", maskPhone(cleanMobile));
        } catch (MailException me) {
            throw me;
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            log.error("[MSG91 DIAGNOSTIC] MSG91 HTTP Error: status {}, body: {}", e.getStatusCode(),
                    e.getResponseBodyAsString());
            try {
                com.fasterxml.jackson.databind.JsonNode root = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(e.getResponseBodyAsString());
                String errorMessage = root.has("message") ? root.get("message").asText() : "SMS Provider Error";
                throw new MailException(errorMessage);
            } catch (Exception ex) {
                throw new MailException("Failed to send SMS: " + e.getStatusText());
            }
        } catch (Exception e) {
            log.error("Failed to send MSG91 OTP to masked mobile: {}", e.getMessage());
            throw new MailException("Failed to send SMS verification code. Please try again.");
        }
    }

    public void sendMobileOtp(String mobileNumber) {
        if (mobileNumber == null || mobileNumber.trim().isEmpty()) {
            throw new MailException("Mobile number is required");
        }
        String cleanMobile = normalizeMobileNumber(mobileNumber);
        if (cleanMobile.length() < 10) {
            throw new MailException("Invalid phone number format. Please provide a valid 10-digit mobile number.");
        }

        if (mobileAccountLimitService != null) {
            mobileAccountLimitService.validateOtpSendAllowed(cleanMobile);
        }

        // Enforce 60-second cooldown per mobile number
        String key = cleanMobile;
        MobileOtpData existing = mobileOtpCache.get(key);
        if (existing != null && !existing.isExpired()) {
            long secondsPassed = java.time.Duration.between(existing.createdAt, java.time.Instant.now()).getSeconds();
            if (secondsPassed < 60) {
                long waitTime = 60 - secondsPassed;
                throw new MailException("Please wait " + waitTime + " seconds before requesting a new code.");
            }
        }

        java.security.SecureRandom random = new java.security.SecureRandom();
        int otpValue = 100000 + random.nextInt(900000);
        String otp = String.valueOf(otpValue);

        // Registration OTP uses resolved registration template ID directly as in commit
        // 0ef70b6
        String templateId = resolveSmsTemplateId(null);
        sendSmsViaMsg91(cleanMobile, otp, templateId);
        mobileOtpCache.put(key, new MobileOtpData(otp, 15));
        log.info("✓ Mobile OTP generated and sent to: {}", maskPhone(cleanMobile));
    }

    public void sendRecoveryContactOtp(User user, String target, String contact) {
        if (user == null) {
            throw new com.btctech.mailapp.exception.MailSecurityException("Authentication required");
        }
        if (contact == null || contact.trim().isEmpty()) {
            throw new MailException("Recovery contact address or mobile number is required");
        }

        String normTarget = target != null ? target.trim().toLowerCase() : null;
        if (normTarget == null || (!"email".equals(normTarget) && !"phone".equals(normTarget)
                && !"mobile".equals(normTarget) && !"sms".equals(normTarget))) {
            if (contact.contains("@")) {
                normTarget = "email";
            } else if (contact.replaceAll("[^0-9]", "").length() >= 10) {
                normTarget = "phone";
            } else {
                throw new MailException("Invalid verification target. Must be 'email' or 'phone'");
            }
        } else if ("mobile".equals(normTarget) || "sms".equals(normTarget)) {
            normTarget = "phone";
        }

        String cleanContact = contact.trim();

        if ("email".equals(normTarget)) {
            if (!cleanContact.matches("^[A-Za-z0-9+_.-]+@(.+)$")) {
                throw new MailException("Please enter a valid recovery email address");
            }
            cleanContact = cleanContact.toLowerCase();
        } else {
            String digitsOnly = cleanContact.replaceAll("[^0-9]", "");
            if (digitsOnly.length() < 10) {
                throw new MailException("Recovery phone number must be exactly 10 digits");
            }
            cleanContact = digitsOnly.length() > 10 ? digitsOnly.substring(digitsOnly.length() - 10) : digitsOnly;
        }

        String cacheKey = user.getId() + ":" + normTarget;
        RecoveryContactOtpData existing = recoveryContactOtpCache.get(cacheKey);
        if (existing != null && !existing.isExpired()) {
            long secondsPassed = java.time.Duration.between(existing.createdAt, java.time.Instant.now()).getSeconds();
            if (secondsPassed < 60) {
                long waitTime = 60 - secondsPassed;
                throw new MailException("Please wait " + waitTime + " seconds before requesting a new code.");
            }
        }

        java.security.SecureRandom random = new java.security.SecureRandom();
        int otpValue = 100000 + random.nextInt(900000);
        String otp = String.valueOf(otpValue);

        if ("email".equals(normTarget)) {
            try {
                SimpleMailMessage message = new SimpleMailMessage();
                String fromAddress = (mailFrom != null && !mailFrom.trim().isEmpty()) ? mailFrom.trim()
                        : "noreply@bnxmail.com";
                message.setFrom(fromAddress);
                message.setTo(cleanContact);
                message.setSubject("BNX Mail Recovery Email Verification");
                message.setText("Your verification code for BNX Mail Recovery Email is: " + otp
                        + "\n\nUse this code to verify your recovery contact details in BNX Mail settings.\nThis code will expire in 15 minutes.\n\nIf you did not request this verification, please secure your account immediately.");
                javaMailSender.send(message);
                log.info("Sent recovery verification OTP email to masked recipient: {}", maskEmail(cleanContact));
            } catch (Exception e) {
                log.error("Failed to send recovery OTP email: {}", e.getMessage());
                throw new MailException(
                        "Failed to send verification email. Please check the email address or try again later.");
            }
        } else {
            String recoveryTemplate = resolveRecoveryContactSmsTemplateId();
            String mobileToSend = normalizeMobileNumber(cleanContact);
            sendSmsViaMsg91(mobileToSend, otp, recoveryTemplate);
            log.info("Dispatched recovery verification OTP SMS to: {}", maskPhone(mobileToSend));
        }

        // Cache after successful dispatch so cooldown and verification only apply to
        // delivered OTPs
        recoveryContactOtpCache.put(cacheKey,
                new RecoveryContactOtpData(user.getId(), normTarget, cleanContact, otp, 15));
    }

    public void verifyRecoveryContactOtp(User user, String target, String contact, String otp) {
        if (user == null) {
            throw new com.btctech.mailapp.exception.MailSecurityException("Authentication required");
        }
        if (contact == null || contact.trim().isEmpty()) {
            throw new MailException("Recovery contact address or mobile number is required");
        }
        if (otp == null || otp.trim().isEmpty()) {
            throw new MailException("OTP verification code is required");
        }

        String normTarget = target != null ? target.trim().toLowerCase() : null;
        if (normTarget == null || (!"email".equals(normTarget) && !"phone".equals(normTarget)
                && !"mobile".equals(normTarget) && !"sms".equals(normTarget))) {
            if (contact.contains("@")) {
                normTarget = "email";
            } else if (contact.replaceAll("[^0-9]", "").length() >= 10) {
                normTarget = "phone";
            } else {
                throw new MailException("Invalid verification target. Must be 'email' or 'phone'");
            }
        } else if ("mobile".equals(normTarget) || "sms".equals(normTarget)) {
            normTarget = "phone";
        }

        String cleanContact = contact.trim();
        if ("email".equals(normTarget)) {
            cleanContact = cleanContact.toLowerCase();
        } else {
            String digitsOnly = cleanContact.replaceAll("[^0-9]", "");
            cleanContact = digitsOnly.length() > 10 ? digitsOnly.substring(digitsOnly.length() - 10) : digitsOnly;
        }

        String cacheKey = user.getId() + ":" + normTarget;
        RecoveryContactOtpData data = recoveryContactOtpCache.get(cacheKey);

        if (data == null) {
            throw new MailException("No active verification code found. Please request a new OTP.");
        }

        if (data.isExpired()) {
            recoveryContactOtpCache.remove(cacheKey);
            throw new MailException("Verification code has expired. Please request a new OTP.");
        }

        if (!data.contact.equalsIgnoreCase(cleanContact)) {
            throw new MailException("The contact does not match the recipient the OTP was sent to.");
        }

        if (!data.otp.equals(otp.trim())) {
            data.attempts++;
            if (data.attempts >= 5) {
                recoveryContactOtpCache.remove(cacheKey);
                throw new MailException("Too many incorrect attempts. Please request a new verification code.");
            }
            int remaining = 5 - data.attempts;
            throw new MailException("Invalid verification code. " + remaining + " attempts remaining.");
        }

        // OTP is correct! Clear from cache (single use)
        recoveryContactOtpCache.remove(cacheKey);

        // Update User profile
        if ("email".equals(normTarget)) {
            userService.markRecoveryEmailVerified(user, cleanContact);
        } else {
            userService.markRecoveryPhoneVerified(user, cleanContact);
        }
    }

    public boolean verifyMobileOtp(String mobileNumber, String otp) {
        if (mobileNumber == null || mobileNumber.trim().isEmpty()) {
            throw new MailException("Mobile number is required");
        }
        String key = normalizeMobileNumber(mobileNumber);
        MobileOtpData data = mobileOtpCache.get(key);
        if (data == null) {
            // Fallback for backwards compatibility with raw numbers in cache
            data = mobileOtpCache.get(mobileNumber.trim());
        }
        if (data == null) {
            throw new MailException("OTP not found or expired");
        }
        if (data.isExpired()) {
            mobileOtpCache.remove(key);
            mobileOtpCache.remove(mobileNumber.trim());
            throw new MailException("OTP has expired");
        }
        if (!data.otp.equals(otp != null ? otp.trim() : "")) {
            throw new MailException("Invalid OTP code");
        }
        mobileOtpCache.remove(key);
        mobileOtpCache.remove(mobileNumber.trim());
        return true;
    }

    private final RefreshTokenRepository refreshTokenRepository;
    private final com.btctech.mailapp.repository.AppealRepository appealRepository;
    private final JwtUtil jwtUtil;
    private final MailboxService mailboxService;
    private final SessionService sessionService;
    private final UserService userService;
    private final UserRepository userRepository;
    private final MailAccountRepository mailAccountRepository;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final JavaMailSender javaMailSender;
    private final com.btctech.mailapp.repository.BusinessProfileRepository businessProfileRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    public AuthService(
            RefreshTokenRepository refreshTokenRepository,
            com.btctech.mailapp.repository.AppealRepository appealRepository,
            JwtUtil jwtUtil,
            MailboxService mailboxService,
            SessionService sessionService,
            UserService userService,
            UserRepository userRepository,
            MailAccountRepository mailAccountRepository,
            PasswordResetTokenRepository passwordResetTokenRepository,
            JavaMailSender javaMailSender,
            com.btctech.mailapp.repository.BusinessProfileRepository businessProfileRepository,
            com.btctech.mailapp.repository.ExternalAppSessionRepository externalAppSessionRepository,
            SimpMessagingTemplate messagingTemplate) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.appealRepository = appealRepository;
        this.jwtUtil = jwtUtil;
        this.mailboxService = mailboxService;
        this.sessionService = sessionService;
        this.userService = userService;
        this.userRepository = userRepository;
        this.mailAccountRepository = mailAccountRepository;
        this.passwordResetTokenRepository = passwordResetTokenRepository;
        this.javaMailSender = javaMailSender;
        this.businessProfileRepository = businessProfileRepository;
        this.externalAppSessionRepository = externalAppSessionRepository;
        this.messagingTemplate = messagingTemplate;
    }

    @Transactional
    public void submitAppeal(String email, String message) {
        User user = userService.getUserByEmailOrUsername(email);
        if (user == null) {
            throw new MailException("User not found");
        }

        com.btctech.mailapp.entity.Appeal appeal = new com.btctech.mailapp.entity.Appeal();
        appeal.setBannedUser(user);
        appeal.setAppealMessage(message);
        appeal.setStatus(com.btctech.mailapp.entity.Appeal.AppealStatus.PENDING);
        appealRepository.save(appeal);
    }

    /**
     * Generate username suggestions based on firstName, lastName and dob
     */
    public List<String> generateUsernameSuggestions(String firstName, String lastName, String dob, String mode) {
        List<String> suggestions = new ArrayList<>();
        if (firstName == null || firstName.trim().isEmpty()) {
            return suggestions;
        }

        String fn = firstName.trim().toLowerCase().replaceAll("[^a-z0-9]", "");
        String ln = (lastName != null) ? lastName.trim().toLowerCase().replaceAll("[^a-z0-9]", "") : "";

        String yearStr = "89"; // default fallback
        String fullYearStr = "1989";
        String dayStr = "01";
        String monthStr = "01";

        if (dob != null && !dob.trim().isEmpty()) {
            try {
                String[] parts = dob.split("-");
                if (parts.length >= 3) {
                    fullYearStr = parts[0];
                    if (fullYearStr.length() >= 4) {
                        yearStr = fullYearStr.substring(2);
                    }
                    monthStr = parts[1];
                    dayStr = parts[2];
                }
            } catch (Exception e) {
                // ignore, keep fallback
            }
        }

        // Candidates templates list
        List<String> templates = new ArrayList<>();
        templates.add(fn + yearStr); // e.g. sridharan89
        if (!ln.isEmpty()) {
            templates.add(fn + ln.substring(0, 1) + yearStr); // e.g. sridharank89
            templates.add(ln + fn + yearStr); // e.g. kumarsridharan89
        }
        templates.add(fn + fullYearStr); // e.g. sridharan1989
        templates.add(fn + dayStr + monthStr); // e.g. sridharan1205
        if (!ln.isEmpty()) {
            templates.add(fn + ln); // e.g. sridharankumar
            templates.add(fn.substring(0, 1) + ln + yearStr); // e.g. skumar89
        }

        final String finalFn = fn;
        final String finalLn = ln;
        final String finalYear = fullYearStr;
        final String finalMonth = monthStr;
        final String finalDay = dayStr;
        templates = templates.stream()
                .map(base -> enforceUsernameRules(base, finalFn, finalLn, finalYear, finalMonth, finalDay))
                .collect(Collectors.toList());

        // Filter and check database uniqueness
        for (String candidate : templates) {
            if (suggestions.size() >= 3)
                break;
            if (candidate.length() >= 3 && isUsernameAvailable(candidate)) {
                suggestions.add(candidate);
            }
        }

        // If we still don't have 3, append numeric suffix to first option until we get
        // 3
        int suffix = 1;
        while (suggestions.size() < 3) {
            String candidate = fn + yearStr + suffix;
            candidate = enforceUsernameRules(candidate, fn, ln, fullYearStr, monthStr, dayStr);

            if (isUsernameAvailable(candidate)) {
                suggestions.add(candidate);
            }
            suffix++;
        }

        return suggestions;
    }

    private String enforceUsernameRules(String base, String fn, String ln, String year, String month, String day) {
        StringBuilder letters = new StringBuilder();
        StringBuilder digits = new StringBuilder();

        for (char c : base.toCharArray()) {
            if (Character.isLetter(c))
                letters.append(c);
            else if (Character.isDigit(c))
                digits.append(c);
        }

        if (letters.length() < 7) {
            String extraLetters = fn + ln + fn + ln;
            int idx = 0;
            while (letters.length() < 7 && idx < extraLetters.length()) {
                letters.append(extraLetters.charAt(idx++));
            }
            while (letters.length() < 7) {
                letters.append('a'); // extreme fallback for tiny names like "a"
            }
        }

        if (digits.length() < 3) {
            String extraDigits = year + month + day;
            int idx = 0;
            while (digits.length() < 3 && idx < extraDigits.length()) {
                digits.append(extraDigits.charAt(idx++));
            }
            int num = 1;
            while (digits.length() < 3) {
                digits.append(num++);
            }
        }

        if (letters.length() + digits.length() <= 10) {
            String extraCombined = ln + fn + year + month + day;
            int idx = 0;
            while (letters.length() + digits.length() <= 10 && idx < extraCombined.length()) {
                char c = extraCombined.charAt(idx++);
                if (Character.isLetter(c))
                    letters.append(c);
                else if (Character.isDigit(c))
                    digits.append(c);
            }
            int num = 1;
            while (letters.length() + digits.length() <= 10) {
                digits.append(num++);
            }
        }

        return letters.toString() + digits.toString();
    }

    private boolean isUsernameAvailable(String username) {
        return !userRepository.existsByUsername(username) &&
                !mailAccountRepository.existsByEmail(username + "@bnxmail.com");
    }

    /**
     * Create and persist a refresh token with metadata
     */
    public String createRefreshToken(User user, String ipAddress, String userAgent) {
        // Resolve canonical identifier for refresh token subject + userId claim
        String subject = (user.getEmail() != null && !user.getEmail().trim().isEmpty())
                ? user.getEmail().trim().toLowerCase()
                : user.getUsername().trim().toLowerCase();
        String tokenStr = jwtUtil.generateRefreshTokenForUser(user, subject);

        String safeUserAgent = userAgent;
        if (safeUserAgent != null && safeUserAgent.length() > 250) {
            safeUserAgent = safeUserAgent.substring(0, 250);
        }
        String safeIp = ipAddress;
        if (safeIp != null && safeIp.length() > 60) {
            safeIp = safeIp.substring(0, 60);
        }

        RefreshToken refreshToken = RefreshToken.builder()
                .user(user)
                .token(tokenStr)
                .ipAddress(safeIp)
                .userAgent(safeUserAgent)
                .location(null)
                .expiryDate(Instant.now().plusMillis(2592000000L)) // 30 days
                .build();

        final RefreshToken savedToken = refreshTokenRepository.save(refreshToken);
        final Long tokenId = savedToken.getId();

        // Asynchronously resolve location in background so token refresh and login
        // return in milliseconds
        if (ipAddress != null && !ipAddress.equals("127.0.0.1") && !ipAddress.equals("0:0:0:0:0:0:0:1")
                && !ipAddress.startsWith("192.168.")) {
            final String finalIp = ipAddress;
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    java.net.URL url = new java.net.URL("http://ip-api.com/line/" + finalIp);
                    java.net.HttpURLConnection con = (java.net.HttpURLConnection) url.openConnection();
                    con.setRequestMethod("GET");
                    con.setConnectTimeout(2000);
                    con.setReadTimeout(2000);

                    java.io.BufferedReader in = new java.io.BufferedReader(
                            new java.io.InputStreamReader(con.getInputStream()));
                    java.util.List<String> lines = new java.util.ArrayList<>();
                    String line;
                    while ((line = in.readLine()) != null) {
                        lines.add(line);
                    }
                    in.close();

                    if (lines.size() >= 14 && "success".equals(lines.get(0))) {
                        String loc = lines.get(5) + ", " + lines.get(4) + ", " + lines.get(2);
                        refreshTokenRepository.findById(tokenId).ifPresent(rt -> {
                            rt.setLocation(loc);
                            refreshTokenRepository.save(rt);
                        });
                    }
                } catch (Exception e) {
                    log.warn("Failed to fetch location asynchronously for IP: " + finalIp);
                }
            });
        }

        return tokenStr;
    }

    /**
     * Get all active sessions for current user
     */
    public java.util.List<com.btctech.mailapp.dto.SessionResponse> getActiveSessions(User user, String ipAddress,
            String userAgent) {
        return refreshTokenRepository.findAllByUserAndRevokedFalse(user).stream()
                .filter(token -> !token.isExpired())
                .map(token -> com.btctech.mailapp.dto.SessionResponse.builder()
                        .id(token.getId())
                        .ipAddress(token.getIpAddress())
                        .userAgent(token.getUserAgent())
                        .location(token.getLocation())
                        .createdAt(token.getCreatedAt())
                        .expiresAt(token.getExpiryDate())
                        .isCurrentSession(
                                (ipAddress != null && ipAddress.equals(token.getIpAddress())) &&
                                        (userAgent != null && userAgent.equals(token.getUserAgent())))
                        .build())
                .collect(Collectors.toList());
    }

    /**
     * Remotely revoke a specific session
     */
    @Transactional
    public void revokeSession(Long sessionId, User user) {
        RefreshToken token = refreshTokenRepository.findById(sessionId)
                .orElseThrow(() -> new MailException("Session not found"));

        if (!token.getUser().getId().equals(user.getId())) {
            throw new MailException("Unauthorized to revoke this session");
        }

        token.setRevoked(true);
        refreshTokenRepository.save(token);
        log.info("✓ Session {} revoked for user {}", sessionId, user.getUsername());
    }

    private static final class RefreshTxResult {
        private final LoginResponseData response;
        private final Long userId;
        private final Long primaryMailAccountId;
        private final String password;
        private final String accessToken;
        private final String username;
        private final String primaryEmail;

        private RefreshTxResult(
                LoginResponseData response,
                Long userId,
                Long primaryMailAccountId,
                String password,
                String accessToken,
                String username,
                String primaryEmail) {
            this.response = response;
            this.userId = userId;
            this.primaryMailAccountId = primaryMailAccountId;
            this.password = password;
            this.accessToken = accessToken;
            this.username = username;
            this.primaryEmail = primaryEmail;
        }
    }

    /**
     * Rotate or refresh access token using refresh token.
     * Separates the core DB refresh transaction from session migration so one request
     * never holds two Hikari connections simultaneously (REQUIRES_NEW pool exhaustion).
     */
    public LoginResponseData refreshToken(TokenRefreshRequest request) {
        if (request == null || request.getRefreshToken() == null || request.getRefreshToken().trim().isEmpty()) {
            throw new MailException("Refresh token is required");
        }
        String requestRefreshToken = request.getRefreshToken().trim();

        io.jsonwebtoken.Claims refreshClaims = jwtUtil.extractAllClaims(requestRefreshToken);
        if (OAuthService.isExternalTokenClaims(refreshClaims)) {
            if (OAuthService.isExternalSessionRevoked(refreshClaims, null, externalAppSessionRepository)) {
                throw new MailException(OAuthService.REVOKED_ACCESS_MESSAGE);
            }
            throw new MailException("Refresh token is invalid or not a refresh session token");
        }

        Long tokenUserId = jwtUtil.extractUserId(requestRefreshToken);
        String claimSubject = refreshClaims.getSubject() != null ? refreshClaims.getSubject().trim() : null;

        RefreshTxResult txResult = executeInRefreshTransaction(
                () -> executeRefreshCore(requestRefreshToken, tokenUserId, claimSubject));

        if (txResult.password != null && txResult.primaryMailAccountId != null && txResult.userId != null) {
            try {
                sessionService.createSession(
                        txResult.userId,
                        txResult.primaryMailAccountId,
                        txResult.password,
                        txResult.accessToken);
                log.info("✓ Migrated session to new access token for user: {} (account: {})",
                        txResult.username, txResult.primaryEmail);
            } catch (Exception e) {
                log.warn("⚠ Could not migrate password session during token refresh: {}", e.getMessage());
            }
        }

        return txResult.response;
    }

    private <T> T executeInRefreshTransaction(java.util.function.Supplier<T> work) {
        if (transactionManager == null) {
            return work.get();
        }
        org.springframework.transaction.support.TransactionTemplate template =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        return template.execute(status -> work.get());
    }

    private RefreshTxResult executeRefreshCore(String requestRefreshToken, Long tokenUserId, String claimSubject) {
        java.util.Optional<RefreshToken> tokenOpt;
        try {
            tokenOpt = refreshTokenRepository.findByToken(requestRefreshToken);
        } catch (org.springframework.dao.IncorrectResultSizeDataAccessException dupEx) {
            log.warn("[AUTH] Duplicate refresh token lookup encountered; reconciling by user session");
            tokenOpt = java.util.Optional.empty();
        }

        // Multi-tab session resilience:
        // If the exact refresh token string was rotated or desynchronized across tabs,
        // extract the userId/subject from the signed token and match against active DB sessions.
        if (tokenOpt.isEmpty() && (tokenUserId != null || (claimSubject != null && !claimSubject.isEmpty()))) {
            User candidateUser = null;
            if (tokenUserId != null) {
                candidateUser = userRepository.findById(tokenUserId).orElse(null);
            }
            if (candidateUser == null && claimSubject != null && !claimSubject.isEmpty()) {
                try {
                    candidateUser = userService.resolveUserFromClaims(tokenUserId, claimSubject);
                } catch (Exception ex) {
                    log.debug("Multi-tab token fallback lookup note: {}", ex.getMessage());
                }
            }
            if (candidateUser != null && Boolean.TRUE.equals(candidateUser.getActive())) {
                List<RefreshToken> activeTokens = refreshTokenRepository.findAllByUserAndRevokedFalse(candidateUser);
                if (activeTokens != null && !activeTokens.isEmpty()) {
                    tokenOpt = activeTokens.stream()
                            .filter(t -> t != null && !t.isExpired() && !t.isRevoked())
                            .max(java.util.Comparator.comparing(
                                    RefreshToken::getExpiryDate,
                                    java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
                    if (tokenOpt.isPresent()) {
                        log.info("[AUTH] Multi-tab session reconciled for user: {} (ID: {})",
                                candidateUser.getUsername(), candidateUser.getId());
                    }
                }
            }
        } else if (tokenOpt.isPresent() && tokenUserId != null) {
            User owner = extractUserSafely(tokenOpt.get());
            if (owner != null && !tokenUserId.equals(owner.getId())) {
                log.error("[AUTH] Refresh token userId mismatch! Claim userId={} vs DB userId={}",
                        tokenUserId, owner.getId());
                throw new com.btctech.mailapp.exception.MailSecurityException("Refresh token user mismatch");
            }
        }

        RefreshToken activeToken = tokenOpt
                .map(this::verifyExpiration)
                .orElseThrow(() -> new MailException("Refresh token is not in database!"));

        // Sliding session: extend expiry ONLY when remaining validity drops below 29 days
        // so concurrent refreshes do not contend for row locks on the same refresh_tokens row.
        Instant refreshExtensionThreshold = Instant.now().plusMillis(2592000000L - 86400000L);
        if (activeToken.getExpiryDate() == null || activeToken.getExpiryDate().isBefore(refreshExtensionThreshold)) {
            activeToken.setExpiryDate(Instant.now().plusMillis(2592000000L));
            refreshTokenRepository.save(activeToken);
        }

        User user = extractUserSafely(activeToken);
        if (user == null) {
            throw new MailException("User not associated with refresh token");
        }

        String canonicalRefreshToken = activeToken.getToken();
        List<MailAccount> userMailboxes = user.getId() != null ? mailboxService.getUserEmails(user.getId()) : null;
        MailAccount primaryAccount = userMailboxes != null ? userMailboxes.stream()
                .filter(java.util.Objects::nonNull)
                .filter(a -> Boolean.TRUE.equals(a.getIsPrimary()))
                .findFirst()
                .orElseGet(() -> userMailboxes.stream().filter(java.util.Objects::nonNull).findFirst().orElse(null))
                : null;

        String identifier = (primaryAccount != null && primaryAccount.getEmail() != null
                && !primaryAccount.getEmail().trim().isEmpty())
                ? primaryAccount.getEmail().trim()
                : (user.getEmail() != null && !user.getEmail().trim().isEmpty()
                        ? user.getEmail().trim()
                        : (user.getUsername() != null ? user.getUsername().trim() : ""));

        String accessToken = jwtUtil.generateTokenForUser(user, identifier);

        String password = null;
        try {
            password = user.getId() != null ? sessionService.getPasswordByUserId(user.getId()) : null;

            if (password == null && primaryAccount != null && primaryAccount.getEncryptedPassword() != null) {
                try {
                    password = sessionService.decrypt(primaryAccount.getEncryptedPassword());
                } catch (Exception ex) {
                    log.warn("Could not decrypt primary account encrypted password: {}", ex.getMessage());
                }
            }

            if (password == null && userMailboxes != null) {
                for (MailAccount acc : userMailboxes) {
                    if (acc != null && acc.getEncryptedPassword() != null
                            && !acc.getEncryptedPassword().startsWith("{BLF-CRYPT}")) {
                        try {
                            String dec = sessionService.decrypt(acc.getEncryptedPassword());
                            if (dec != null && !dec.isEmpty()) {
                                password = dec;
                                break;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            if (password == null || primaryAccount == null || primaryAccount.getId() == null || user.getId() == null) {
                log.warn("⚠ Session password unavailable during token refresh for user: {}", user.getUsername());
            }
        } catch (Exception e) {
            log.warn("⚠ Could not resolve password session during token refresh: {}", e.getMessage());
        }

        LoginResponseData response = buildLoginResponse(user, false, accessToken, canonicalRefreshToken);
        return new RefreshTxResult(
                response,
                user.getId(),
                primaryAccount != null ? primaryAccount.getId() : null,
                password,
                accessToken,
                user.getUsername(),
                primaryAccount != null ? primaryAccount.getEmail() : null);
    }

    private User extractUserSafely(RefreshToken token) {
        if (token == null) {
            return null;
        }
        try {
            User u = token.getUser();
            if (u != null) {
                // Touch identifier to ensure proxy is initialized within try/catch
                u.getId();
            }
            return u;
        } catch (jakarta.persistence.EntityNotFoundException
                | org.springframework.orm.jpa.JpaObjectRetrievalFailureException ex) {
            log.warn("[AUTH] Refresh token references missing user entity: {}", ex.getMessage());
            return null;
        }
    }

    private RefreshToken verifyExpiration(RefreshToken token) {
        User owner = extractUserSafely(token);
        if (owner == null || Boolean.FALSE.equals(owner.getActive())) {
            throw new com.btctech.mailapp.exception.MailSecurityException("Account suspended or user not found");
        }
        if (token.isExpired() || token.isRevoked()) {
            throw new MailException("Refresh token was expired or revoked. Please log in again.");
        }
        return token;
    }

    @Transactional
    public void logout(String refreshTokenStr) {
        refreshTokenRepository.findByToken(refreshTokenStr)
                .ifPresent(token -> {
                    token.setRevoked(true);
                    refreshTokenRepository.save(token);
                });
    }

    /**
     * Build the complex SaaS login response
     */
    public LoginResponseData buildLoginResponse(User user, boolean autoUpgraded, String accessToken,
            String refreshToken) {
        return buildLoginResponse(user, autoUpgraded, accessToken, refreshToken, null);
    }

    public LoginResponseData buildLoginResponse(User user, boolean autoUpgraded, String accessToken,
            String refreshToken, List<MailAccount> preloadedMailboxes) {
        List<MailAccount> userMailboxes = preloadedMailboxes != null
                ? preloadedMailboxes
                : mailboxService.getUserEmails(user.getId());

        List<LoginResponseData.MailboxSummary> boxSummaries = userMailboxes != null ? userMailboxes.stream()
                .map(box -> LoginResponseData.MailboxSummary.builder()
                        .emailId(box.getId())
                        .email(box.getEmail())
                        .isPrimary(box.getIsPrimary())
                        .build())
                .collect(Collectors.toList()) : java.util.Collections.emptyList();

        boolean onboardedVal = true;
        if (user.getAccountType() == com.btctech.mailapp.entity.AccountType.BUSINESS) {
            try {
                onboardedVal = businessProfileRepository.findByUserId(user.getId())
                        .map(bp -> Boolean.TRUE.equals(bp.getOnboarded()))
                        .orElse(false);
            } catch (org.springframework.dao.IncorrectResultSizeDataAccessException ex) {
                log.warn("Multiple business profiles found for user {}: {}", user.getId(), ex.getMessage());
                onboardedVal = true;
            }
        }

        Long accessExpiresIn = 900L;
        try {
            if (accessToken != null) {
                accessExpiresIn = jwtUtil.getExpirationSeconds(accessToken);
            }
        } catch (Exception ex) {
            log.warn("Could not calculate accessToken expiration: {}", ex.getMessage());
        }

        Long refreshExpiresIn = 2592000L;
        try {
            if (refreshToken != null) {
                refreshExpiresIn = jwtUtil.getExpirationSeconds(refreshToken);
            }
        } catch (Exception ex) {
            log.warn("Could not calculate refreshToken expiration: {}", ex.getMessage());
        }

        return LoginResponseData.builder()
                .userId(user.getId())
                .username(user.getUsername())
                .firstName(user.getFirstName())
                .lastName(user.getLastName())
                .email(user.getEmail())
                .role(user.getRole())
                .accountType(user.getAccountType() != null ? user.getAccountType().name() : "INDIVIDUAL")
                .isPrimary(user.getIsPrimary())
                .appName("BNX Mail")
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .accessTokenExpiresIn(accessExpiresIn)
                .refreshTokenExpiresIn(refreshExpiresIn)
                .profilePicture(user.getProfilePicture())
                .profilePictureUrl(
                        com.btctech.mailapp.service.ProfilePictureService.buildPublicUrl(
                                user.getProfilePicture(), user.getUsername(), true, null))
                .mailboxes(boxSummaries)
                .isAutoUpgraded(autoUpgraded)
                .onboarded(onboardedVal)
                .loginAt(LocalDateTime.now())
                .build();
    }

    /**
     * Get masked recovery options for the user
     */
    public RecoveryOptionsResponse getRecoveryOptions(String identifier) {
        if (identifier == null || identifier.trim().isEmpty()) {
            throw new MailException("Identifier is required");
        }
        String cleanId = identifier.trim();
        User user = userService.getUserByEmailOrUsername(cleanId);

        String emailToUse = null;
        if (cleanId.equalsIgnoreCase(user.getRecoveryEmail())) {
            emailToUse = user.getRecoveryEmail().trim();
        } else if (cleanId.equalsIgnoreCase(user.getEmail()) && !cleanId.toLowerCase().endsWith("@bnxmail.com")) {
            emailToUse = user.getEmail().trim();
        } else if (user.getRecoveryEmail() != null && !user.getRecoveryEmail().trim().isEmpty()) {
            emailToUse = user.getRecoveryEmail().trim();
        } else if (user.getEmail() != null && !user.getEmail().trim().isEmpty()) {
            emailToUse = user.getEmail().trim();
        } else if (cleanId.contains("@")) {
            emailToUse = cleanId;
        }

        return RecoveryOptionsResponse.builder()
                .recoveryEmail(maskEmail(emailToUse))
                .phoneNumber(maskPhone(user.getPhoneNumber()))
                .build();
    }

    /**
     * Generate and send OTP to the selected recovery method
     */
    @Transactional(rollbackFor = Exception.class)
    public void sendRecoveryOtp(SendOtpRequest request) {
        if (request == null || request.getIdentifier() == null || request.getIdentifier().trim().isEmpty()) {
            throw new MailException("Identifier is required");
        }
        String cleanId = request.getIdentifier().trim();
        User user = userService.getUserByEmailOrUsername(cleanId);

        String recipientEmail = null;
        if ("EMAIL".equalsIgnoreCase(request.getMethod())) {
            if (cleanId.equalsIgnoreCase(user.getRecoveryEmail())) {
                recipientEmail = user.getRecoveryEmail().trim();
            } else if (cleanId.equalsIgnoreCase(user.getEmail()) && !cleanId.toLowerCase().endsWith("@bnxmail.com")) {
                recipientEmail = user.getEmail().trim();
            } else if (user.getRecoveryEmail() != null && !user.getRecoveryEmail().trim().isEmpty()) {
                recipientEmail = user.getRecoveryEmail().trim();
            } else if (user.getEmail() != null && !user.getEmail().trim().isEmpty()) {
                recipientEmail = user.getEmail().trim();
            } else if (cleanId.contains("@")) {
                recipientEmail = cleanId;
            }

            if (recipientEmail == null || recipientEmail.isEmpty()) {
                throw new MailException("No recovery or registered email configured for this account");
            }
        } else if ("PHONE".equalsIgnoreCase(request.getMethod())) {
            if (user.getPhoneNumber() == null || user.getPhoneNumber().trim().isEmpty()) {
                throw new MailException("No recovery phone configured for this account");
            }
        } else {
            throw new MailException("Invalid recovery method");
        }

        // Clean up old tokens
        passwordResetTokenRepository.deleteByUser(user);

        // Generate 6-digit OTP
        SecureRandom random = new SecureRandom();
        int otpValue = 100000 + random.nextInt(900000);
        String otp = String.valueOf(otpValue);

        // Save token
        PasswordResetToken resetToken = PasswordResetToken.builder()
                .user(user)
                .token(otp)
                .expiryDate(LocalDateTime.now().plusMinutes(15))
                .build();
        passwordResetTokenRepository.save(resetToken);

        if ("EMAIL".equalsIgnoreCase(request.getMethod())) {
            sendOtpEmail(recipientEmail, otp);
        } else if ("PHONE".equalsIgnoreCase(request.getMethod())) {
            sendOtpSms(user.getPhoneNumber(), otp);
        } else {
            throw new MailException("Invalid recovery method");
        }
    }

    private void sendOtpEmail(String toAddress, String otp) {
        if (toAddress == null || toAddress.trim().isEmpty()) {
            throw new MailException("No recovery or registered email configured for this account");
        }

        String recipient = toAddress.trim();
        if (!recipient.matches("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")) {
            throw new MailException("Invalid recipient email address format: " + recipient);
        }

        String fromAddress = (mailFrom != null && !mailFrom.trim().isEmpty()) ? mailFrom.trim()
                : "noreply@bnxmail.com";

        if (b2AuthRecoveryDeliveryService != null
                && (b2AuthRecoveryDeliveryService.hasDedicatedSmtpConfig() || isSmtpConfigMissing())) {
            b2AuthRecoveryDeliveryService.sendRecoveryOtpEmail(recipient, otp, fromAddress);
            return;
        }

        if (isSmtpConfigMissing()) {
            log.error(
                    "Cannot deliver OTP email: SMTP host is not configured. Please set SPRING_MAIL_HOST / SMTP_HOST in the environment.");
            throw new MailException(
                    "SMTP configuration is missing. Please configure an external SMTP host (SPRING_MAIL_HOST) and credentials.");
        }

        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(fromAddress);
            message.setTo(recipient);
            message.setSubject("Your BNX Mail Password Reset OTP");
            message.setText("Your OTP for password reset is: " + otp
                    + "\nThis code will expire in 15 minutes.\n\nIf you did not request this code, please ignore this email or contact support.");

            javaMailSender.send(message);
            log.info("Sent recovery OTP email to masked recipient: {}", maskEmail(recipient));
        } catch (org.springframework.mail.MailAuthenticationException mae) {
            log.error("SMTP Authentication failed: Check SMTP credentials. Details: {}", mae.getMessage());
            throw new MailException(
                    "SMTP authentication failed. Please verify mail credentials or contact administrator.");
        } catch (org.springframework.mail.MailSendException mse) {
            log.error("Failed to deliver OTP email via SMTP: {}", mse.getMessage());
            throw new MailException(
                    "Failed to send OTP email via SMTP. Please check mail server configuration or try again later.");
        } catch (org.springframework.mail.MailException me) {
            log.error("Failed to send OTP email via Spring Mail: {}", me.getMessage());
            throw new MailException("Failed to send OTP email via mail server. Please try again later.");
        } catch (Exception e) {
            log.error("Failed to send OTP email: {}", e.getMessage());
            throw new MailException("Failed to send OTP email: " + e.getMessage());
        }
    }

    /**
     * Normalize Indian mobile numbers:
     * - If 10 digits, prefix with country code '91'
     * - If 11 digits starting with '0', replace '0' with '91'
     * - If 12 digits starting with '91', keep as is (avoids duplicate country code)
     */
    private String normalizeMobileNumber(String mobileNumber) {
        if (mobileNumber == null) {
            return "";
        }
        String clean = mobileNumber.replaceAll("[^0-9]", "");
        if (clean.length() == 10) {
            return "91" + clean;
        }
        if (clean.length() == 11 && clean.startsWith("0")) {
            return "91" + clean.substring(1);
        }
        if (clean.length() == 12 && clean.startsWith("91")) {
            return clean;
        }
        return clean;
    }

    private void sendOtpSms(String mobileNumber, String otp) {
        if (mobileNumber == null || mobileNumber.trim().isEmpty()) {
            throw new MailException("No recovery phone configured for this account");
        }

        String cleanMobile = normalizeMobileNumber(mobileNumber);
        if (cleanMobile.length() < 10) {
            throw new MailException("Invalid phone number format. Please provide a valid 10-digit mobile number.");
        }

        String workingTemplate = resolveSmsTemplateId(null);
        String forgotTemplate = resolveSmsForgotPasswordTemplateId();
        String recoveryTemplate = b2AuthRecoveryDeliveryService != null
                ? b2AuthRecoveryDeliveryService.resolvePrimaryRecoverySmsTemplate(forgotTemplate, workingTemplate)
                : ((forgotTemplate != null && !forgotTemplate.trim().isEmpty()) ? forgotTemplate : workingTemplate);

        try {
            sendSmsViaMsg91(cleanMobile, otp, recoveryTemplate);
        } catch (MailException ex) {
            if (B2AuthRecoveryDeliveryService.isInvalidTemplateOrFlowError(ex.getMessage())
                    && workingTemplate != null && !workingTemplate.trim().isEmpty()
                    && !workingTemplate.trim().equals(recoveryTemplate != null ? recoveryTemplate.trim() : "")) {
                log.warn("Forgot-password SMS template '{}' rejected by provider; falling back to working SMS template.",
                        recoveryTemplate);
                sendSmsViaMsg91(cleanMobile, otp, workingTemplate);
                return;
            }
            throw ex;
        }
    }

    /**
     * Validate OTP and reset password
     */
    @Transactional
    public void resetPassword(ResetPasswordRequest request) {
        if (request == null || request.getIdentifier() == null || request.getIdentifier().trim().isEmpty()) {
            throw new MailException("Identifier is required");
        }
        String cleanId = request.getIdentifier().trim();
        User user = userService.getUserByEmailOrUsername(cleanId);

        PasswordResetToken token = passwordResetTokenRepository
                .findByUserAndToken(user, request.getOtp() != null ? request.getOtp().trim() : "")
                .orElseThrow(() -> new MailException("Invalid OTP"));

        if (token.isExpired()) {
            passwordResetTokenRepository.delete(token);
            throw new MailException("OTP has expired");
        }

        // Perform password update atomic flow
        userService.updateUserPassword(user, request.getNewPassword());

        // Delete used token
        passwordResetTokenRepository.delete(token);

        // Revoke all active refresh tokens so they have to log in with new password
        List<RefreshToken> activeTokens = refreshTokenRepository.findAllByUserAndRevokedFalse(user);
        for (RefreshToken rt : activeTokens) {
            rt.setRevoked(true);
            refreshTokenRepository.save(rt);
        }

        // Clean up active UserSession records so stale passwords don't trigger IMAP 500
        // errors
        sessionService.deleteSessionsByUserId(user.getId());

        log.info("Revoked all active sessions for user {} after password reset", user.getUsername());
    }

    /**
     * Standalone verification of OTP without consuming it,
     * so that the subsequent resetPassword step can complete.
     */
    public void verifyOtp(String identifier, String otp) {
        if (identifier == null || identifier.trim().isEmpty()) {
            throw new MailException("Identifier is required");
        }
        String cleanId = identifier.trim();
        User user = userService.getUserByEmailOrUsername(cleanId);

        PasswordResetToken token = passwordResetTokenRepository.findByUserAndToken(user, otp != null ? otp.trim() : "")
                .orElseThrow(() -> new MailException("Invalid OTP"));

        if (token.isExpired()) {
            passwordResetTokenRepository.delete(token);
            throw new MailException("OTP has expired");
        }

        log.info("✓ OTP verified successfully for: {}", cleanId);
    }

    /**
     * Consume and delete OTP token (used for 2FA bypass recovery)
     */
    public void consumeOtp(String identifier, String otp) {
        if (identifier == null || identifier.trim().isEmpty())
            return;
        String cleanId = identifier.trim();
        User user = userService.getUserByEmailOrUsername(cleanId);
        passwordResetTokenRepository.findByUserAndToken(user, otp != null ? otp.trim() : "")
                .ifPresent(passwordResetTokenRepository::delete);
    }

    private final com.btctech.mailapp.repository.ExternalAppSessionRepository externalAppSessionRepository;
    private final SimpMessagingTemplate messagingTemplate;

    /**
     * Get all active external application sessions for current user
     */
    public List<com.btctech.mailapp.dto.ExternalSessionResponse> getExternalSessions(User user) {
        List<com.btctech.mailapp.entity.ExternalAppSession> all = externalAppSessionRepository
                .findActiveByUserOrderByLoggedInAtDesc(user);
        java.util.Map<String, com.btctech.mailapp.entity.ExternalAppSession> latestByClient = new java.util.LinkedHashMap<>();
        for (com.btctech.mailapp.entity.ExternalAppSession s : all) {
            String cId = (s.getClientApp() != null && s.getClientApp().getClientId() != null)
                    ? s.getClientApp().getClientId()
                    : ("app_" + s.getId());
            latestByClient.putIfAbsent(cId, s);
        }

        return latestByClient.values().stream()
                .map(session -> {
                    boolean isRevoked = Boolean.TRUE.equals(session.getRevoked());
                    return com.btctech.mailapp.dto.ExternalSessionResponse.builder()
                            .id(session.getId())
                            .appName(session.getClientApp() != null ? session.getClientApp().getAppName()
                                    : "Unknown App")
                            .clientId(session.getClientApp() != null ? session.getClientApp().getClientId() : null)
                            .loggedInAt(session.getLoggedInAt())
                            .ipAddress(session.getIpAddress())
                            .userAgent(session.getUserAgent())
                            .location(session.getLocation())
                            .latitude(session.getLatitude())
                            .longitude(session.getLongitude())
                            .revoked(isRevoked)
                            .revokedAt(session.getRevokedAt())
                            .status(isRevoked ? "Revoked" : "Authorized")
                            .build();
                })
                .collect(Collectors.toList());
    }

    // Helper functions for masking
    @Transactional
    public void revokeExternalSession(Long sessionId, User user) {
        com.btctech.mailapp.entity.ExternalAppSession session = externalAppSessionRepository.findById(sessionId)
                .orElseThrow(() -> new MailException("External session not found"));

        if (!session.getUser().getId().equals(user.getId())) {
            throw new MailException("Unauthorized to revoke this external session");
        }

        session.setRevoked(true);
        session.setRevokedAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")));
        externalAppSessionRepository.save(session);

        String targetClientId = session.getClientApp() != null ? session.getClientApp().getClientId() : null;
        String targetAppName = session.getClientApp() != null ? session.getClientApp().getAppName() : "External App";

        // Invalidate other active sessions for this client for this user to guarantee
        // full revocation across all browsers and devices
        List<com.btctech.mailapp.entity.ExternalAppSession> revokedSessions = new java.util.ArrayList<>();
        revokedSessions.add(session);

        if (targetClientId != null) {
            List<com.btctech.mailapp.entity.ExternalAppSession> activeOthers = externalAppSessionRepository
                    .findActiveByUserAndClientId(user, targetClientId);
            for (com.btctech.mailapp.entity.ExternalAppSession other : activeOthers) {
                if (!other.getId().equals(session.getId())) {
                    other.setRevoked(true);
                    other.setRevokedAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")));
                    externalAppSessionRepository.save(other);
                    revokedSessions.add(other);
                }
            }
            if (oAuthService != null) {
                oAuthService.invalidateAuthCodesForUserAndClient(user, targetClientId);
            }
        }

        log.info("✓ External session {} ({}) and {} sibling session(s) marked revoked for user {}",
                sessionId, targetAppName, revokedSessions.size() - 1, user.getUsername());

        for (com.btctech.mailapp.entity.ExternalAppSession rev : revokedSessions) {
            broadcastSessionRevocation(rev, user);
        }
    }

    public void broadcastSessionRevocation(com.btctech.mailapp.entity.ExternalAppSession session, User user) {
        String clientId = session.getClientApp() != null ? session.getClientApp().getClientId() : null;
        String appName = session.getClientApp() != null ? session.getClientApp().getAppName() : "External App";
        String revocationMessage = OAuthService.REVOKED_ACCESS_MESSAGE;

        if (oAuthRevocationSseService != null) {
            try {
                oAuthRevocationSseService.broadcastRevocation(
                        user != null ? user.getId() : null,
                        clientId,
                        session.getId(),
                        appName,
                        user != null ? user.getEmail() : null,
                        revocationMessage
                );
            } catch (Exception e) {
                log.warn("Could not broadcast session revocation over SSE: {}", e.getMessage());
            }
        }

        if (messagingTemplate == null)
            return;
        try {
            java.util.Map<String, Object> payload = new java.util.HashMap<>();
            payload.put("type", "SESSION_REVOKED");
            payload.put("action", "REVOKE_SESSION");
            payload.put("sessionId", session.getId());
            payload.put("clientId", clientId);
            payload.put("appName", appName);
            payload.put("userId", user != null ? user.getId() : null);
            payload.put("email", user != null ? user.getEmail() : null);
            payload.put("username", user != null ? user.getUsername() : null);
            payload.put("timestamp", System.currentTimeMillis());
            payload.put("message", revocationMessage);

            messagingTemplate.convertAndSend("/topic/session-revocation", payload);
            messagingTemplate.convertAndSend("/topic/oauth-revocation", payload);
            if (user != null && user.getId() != null) {
                messagingTemplate.convertAndSend("/topic/user/" + user.getId() + "/session-revocation", payload);
            }
            if (clientId != null) {
                messagingTemplate.convertAndSend(
                        "/topic/client/" + clientId + "/session-revocation", payload);
            }
            log.info("✓ Broadcasted revocation event for session {} ({}) over WebSocket", session.getId(),
                    clientId);
        } catch (Exception e) {
            log.warn("Could not broadcast session revocation over WebSocket: {}", e.getMessage());
        }
    }

    private String maskEmail(String email) {
        if (email == null || !email.contains("@"))
            return null;
        String[] parts = email.split("@");
        String name = parts[0];
        String domain = parts[1];
        if (name.length() <= 2) {
            return name + "***@" + domain;
        }
        return name.charAt(0) + "***" + name.charAt(name.length() - 1) + "@" + domain;
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 4)
            return null;
        return "*******" + phone.substring(phone.length() - 3);
    }
}
