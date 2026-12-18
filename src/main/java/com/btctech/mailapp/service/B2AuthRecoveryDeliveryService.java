package com.btctech.mailapp.service;

import com.btctech.mailapp.exception.MailException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.Properties;
import java.util.UUID;

/**
 * Isolated B2Auth password-recovery delivery service.
 *
 * Allows B2Auth forgot-password OTP emails to use either dedicated B2AUTH_SMTP_*
 * credentials or the existing local Postfix MTA relay (localhost:25) used by
 * transactional BNXmail services, without modifying global Spring MailConfig
 * or existing BNXmail send/receive pipelines.
 */
@Service
public class B2AuthRecoveryDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(B2AuthRecoveryDeliveryService.class);

    @Value("${b2auth.mail.smtp.host:${B2AUTH_SMTP_HOST:}}")
    private String b2AuthSmtpHost;

    @Value("${b2auth.mail.smtp.port:${B2AUTH_SMTP_PORT:587}}")
    private int b2AuthSmtpPort;

    @Value("${b2auth.mail.smtp.username:${B2AUTH_SMTP_USERNAME:}}")
    private String b2AuthSmtpUsername;

    @Value("${b2auth.mail.smtp.password:${B2AUTH_SMTP_PASSWORD:}}")
    private String b2AuthSmtpPassword;

    @Value("${b2auth.mail.from:${B2AUTH_MAIL_FROM:}}")
    private String b2AuthMailFrom;

    @Value("${b2auth.mail.smtp.auth:${B2AUTH_SMTP_AUTH:true}}")
    private boolean b2AuthSmtpAuth;

    @Value("${b2auth.mail.smtp.starttls.enable:${B2AUTH_SMTP_STARTTLS:true}}")
    private boolean b2AuthSmtpStarttls;

    @Value("${b2auth.mail.smtp.ssl.enable:${B2AUTH_SMTP_SSL:false}}")
    private boolean b2AuthSmtpSsl;

    @Value("${mail.smtp.host:${MAIL_SMTP_HOST:localhost}}")
    private String localSmtpHost;

    @Value("${mail.smtp.port:${MAIL_SMTP_PORT:25}}")
    private int localSmtpPort;

    @Value("${mail.domain:bnxmail.com}")
    private String mailDomain;

    @Value("${spring.mail.from:${SPRING_MAIL_FROM:${mail.from:${MAIL_FROM:${spring.mail.username:${SPRING_MAIL_USERNAME:noreply@bnxmail.com}}}}}}")
    private String defaultMailFrom;

    @Value("${b2auth.sms.forgotPasswordTemplateId:${B2AUTH_SMS_FORGOT_PASSWORD_TEMPLATE_ID:}}")
    private String b2AuthSmsForgotPasswordTemplateId;

    public boolean hasDedicatedSmtpConfig() {
        return !isBlank(b2AuthSmtpHost);
    }

    public void sendRecoveryOtpEmail(String recipient, String otp, String preferredFrom) {
        if (isBlank(recipient)) {
            throw new MailException("No recovery or registered email configured for this account");
        }
        String cleanRecipient = recipient.trim();
        String fromAddress = resolveFromAddress(preferredFrom);

        if (hasDedicatedSmtpConfig()) {
            sendViaDedicatedSmtp(cleanRecipient, otp, fromAddress);
            return;
        }
        sendViaLocalPostfixRelay(cleanRecipient, otp, fromAddress);
    }

    /**
     * Send a B2Auth OTP/verification email to the target recipient using dedicated
     * B2AUTH_SMTP_* credentials when configured, or the local Postfix relay otherwise.
     */
    public void sendCustomOtpEmail(
            String recipient,
            String subject,
            String body,
            String preferredFrom,
            String failureMessage) {
        if (isBlank(recipient)) {
            throw new MailException("Recipient email address is required");
        }
        String cleanRecipient = recipient.trim();
        String fromAddress = resolveFromAddress(preferredFrom, hasDedicatedSmtpConfig());
        String resolvedSubject = isBlank(subject) ? "BNX Mail Verification Code" : subject.trim();
        String resolvedBody = body != null ? body : "";
        String resolvedFailure = isBlank(failureMessage)
                ? "Unable to send the verification code. Please try again later."
                : failureMessage;

        if (hasDedicatedSmtpConfig()) {
            dispatchViaDedicatedSmtp(
                    cleanRecipient, resolvedSubject, resolvedBody, fromAddress, resolvedFailure, HttpStatus.SERVICE_UNAVAILABLE);
            return;
        }
        dispatchViaLocalPostfixRelay(
                cleanRecipient, resolvedSubject, resolvedBody, fromAddress, resolvedFailure, HttpStatus.SERVICE_UNAVAILABLE);
    }

    public String resolvePrimaryRecoverySmsTemplate(String dedicatedForgotTemplate, String workingSmsTemplate) {
        if (!isBlank(b2AuthSmsForgotPasswordTemplateId)) {
            return b2AuthSmsForgotPasswordTemplateId.trim();
        }
        if (!isBlank(dedicatedForgotTemplate)) {
            return dedicatedForgotTemplate.trim();
        }
        if (!isBlank(workingSmsTemplate)) {
            return workingSmsTemplate.trim();
        }
        return "";
    }

    public static boolean isInvalidTemplateOrFlowError(String errorMessage) {
        if (errorMessage == null || errorMessage.trim().isEmpty()) {
            return false;
        }
        String lower = errorMessage.toLowerCase();
        return lower.contains("flow id or template id is invalid")
                || lower.contains("invalid template")
                || lower.contains("invalid flow")
                || lower.contains("template id is missing")
                || lower.contains("template id")
                || lower.contains("flow_id");
    }

    protected void sendViaDedicatedSmtp(String recipient, String otp, String fromAddress) {
        dispatchViaDedicatedSmtp(
                recipient,
                "Your BNX Mail Password Reset OTP",
                buildOtpEmailBody(otp),
                fromAddress,
                "Failed to send verification code email. Please try again later.",
                HttpStatus.BAD_REQUEST);
    }

    private void dispatchViaDedicatedSmtp(
            String recipient,
            String subject,
            String body,
            String fromAddress,
            String failureMessage,
            HttpStatus failureStatus) {
        if (b2AuthSmtpAuth && (isBlank(b2AuthSmtpUsername) || isBlank(b2AuthSmtpPassword))) {
            log.error("B2Auth OTP SMTP credentials are missing for configured host {}", b2AuthSmtpHost);
            throw new MailException(failureMessage, "EMAIL_DELIVERY_UNAVAILABLE", failureStatus);
        }

        int resolvedPort = b2AuthSmtpPort > 0 ? b2AuthSmtpPort : 587;
        boolean isSslPort = (resolvedPort == 465);
        boolean useSsl = b2AuthSmtpSsl || isSslPort;
        boolean useStarttls = b2AuthSmtpStarttls && !isSslPort;

        try {
            JavaMailSenderImpl sender = new JavaMailSenderImpl();
            sender.setHost(b2AuthSmtpHost.trim());
            sender.setPort(resolvedPort);
            sender.setDefaultEncoding("UTF-8");
            if (!isBlank(b2AuthSmtpUsername)) {
                sender.setUsername(b2AuthSmtpUsername.trim());
            }
            if (!isBlank(b2AuthSmtpPassword)) {
                sender.setPassword(b2AuthSmtpPassword);
            }

            Properties props = sender.getJavaMailProperties();
            props.put("mail.transport.protocol", "smtp");
            props.put("mail.smtp.auth", String.valueOf(b2AuthSmtpAuth));
            props.put("mail.smtp.starttls.enable", String.valueOf(useStarttls));
            props.put("mail.smtp.ssl.enable", String.valueOf(useSsl));
            props.put("mail.smtp.ssl.trust", "*");
            props.put("mail.smtp.connectiontimeout", "10000");
            props.put("mail.smtp.timeout", "10000");
            props.put("mail.smtp.writetimeout", "10000");
            if (useSsl) {
                props.put("mail.smtp.socketFactory.port", String.valueOf(resolvedPort));
                props.put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
                props.put("mail.smtp.socketFactory.fallback", "false");
            }

            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(fromAddress);
            message.setTo(recipient);
            message.setSubject(subject);
            message.setText(body);

            sender.send(message);
            log.info("Sent B2Auth OTP email via dedicated SMTP ({}:{}) to masked recipient: {}",
                    b2AuthSmtpHost.trim(), resolvedPort, maskEmail(recipient));
        } catch (org.springframework.mail.MailException ex) {
            log.error("Failed to send B2Auth OTP email via dedicated SMTP ({}:{}, from={}) to {}: {}",
                    b2AuthSmtpHost.trim(), resolvedPort, maskEmail(fromAddress), maskEmail(recipient),
                    describeThrowableChain(ex));
            throw new MailException(failureMessage, "EMAIL_DELIVERY_UNAVAILABLE", failureStatus);
        }
    }

    protected void sendViaLocalPostfixRelay(String recipient, String otp, String fromAddress) {
        dispatchViaLocalPostfixRelay(
                recipient,
                "Your BNX Mail Password Reset OTP",
                buildOtpEmailBody(otp),
                fromAddress,
                "Failed to send verification code email. Please try again later.",
                HttpStatus.BAD_REQUEST);
    }

    private void dispatchViaLocalPostfixRelay(
            String recipient,
            String subject,
            String body,
            String fromAddress,
            String failureMessage,
            HttpStatus failureStatus) {
        String host = isBlank(localSmtpHost) ? "localhost" : localSmtpHost.trim();
        int port = localSmtpPort > 0 ? localSmtpPort : 25;
        String domain = isBlank(mailDomain) ? "bnxmail.com" : mailDomain.trim();

        try {
            sendViaRelayHostAndSender(host, port, domain, recipient, subject, body, fromAddress);
            log.info("Sent B2Auth OTP email via local MTA ({}:{}) to masked recipient: {}",
                    host, port, maskEmail(recipient));
        } catch (MessagingException primaryEx) {
            MessagingException latestEx = primaryEx;
            String effectiveHost = host;
            // On Linux/Docker hosts where 'localhost' resolves to ::1 while Postfix binds 127.0.0.1
            if ("localhost".equalsIgnoreCase(host) && isConnectFailure(primaryEx)) {
                effectiveHost = "127.0.0.1";
                try {
                    sendViaRelayHostAndSender(effectiveHost, port, domain, recipient, subject, body, fromAddress);
                    log.info("Sent B2Auth OTP email via IPv4 local MTA (127.0.0.1:{}) to masked recipient: {}",
                            port, maskEmail(recipient));
                    return;
                } catch (MessagingException ipv4Ex) {
                    latestEx = ipv4Ex;
                }
            }
            // Retry once with provisioned admin@domain if Postfix rejects unlisted noreply sender
            String fallbackAdminFrom = "admin@" + domain;
            if (isSenderRejectedError(latestEx) && !fallbackAdminFrom.equalsIgnoreCase(fromAddress)) {
                try {
                    sendViaRelayHostAndSender(effectiveHost, port, domain, recipient, subject, body, fallbackAdminFrom);
                    log.info("Sent B2Auth OTP email via local MTA ({}:{}) using fallback sender to masked recipient: {}",
                            effectiveHost, port, maskEmail(recipient));
                    return;
                } catch (MessagingException senderFallbackEx) {
                    latestEx = senderFallbackEx;
                }
            }
            log.error("Failed to send B2Auth OTP email via local MTA ({}:{}, from={}) to {}: {}",
                    effectiveHost, port, maskEmail(fromAddress), maskEmail(recipient), describeThrowableChain(latestEx));
            throw new MailException(failureMessage, "EMAIL_DELIVERY_UNAVAILABLE", failureStatus);
        }
    }

    private void sendViaRelayHostAndSender(
            String host,
            int port,
            String domain,
            String recipient,
            String subject,
            String body,
            String fromAddress) throws MessagingException {
        Properties props = new Properties();
        props.put("mail.smtp.host", host);
        props.put("mail.smtp.port", String.valueOf(port));
        props.put("mail.smtp.auth", "false");
        props.put("mail.smtp.starttls.enable", "false");
        props.put("mail.smtp.ssl.trust", "*");
        props.put("mail.smtp.localhost", "mail." + domain);
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "10000");
        props.put("mail.smtp.writetimeout", "10000");

        Session session = Session.getInstance(props);
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(fromAddress));
        message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(recipient));
        message.setSubject(subject, "UTF-8");
        message.setText(body, "UTF-8");
        message.setSentDate(new Date());
        message.setHeader("Message-ID", "<otp-" + UUID.randomUUID() + "@" + domain + ">");
        message.saveChanges();

        dispatchMimeMessage(session, message);
    }

    private boolean isConnectFailure(Throwable throwable) {
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth < 6) {
            String name = current.getClass().getSimpleName();
            String msg = current.getMessage() != null ? current.getMessage().toLowerCase() : "";
            if (current instanceof java.net.ConnectException
                    || name.contains("ConnectException")
                    || msg.contains("couldn't connect")
                    || msg.contains("connection refused")) {
                return true;
            }
            if (current instanceof MessagingException me && me.getNextException() != null) {
                current = me.getNextException();
            } else {
                current = current.getCause();
            }
            depth++;
        }
        return false;
    }

    private boolean isSenderRejectedError(Throwable throwable) {
        String chain = describeThrowableChain(throwable).toLowerCase();
        return chain.contains("sender") && (chain.contains("550") || chain.contains("553") || chain.contains("reject") || chain.contains("not owned"));
    }

    protected void dispatchMimeMessage(Session session, MimeMessage message) throws MessagingException {
        Transport transport = null;
        try {
            transport = session.getTransport("smtp");
            transport.connect();
            transport.sendMessage(message, message.getAllRecipients());
        } finally {
            if (transport != null) {
                try {
                    transport.close();
                } catch (MessagingException ignored) {
                }
            }
        }
    }

    private String resolveFromAddress(String preferredFrom) {
        return resolveFromAddress(preferredFrom, false);
    }

    private String resolveFromAddress(String preferredFrom, boolean useDedicatedAuthFallback) {
        if (!isBlank(b2AuthMailFrom)) {
            return b2AuthMailFrom.trim();
        }
        if (useDedicatedAuthFallback && b2AuthSmtpAuth && !isBlank(b2AuthSmtpUsername) && b2AuthSmtpUsername.contains("@")) {
            return b2AuthSmtpUsername.trim();
        }
        if (!isBlank(preferredFrom)) {
            return preferredFrom.trim();
        }
        if (!isBlank(defaultMailFrom)) {
            return defaultMailFrom.trim();
        }
        return "noreply@bnxmail.com";
    }

    private String describeThrowableChain(Throwable throwable) {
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
            if (!isBlank(current.getMessage())) {
                sb.append(": ").append(current.getMessage());
            }
            if (current instanceof MessagingException me && me.getNextException() != null) {
                current = me.getNextException();
            } else {
                current = current.getCause();
            }
            depth++;
        }
        return sb.toString();
    }

    private String buildOtpEmailBody(String otp) {
        return "Your OTP for password reset is: " + otp
                + "\nThis code will expire in 15 minutes.\n\nIf you did not request this code, please ignore this email or contact support.";
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private String maskEmail(String email) {
        if (email == null || email.isEmpty()) {
            return "***";
        }
        int at = email.indexOf('@');
        if (at <= 1) {
            return "***" + (at >= 0 ? email.substring(at) : "");
        }
        return email.charAt(0) + "***" + email.substring(at);
    }
}
