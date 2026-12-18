package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.RegisterRequest;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.GlobalExceptionHandler;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
    private MailAccountRepository mailAccountRepository;
    private JavaMailSender javaMailSender;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        mailAccountRepository = mock(MailAccountRepository.class);
        javaMailSender = mock(JavaMailSender.class);

        when(userRepository.findAllByMailAccountEmailIgnoreCase(anyString()))
                .thenReturn(Collections.emptyList());
        when(userRepository.findFirstByEmailIgnoreCase(anyString()))
                .thenReturn(Optional.empty());
        when(mailAccountRepository.findByEmail(anyString()))
                .thenReturn(Optional.empty());
        when(mailAccountRepository.findAllByEmailIgnoreCase(anyString()))
                .thenReturn(Collections.emptyList());

        authService = new AuthService(
                mock(RefreshTokenRepository.class),
                mock(AppealRepository.class),
                mock(JwtUtil.class),
                mock(MailboxService.class),
                mock(SessionService.class),
                mock(UserService.class),
                userRepository,
                mailAccountRepository,
                mock(PasswordResetTokenRepository.class),
                javaMailSender,
                mock(BusinessProfileRepository.class),
                mock(ExternalAppSessionRepository.class),
                mock(SimpMessagingTemplate.class)
        );
        ReflectionTestUtils.setField(authService, "mailFrom", "noreply@bnxmail.com");
    }

    private User personalUser(Long id, String email, boolean active, Boolean isPrimary) {
        User u = new User();
        u.setId(id);
        u.setEmail(email);
        u.setUsername(email.contains("@") ? email.substring(0, email.indexOf('@')) : email);
        u.setAccountType(AccountType.PUBLIC);
        u.setActive(active);
        u.setIsPrimary(isPrimary);
        u.setIsSubId(false);
        return u;
    }

    @Test
    @DisplayName("Active PUBLIC accounts (with isPrimary true or false) send OTP via Postfix fallback and verify strictly by parent email")
    void testSendAndVerifyParentOtpForPersonalPrimaryAndNonPrimaryAccounts() throws Exception {
        User nonPrimaryPersonal = personalUser(10L, "other.parent@bnxmail.com", true, false);
        when(userRepository.findAllByMailAccountEmailIgnoreCase("other.parent@bnxmail.com"))
                .thenReturn(List.of(nonPrimaryPersonal));

        User primaryPersonal = personalUser(11L, "primary.parent@bnxmail.com", true, true);
        when(userRepository.findFirstByEmailIgnoreCase("primary.parent@bnxmail.com"))
                .thenReturn(Optional.of(primaryPersonal));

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
        authService.sendParentOtp("Primary.Parent@BNXMAIL.COM", "Meera Devi", "9876543211");

        assertEquals(2, dispatched.size());
        assertEquals("other.parent@bnxmail.com", dispatched.get(0).getRecipients(Message.RecipientType.TO)[0].toString());
        assertEquals("primary.parent@bnxmail.com", dispatched.get(1).getRecipients(Message.RecipientType.TO)[0].toString());
        String body0 = (String) dispatched.get(0).getContent();
        assertTrue(body0.contains("Hello Ravi Kumar,"));
        String otp0 = extractOtp(body0);
        String otp1 = extractOtp((String) dispatched.get(1).getContent());

        // Incorrect OTP is rejected without granting verified consent
        assertThrows(MailException.class, () -> authService.verifyParentOtp("other.parent@bnxmail.com", "000000"));
        assertThrows(MailException.class,
                () -> authService.assertVerifiedParentConsentForChildRegistration("other.parent@bnxmail.com"));

        // Valid OTP verifies strictly for that parent email
        assertTrue(authService.verifyParentOtp("OTHER.PARENT@bnxmail.com", " " + otp0 + " "));
        assertTrue(authService.verifyParentOtp("primary.parent@bnxmail.com", otp1));
        verifyNoInteractions(javaMailSender);

        assertDoesNotThrow(() -> authService.assertVerifiedParentConsentForChildRegistration("other.parent@bnxmail.com"));
        // Mismatched email does not inherit another parent's verification
        assertThrows(MailException.class,
                () -> authService.assertVerifiedParentConsentForChildRegistration("someone.else@bnxmail.com"));

        // Single-use OTP cannot verify twice
        assertThrows(MailException.class, () -> authService.verifyParentOtp("other.parent@bnxmail.com", otp0));

        // Consuming verified consent prevents replay
        authService.consumeVerifiedParentConsent("other.parent@bnxmail.com");
        assertThrows(MailException.class,
                () -> authService.assertVerifiedParentConsentForChildRegistration("other.parent@bnxmail.com"));
    }

    @Test
    @DisplayName("Primary JavaMailSender falls back to local relay for eligible Personal account and returns 503 when all transports fail")
    void testSendParentOtpFallbackAnd503OnFailure() throws Exception {
        User personalParent = personalUser(22L, "eligible.personal@bnxmail.com", true, false);
        when(userRepository.findFirstByEmailIgnoreCase("eligible.personal@bnxmail.com"))
                .thenReturn(Optional.of(personalParent));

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

        authService.sendParentOtp("eligible.personal@bnxmail.com", "Alex Roy", "9876543210");

        assertEquals(1, fallbackDispatched.size());
        assertEquals("eligible.personal@bnxmail.com",
                fallbackDispatched.get(0).getRecipients(Message.RecipientType.TO)[0].toString());
        String otp = extractOtp((String) fallbackDispatched.get(0).getContent());
        assertTrue(authService.verifyParentOtp("eligible.personal@bnxmail.com", otp));

        // Now test complete SMTP outage -> HTTP 503 SERVICE_UNAVAILABLE and no cooldown lock
        User anotherPersonal = personalUser(23L, "retry.personal@bnxmail.com", true, true);
        when(userRepository.findFirstByEmailIgnoreCase("retry.personal@bnxmail.com"))
                .thenReturn(Optional.of(anotherPersonal));
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", null);

        MailException failedSend = assertThrows(MailException.class,
                () -> authService.sendParentOtp("retry.personal@bnxmail.com"));
        assertEquals(AuthService.ERR_PARENT_OTP_DELIVERY, failedSend.getMessage());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failedSend.getHttpStatus());

        GlobalExceptionHandler advice = new GlobalExceptionHandler();
        ResponseEntity<ApiResponse<Object>> httpResponse = advice.handleMailException(failedSend);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, httpResponse.getStatusCode());
        assertEquals(AuthService.ERR_PARENT_OTP_DELIVERY, httpResponse.getBody().getMessage());

        // Subsequent working send succeeds cleanly and enforces 60s cooldown
        doNothing().when(javaMailSender).send(any(SimpleMailMessage.class));
        assertDoesNotThrow(() -> authService.sendParentOtp("retry.personal@bnxmail.com"));

        MailException cooldownEx = assertThrows(MailException.class,
                () -> authService.sendParentOtp("retry.personal@bnxmail.com"));
        assertEquals(OtpRateLimitService.ERR_OTP_COOLDOWN, cooldownEx.getErrorCode());
    }

    @Test
    @DisplayName("Rejects BUSINESS, CHILD, Sub-ID, inactive, unregistered/external, and invalid parent emails")
    void testRejectsBusinessChildInactiveSubIdUnregisteredAndInvalidParentEmails() {
        User businessParent = new User();
        businessParent.setId(55L);
        businessParent.setEmail("owner@acmecorp.com");
        businessParent.setAccountType(AccountType.BUSINESS);
        businessParent.setActive(true);
        when(userRepository.findFirstByEmailIgnoreCase("owner@acmecorp.com"))
                .thenReturn(Optional.of(businessParent));

        MailException bizEx = assertThrows(MailException.class,
                () -> authService.sendParentOtp("owner@acmecorp.com"));
        assertEquals(AuthService.ERR_PARENT_BUSINESS_BLOCKED, bizEx.getMessage());
        assertEquals(HttpStatus.BAD_REQUEST, bizEx.getHttpStatus());

        User childAccount = new User();
        childAccount.setId(99L);
        childAccount.setEmail("minor@bnxmail.com");
        childAccount.setAccountType(AccountType.CHILD);
        childAccount.setActive(true);
        when(userRepository.findFirstByEmailIgnoreCase("minor@bnxmail.com"))
                .thenReturn(Optional.of(childAccount));

        MailException childEx = assertThrows(MailException.class,
                () -> authService.sendParentOtp("minor@bnxmail.com"));
        assertEquals(AuthService.ERR_PARENT_CHILD_BLOCKED, childEx.getMessage());

        User subIdAccount = personalUser(98L, "sub.user@bnxmail.com", true, false);
        subIdAccount.setIsSubId(true);
        when(userRepository.findFirstByEmailIgnoreCase("sub.user@bnxmail.com"))
                .thenReturn(Optional.of(subIdAccount));

        MailException subIdEx = assertThrows(MailException.class,
                () -> authService.sendParentOtp("sub.user@bnxmail.com"));
        assertEquals(AuthService.ERR_PARENT_INELIGIBLE, subIdEx.getMessage());

        User inactiveAccount = personalUser(100L, "inactive@bnxmail.com", false, false);
        when(userRepository.findFirstByEmailIgnoreCase("inactive@bnxmail.com"))
                .thenReturn(Optional.of(inactiveAccount));

        MailException inactiveEx = assertThrows(MailException.class,
                () -> authService.sendParentOtp("inactive@bnxmail.com"));
        assertEquals(AuthService.ERR_PARENT_INELIGIBLE, inactiveEx.getMessage());

        MailAccount disabledMailbox = new MailAccount();
        disabledMailbox.setId(300L);
        disabledMailbox.setUserId(101L);
        disabledMailbox.setEmail("disabled.box@bnxmail.com");
        disabledMailbox.setActive(false);
        User ownerWithDisabledBox = personalUser(101L, "disabled.box@bnxmail.com", true, false);
        when(mailAccountRepository.findByEmail("disabled.box@bnxmail.com"))
                .thenReturn(Optional.of(disabledMailbox));
        when(userRepository.findById(101L)).thenReturn(Optional.of(ownerWithDisabledBox));
        assertThrows(MailException.class, () -> authService.sendParentOtp("disabled.box@bnxmail.com"));

        // Unregistered or external email must be blocked cleanly
        assertThrows(MailException.class, () -> authService.sendParentOtp("external.parent@gmail.com"));

        assertThrows(MailException.class, () -> authService.sendParentOtp("not-an-email"));
        verifyNoInteractions(javaMailSender);
    }

    @Test
    @DisplayName("PersonalRegistrationStrategy allows active PUBLIC parent and blocks Business, Child, Inactive, and Unregistered parents")
    void testPersonalRegistrationEnforcesPersonalParentEligibility() {
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        when(passwordEncoder.encode("Secret@123")).thenReturn("hashed");
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User personalParent = personalUser(56L, "parent.personal@bnxmail.com", true, false);
        when(userRepository.findAllByMailAccountEmailIgnoreCase("parent.personal@bnxmail.com"))
                .thenReturn(Collections.emptyList());
        when(userRepository.findFirstByEmailIgnoreCase("parent.personal@bnxmail.com"))
                .thenReturn(Optional.of(personalParent));

        PersonalRegistrationStrategy strategy = new PersonalRegistrationStrategy(userRepository, passwordEncoder);
        RegisterRequest req = new RegisterRequest();
        req.setUsername("childuser123");
        req.setPassword("Secret@123");
        req.setDob(LocalDate.now().minusYears(12));
        req.setParentEmail("  Parent.Personal@BNXMAIL.COM ");

        User created = strategy.register(req);
        assertEquals(AccountType.CHILD, created.getAccountType());
        assertNotNull(created.getParent());
        assertEquals(56L, created.getParent().getId());

        // Business parent blocked even during direct registration strategy invocation
        User businessParent = new User();
        businessParent.setId(55L);
        businessParent.setEmail("parent.biz@company.com");
        businessParent.setAccountType(AccountType.BUSINESS);
        businessParent.setActive(true);
        when(userRepository.findFirstByEmailIgnoreCase("parent.biz@company.com"))
                .thenReturn(Optional.of(businessParent));

        RegisterRequest bizParentChildReq = new RegisterRequest();
        bizParentChildReq.setUsername("childuser456");
        bizParentChildReq.setPassword("Secret@123");
        bizParentChildReq.setDob(LocalDate.now().minusYears(12));
        bizParentChildReq.setParentEmail("parent.biz@company.com");

        MailException bizBlock = assertThrows(MailException.class, () -> strategy.register(bizParentChildReq));
        assertEquals(AuthService.ERR_PARENT_BUSINESS_BLOCKED, bizBlock.getMessage());

        // Missing or unregistered parent blocked
        RegisterRequest noParentReq = new RegisterRequest();
        noParentReq.setUsername("childuser789");
        noParentReq.setPassword("Secret@123");
        noParentReq.setDob(LocalDate.now().minusYears(12));
        assertThrows(MailException.class, () -> strategy.register(noParentReq));

        noParentReq.setParentEmail("unregistered@gmail.com");
        assertThrows(MailException.class, () -> strategy.register(noParentReq));
    }

    @Test
    @DisplayName("Parent OTP uses authenticated localhost JavaMailSender and retries with smtpUsername when MAIL_FROM is rejected")
    void testParentOtpRetriesAuthenticatedSenderOnLocalhostJavaMailSender() {
        User personalParent = personalUser(77L, "parent.smtp@bnxmail.com", true, false);
        when(userRepository.findFirstByEmailIgnoreCase("parent.smtp@bnxmail.com"))
                .thenReturn(Optional.of(personalParent));

        ReflectionTestUtils.setField(authService, "smtpHost", "localhost");
        ReflectionTestUtils.setField(authService, "smtpAuth", true);
        ReflectionTestUtils.setField(authService, "smtpUsername", "mailer@bnxmail.com");
        ReflectionTestUtils.setField(authService, "smtpPassword", "secret");
        ReflectionTestUtils.setField(authService, "mailFrom", "noreply@bnxmail.com");

        B2AuthRecoveryDeliveryService unusedRelay = mock(B2AuthRecoveryDeliveryService.class);
        when(unusedRelay.hasDedicatedSmtpConfig()).thenReturn(false);
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", unusedRelay);

        List<SimpleMailMessage> sentMessages = new ArrayList<>();
        doAnswer(inv -> {
            SimpleMailMessage msg = inv.getArgument(0);
            sentMessages.add(msg);
            if ("noreply@bnxmail.com".equalsIgnoreCase(msg.getFrom())) {
                throw new MailSendException("553 5.7.1 <noreply@bnxmail.com>: Sender address rejected");
            }
            return null;
        }).when(javaMailSender).send(any(SimpleMailMessage.class));

        authService.sendParentOtp("parent.smtp@bnxmail.com", "Parent User", "9876543210");

        assertEquals(2, sentMessages.size());
        assertEquals("noreply@bnxmail.com", sentMessages.get(0).getFrom());
        assertEquals("mailer@bnxmail.com", sentMessages.get(1).getFrom());
        assertEquals("parent.smtp@bnxmail.com", sentMessages.get(1).getTo()[0]);
        verify(unusedRelay, never()).sendCustomOtpEmail(any(), any(), any(), any(), any());

        String otp = extractOtp(sentMessages.get(1).getText());
        assertTrue(authService.verifyParentOtp("parent.smtp@bnxmail.com", otp));
    }

    @Test
    @DisplayName("Local Postfix relay recovers from localhost ConnectException via 127.0.0.1 and from 550 unlisted sender via admin@domain")
    void testLocalPostfixRelayRecoversFromIpv6ConnectAndUnlistedSender() throws Exception {
        User personalParent = personalUser(78L, "parent.postfix@bnxmail.com", true, true);
        when(userRepository.findFirstByEmailIgnoreCase("parent.postfix@bnxmail.com"))
                .thenReturn(Optional.of(personalParent));

        List<String> attempts = new ArrayList<>();
        List<MimeMessage> delivered = new ArrayList<>();
        B2AuthRecoveryDeliveryService deliveryService = new B2AuthRecoveryDeliveryService() {
            @Override
            protected void dispatchMimeMessage(Session session, MimeMessage message) throws jakarta.mail.MessagingException {
                String host = session.getProperty("mail.smtp.host");
                String from = message.getFrom()[0].toString();
                attempts.add(host + "|" + from);
                if ("localhost".equals(host)) {
                    throw new jakarta.mail.MessagingException("Couldn't connect",
                            new java.net.ConnectException("Connection refused"));
                }
                if ("noreply@bnxmail.com".equals(from)) {
                    throw new jakarta.mail.MessagingException("550 5.1.0 <noreply@bnxmail.com>: Sender address rejected");
                }
                delivered.add(message);
            }
        };
        ReflectionTestUtils.setField(deliveryService, "b2AuthSmtpHost", "");
        ReflectionTestUtils.setField(deliveryService, "localSmtpHost", "localhost");
        ReflectionTestUtils.setField(deliveryService, "localSmtpPort", 25);
        ReflectionTestUtils.setField(deliveryService, "mailDomain", "bnxmail.com");
        ReflectionTestUtils.setField(deliveryService, "defaultMailFrom", "noreply@bnxmail.com");

        ReflectionTestUtils.setField(authService, "smtpHost", "");
        ReflectionTestUtils.setField(authService, "b2AuthRecoveryDeliveryService", deliveryService);

        authService.sendParentOtp("parent.postfix@bnxmail.com", "Postfix Parent", "9876543210");

        assertTrue(attempts.contains("localhost|noreply@bnxmail.com"));
        assertTrue(attempts.contains("127.0.0.1|noreply@bnxmail.com"));
        assertTrue(attempts.contains("127.0.0.1|admin@bnxmail.com"));
        assertEquals(1, delivered.size());
        assertEquals("parent.postfix@bnxmail.com", delivered.get(0).getRecipients(Message.RecipientType.TO)[0].toString());

        String otp = extractOtp((String) delivered.get(0).getContent());
        assertTrue(authService.verifyParentOtp("parent.postfix@bnxmail.com", otp));
    }

    private String extractOtp(String body) {
        Matcher m = Pattern.compile("(\\d{6})").matcher(body);
        assertTrue(m.find(), "Expected 6-digit OTP in email body");
        return m.group(1);
    }
}
