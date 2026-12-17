package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.RegisterRequest;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.*;
import com.btctech.mailapp.strategy.PersonalRegistrationStrategy;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ParentOtpServiceTest {

    private AuthService authService;
    private UserRepository userRepository;
    private JavaMailSender javaMailSender;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        javaMailSender = mock(JavaMailSender.class);

        when(userRepository.findAllByMailAccountEmailIgnoreCase(anyString()))
                .thenReturn(Collections.emptyList());
        when(userRepository.findFirstByEmailIgnoreCase(anyString()))
                .thenReturn(Optional.empty());

        authService = new AuthService(
                mock(RefreshTokenRepository.class),
                mock(AppealRepository.class),
                mock(JwtUtil.class),
                mock(MailboxService.class),
                mock(SessionService.class),
                mock(UserService.class),
                userRepository,
                mock(MailAccountRepository.class),
                mock(PasswordResetTokenRepository.class),
                javaMailSender,
                mock(BusinessProfileRepository.class),
                mock(ExternalAppSessionRepository.class),
                mock(SimpMessagingTemplate.class)
        );
        ReflectionTestUtils.setField(authService, "mailFrom", "noreply@bnxmail.com");
    }

    @Test
    @DisplayName("Parent OTP sends via local Postfix relay when global SMTP is missing and targets exact entered parent email")
    void testSendParentOtpUsesLocalPostfixRelayWhenSmtpMissing() throws Exception {
        User personalParent = new User();
        personalParent.setId(10L);
        personalParent.setEmail("other.parent@bnxmail.com");
        personalParent.setAccountType(AccountType.PUBLIC);
        personalParent.setActive(true);
        when(userRepository.findAllByMailAccountEmailIgnoreCase("other.parent@bnxmail.com"))
                .thenReturn(List.of(personalParent));

        List<MimeMessage> dispatched = new ArrayList<>();
        B2AuthRecoveryDeliveryService deliveryService = new B2AuthRecoveryDeliveryService() {
            @Override
            protected void dispatchMimeMessage(Session session, MimeMessage message) {
                dispatched.add(message);
            }
        };
        ReflectionTestUtils.setField(deliveryService, "b2AuthSmtpHost", "");
        ReflectionTestUtils.setField(deliveryService, "localSmtpHost", "localhost");
        ReflectionTestUtils.setField(deliveryService, "localSmtpPort", 25);
        ReflectionTestUtils.setField(deliveryService, "mailDomain", "bnxmail.com");
        ReflectionTestUtils.setField(deliveryService, "defaultMailFrom", "noreply@bnxmail.com");

        ReflectionTestUtils.setField(authService, "smtpHost", "");
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", deliveryService);

        authService.sendParentOtp("  Other.Parent@BNXMAIL.COM ", "Ravi Kumar", "+919876543210");

        assertEquals(1, dispatched.size());
        MimeMessage sent = dispatched.get(0);
        assertEquals("other.parent@bnxmail.com", sent.getRecipients(Message.RecipientType.TO)[0].toString());
        assertEquals("BNX Mail Parent Consent Verification", sent.getSubject());
        String body = (String) sent.getContent();
        assertTrue(body.contains("Hello Ravi Kumar,"));
        String otp = extractOtp(body);

        assertTrue(authService.verifyParentOtp("OTHER.PARENT@bnxmail.com", " " + otp + " "));
        verifyNoInteractions(javaMailSender);

        // Single-use OTP should not verify a second time
        assertThrows(MailException.class, () -> authService.verifyParentOtp("other.parent@bnxmail.com", otp));
    }

    @Test
    @DisplayName("Parent OTP falls back to B2AuthRecoveryDeliveryService when primary JavaMailSender fails for external or business parent")
    void testSendParentOtpFallsBackWhenJavaMailSenderFails() throws Exception {
        User businessParent = new User();
        businessParent.setId(22L);
        businessParent.setEmail("owner@acmecorp.com");
        businessParent.setAccountType(AccountType.BUSINESS);
        businessParent.setActive(true);
        when(userRepository.findFirstByEmailIgnoreCase("owner@acmecorp.com"))
                .thenReturn(Optional.of(businessParent));

        doThrow(new MailSendException("554 Relay access denied")).when(javaMailSender).send(any(SimpleMailMessage.class));

        List<MimeMessage> fallbackDispatched = new ArrayList<>();
        B2AuthRecoveryDeliveryService deliveryService = new B2AuthRecoveryDeliveryService() {
            @Override
            protected void dispatchMimeMessage(Session session, MimeMessage message) {
                fallbackDispatched.add(message);
            }
        };
        ReflectionTestUtils.setField(deliveryService, "b2AuthSmtpHost", "");
        ReflectionTestUtils.setField(deliveryService, "localSmtpHost", "localhost");
        ReflectionTestUtils.setField(deliveryService, "localSmtpPort", 25);
        ReflectionTestUtils.setField(deliveryService, "mailDomain", "bnxmail.com");

        ReflectionTestUtils.setField(authService, "smtpHost", "smtp.example.com");
        ReflectionTestUtils.setField(authService, "smtpAuth", true);
        ReflectionTestUtils.setField(authService, "smtpUsername", "user");
        ReflectionTestUtils.setField(authService, "smtpPassword", "pass");
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", deliveryService);

        authService.sendParentOtp("owner@acmecorp.com", "Acme Owner", "9876543210");

        assertEquals(1, fallbackDispatched.size());
        assertEquals("owner@acmecorp.com",
                fallbackDispatched.get(0).getRecipients(Message.RecipientType.TO)[0].toString());
        String otp = extractOtp((String) fallbackDispatched.get(0).getContent());
        assertTrue(authService.verifyParentOtp("owner@acmecorp.com", otp));
    }

    @Test
    @DisplayName("Supports external parent emails and enforces 60s cooldown only after successful send")
    void testExternalParentEmailAndCooldownBehavior() {
        ReflectionTestUtils.setField(authService, "smtpHost", "smtp.example.com");
        ReflectionTestUtils.setField(authService, "smtpAuth", true);
        ReflectionTestUtils.setField(authService, "smtpUsername", "user");
        ReflectionTestUtils.setField(authService, "smtpPassword", "pass");

        // First attempt fails at transport level -> should throw exact message and NOT trigger cooldown
        doThrow(new MailSendException("Temporary failure")).when(javaMailSender).send(any(SimpleMailMessage.class));
        MailException failedSend = assertThrows(MailException.class,
                () -> authService.sendParentOtp("external.parent@gmail.com"));
        assertEquals("Failed to send verification email to parent. Please try again later.", failedSend.getMessage());

        // Immediate retry should succeed cleanly instead of hitting false cooldown
        doNothing().when(javaMailSender).send(any(SimpleMailMessage.class));
        assertDoesNotThrow(() -> authService.sendParentOtp("external.parent@gmail.com"));

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(javaMailSender, times(2)).send(captor.capture());
        assertEquals("external.parent@gmail.com", captor.getAllValues().get(1).getTo()[0]);

        // Second consecutive request within 60s after success MUST hit cooldown
        MailException cooldownEx = assertThrows(MailException.class,
                () -> authService.sendParentOtp("external.parent@gmail.com"));
        assertEquals(OtpRateLimitService.ERR_OTP_COOLDOWN, cooldownEx.getErrorCode());
    }

    @Test
    @DisplayName("Rejects CHILD accounts, inactive accounts, and invalid emails before attempting mail delivery")
    void testRejectsIneligibleAndInvalidParentEmails() {
        User childAccount = new User();
        childAccount.setId(99L);
        childAccount.setEmail("minor@bnxmail.com");
        childAccount.setAccountType(AccountType.CHILD);
        childAccount.setActive(true);
        when(userRepository.findFirstByEmailIgnoreCase("minor@bnxmail.com"))
                .thenReturn(Optional.of(childAccount));

        MailException childEx = assertThrows(MailException.class,
                () -> authService.sendParentOtp("minor@bnxmail.com"));
        assertTrue(childEx.getMessage().contains("child account cannot be used"));

        User inactiveAccount = new User();
        inactiveAccount.setId(100L);
        inactiveAccount.setEmail("inactive@bnxmail.com");
        inactiveAccount.setAccountType(AccountType.PUBLIC);
        inactiveAccount.setActive(false);
        when(userRepository.findFirstByEmailIgnoreCase("inactive@bnxmail.com"))
                .thenReturn(Optional.of(inactiveAccount));

        MailException inactiveEx = assertThrows(MailException.class,
                () -> authService.sendParentOtp("inactive@bnxmail.com"));
        assertTrue(inactiveEx.getMessage().contains("inactive"));

        assertThrows(MailException.class, () -> authService.sendParentOtp("not-an-email"));
        verifyNoInteractions(javaMailSender);
    }

    @Test
    @DisplayName("PersonalRegistrationStrategy links eligible parent case-insensitively regardless of email source")
    void testPersonalRegistrationLinksEligibleParentCaseInsensitively() {
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        when(passwordEncoder.encode("Secret@123")).thenReturn("hashed");
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User businessParent = new User();
        businessParent.setId(55L);
        businessParent.setEmail("parent.biz@company.com");
        businessParent.setAccountType(AccountType.BUSINESS);
        businessParent.setActive(true);
        when(userRepository.findAllByMailAccountEmailIgnoreCase("parent.biz@company.com"))
                .thenReturn(Collections.emptyList());
        when(userRepository.findFirstByEmailIgnoreCase("parent.biz@company.com"))
                .thenReturn(Optional.of(businessParent));

        PersonalRegistrationStrategy strategy = new PersonalRegistrationStrategy(userRepository, passwordEncoder);
        RegisterRequest req = new RegisterRequest();
        req.setUsername("childuser123");
        req.setPassword("Secret@123");
        req.setDob(LocalDate.now().minusYears(12));
        req.setParentEmail("  Parent.Biz@COMPANY.COM ");

        User created = strategy.register(req);
        assertEquals(AccountType.CHILD, created.getAccountType());
        assertNotNull(created.getParent());
        assertEquals(55L, created.getParent().getId());
    }

    private String extractOtp(String body) {
        Matcher m = Pattern.compile("(\\d{6})").matcher(body);
        assertTrue(m.find(), "Expected 6-digit OTP in email body");
        return m.group(1);
    }
}
