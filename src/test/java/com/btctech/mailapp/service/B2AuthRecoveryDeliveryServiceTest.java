package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.SendOtpRequest;
import com.btctech.mailapp.entity.PasswordResetToken;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.*;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class B2AuthRecoveryDeliveryServiceTest {

    private AuthService authService;
    private UserService userService;
    private PasswordResetTokenRepository passwordResetTokenRepository;
    private JavaMailSender javaMailSender;
    private User testUser;

    @BeforeEach
    void setUp() {
        userService = mock(UserService.class);
        passwordResetTokenRepository = mock(PasswordResetTokenRepository.class);
        javaMailSender = mock(JavaMailSender.class);

        authService = spy(new AuthService(
                mock(RefreshTokenRepository.class),
                mock(AppealRepository.class),
                mock(JwtUtil.class),
                mock(MailboxService.class),
                mock(SessionService.class),
                userService,
                mock(UserRepository.class),
                mock(MailAccountRepository.class),
                passwordResetTokenRepository,
                javaMailSender,
                mock(BusinessProfileRepository.class),
                mock(ExternalAppSessionRepository.class),
                mock(SimpMessagingTemplate.class)
        ));

        testUser = new User();
        testUser.setId(42L);
        testUser.setUsername("b2authuser");
        testUser.setEmail("b2authuser@bnxmail.com");
        testUser.setRecoveryEmail("recovery@external.com");
        testUser.setPhoneNumber("+919876543210");

        when(userService.getUserByEmailOrUsername("b2authuser@bnxmail.com")).thenReturn(testUser);
        when(passwordResetTokenRepository.save(any(PasswordResetToken.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    @DisplayName("B2Auth recovery EMAIL uses local Postfix relay when global SPRING_MAIL_HOST is missing")
    void testEmailRecoveryFallsBackToLocalPostfixRelayWhenGlobalSmtpMissing() {
        List<MimeMessage> dispatched = new ArrayList<>();
        B2AuthRecoveryDeliveryService deliveryService = new B2AuthRecoveryDeliveryService() {
            @Override
            protected void dispatchMimeMessage(Session session, MimeMessage message) {
                dispatched.add(message);
                assertEquals("localhost", session.getProperty("mail.smtp.host"));
                assertEquals("25", session.getProperty("mail.smtp.port"));
                assertEquals("false", session.getProperty("mail.smtp.auth"));
            }
        };
        ReflectionTestUtils.setField(deliveryService, "b2AuthSmtpHost", "");
        ReflectionTestUtils.setField(deliveryService, "localSmtpHost", "localhost");
        ReflectionTestUtils.setField(deliveryService, "localSmtpPort", 25);
        ReflectionTestUtils.setField(deliveryService, "mailDomain", "bnxmail.com");
        ReflectionTestUtils.setField(deliveryService, "defaultMailFrom", "noreply@bnxmail.com");

        ReflectionTestUtils.setField(authService, "smtpHost", "");
        ReflectionTestUtils.setField(authService, "smtpUsername", "");
        ReflectionTestUtils.setField(authService, "smtpPassword", "");
        ReflectionTestUtils.setField(authService, "mailFrom", "noreply@bnxmail.com");
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", deliveryService);

        SendOtpRequest req = new SendOtpRequest();
        req.setIdentifier("b2authuser@bnxmail.com");
        req.setMethod("EMAIL");

        assertDoesNotThrow(() -> authService.sendRecoveryOtp(req));
        assertEquals(1, dispatched.size());
        verifyNoInteractions(javaMailSender);
    }

    @Test
    @DisplayName("B2Auth recovery EMAIL prefers isolated B2AUTH_SMTP_* when configured")
    void testEmailRecoveryPrefersDedicatedB2AuthSmtp() {
        List<String> sentViaDedicated = new ArrayList<>();
        B2AuthRecoveryDeliveryService deliveryService = new B2AuthRecoveryDeliveryService() {
            @Override
            protected void sendViaDedicatedSmtp(String recipient, String otp, String fromAddress) {
                sentViaDedicated.add(recipient + "|" + fromAddress + "|" + otp);
            }
        };
        ReflectionTestUtils.setField(deliveryService, "b2AuthSmtpHost", "smtp.b2auth-isolated.com");
        ReflectionTestUtils.setField(deliveryService, "b2AuthMailFrom", "recovery@b2auth.com");

        ReflectionTestUtils.setField(authService, "smtpHost", "smtp.global-bnx.com");
        ReflectionTestUtils.setField(authService, "smtpUsername", "global-user");
        ReflectionTestUtils.setField(authService, "smtpPassword", "global-pass");
        ReflectionTestUtils.setField(authService, "smtpAuth", true);
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", deliveryService);

        SendOtpRequest req = new SendOtpRequest();
        req.setIdentifier("b2authuser@bnxmail.com");
        req.setMethod("EMAIL");

        authService.sendRecoveryOtp(req);
        assertEquals(1, sentViaDedicated.size());
        assertTrue(sentViaDedicated.get(0).startsWith("recovery@external.com|recovery@b2auth.com|"));
        verifyNoInteractions(javaMailSender);
    }

    @Test
    @DisplayName("B2Auth recovery PHONE falls back once to active working SMS template if forgot-password template fails")
    void testPhoneRecoveryFallsBackWhenForgotTemplateInvalid() {
        B2AuthRecoveryDeliveryService deliveryService = new B2AuthRecoveryDeliveryService();
        ReflectionTestUtils.setField(deliveryService, "b2AuthSmsForgotPasswordTemplateId", "");

        ReflectionTestUtils.setField(authService, "smsTemplateId", "WORKING_SMS_FLOW_ID");
        ReflectionTestUtils.setField(authService, "smsForgotPasswordTemplateId", "INVALID_FORGOT_FLOW_ID");
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", deliveryService);

        doThrow(new MailException("The provided flow ID or template ID is invalid."))
                .when(authService).sendSmsViaMsg91(eq("919876543210"), anyString(), eq("INVALID_FORGOT_FLOW_ID"));
        doNothing()
                .when(authService).sendSmsViaMsg91(eq("919876543210"), anyString(), eq("WORKING_SMS_FLOW_ID"));

        SendOtpRequest req = new SendOtpRequest();
        req.setIdentifier("b2authuser@bnxmail.com");
        req.setMethod("PHONE");

        assertDoesNotThrow(() -> authService.sendRecoveryOtp(req));
        verify(authService, times(1)).sendSmsViaMsg91(eq("919876543210"), anyString(), eq("INVALID_FORGOT_FLOW_ID"));
        verify(authService, times(1)).sendSmsViaMsg91(eq("919876543210"), anyString(), eq("WORKING_SMS_FLOW_ID"));
    }

    @Test
    @DisplayName("B2Auth recovery PHONE uses B2AUTH_SMS_FORGOT_PASSWORD_TEMPLATE_ID first and propagates error if fallback also fails")
    void testPhoneRecoveryPropagatesErrorWhenNoWorkingTemplateSucceeds() {
        B2AuthRecoveryDeliveryService deliveryService = new B2AuthRecoveryDeliveryService();
        ReflectionTestUtils.setField(deliveryService, "b2AuthSmsForgotPasswordTemplateId", "CUSTOM_B2AUTH_FLOW");

        ReflectionTestUtils.setField(authService, "smsTemplateId", "WORKING_SMS_FLOW_ID");
        ReflectionTestUtils.setField(authService, "smsForgotPasswordTemplateId", "GLOBAL_FORGOT_FLOW");
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", deliveryService);

        doThrow(new MailException("The provided flow ID or template ID is invalid."))
                .when(authService).sendSmsViaMsg91(eq("919876543210"), anyString(), anyString());

        SendOtpRequest req = new SendOtpRequest();
        req.setIdentifier("b2authuser@bnxmail.com");
        req.setMethod("PHONE");

        MailException ex = assertThrows(MailException.class, () -> authService.sendRecoveryOtp(req));
        assertTrue(ex.getMessage().contains("flow ID or template ID is invalid"));
        verify(authService, times(1)).sendSmsViaMsg91(eq("919876543210"), anyString(), eq("CUSTOM_B2AUTH_FLOW"));
        verify(authService, times(1)).sendSmsViaMsg91(eq("919876543210"), anyString(), eq("WORKING_SMS_FLOW_ID"));
    }
}
