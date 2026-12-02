package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.CreateEmailRequest;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.Domain;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.DomainRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class MailboxServiceTest {

    @TempDir
    Path tempRoot;

    private MailAccountRepository mailAccountRepository;
    private DomainRepository domainRepository;
    private UserRepository userRepository;
    private PasswordEncoder passwordEncoder;
    private SessionService sessionService;
    private JavaMailSender javaMailSender;
    private WelcomeEmailService welcomeEmailService;
    private MailboxService mailboxService;

    @BeforeEach
    void setUp() throws Exception {
        mailAccountRepository = mock(MailAccountRepository.class);
        domainRepository = mock(DomainRepository.class);
        userRepository = mock(UserRepository.class);
        passwordEncoder = mock(PasswordEncoder.class);
        sessionService = mock(SessionService.class);
        javaMailSender = mock(JavaMailSender.class);
        welcomeEmailService = mock(WelcomeEmailService.class);

        when(passwordEncoder.encode(anyString())).thenAnswer(inv -> "$2a$10$" + inv.getArgument(0));
        when(sessionService.encrypt(anyString())).thenAnswer(inv -> "ENC:" + inv.getArgument(0));
        when(mailAccountRepository.save(any(MailAccount.class))).thenAnswer(inv -> inv.getArgument(0));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        mailboxService = new MailboxService(
                mailAccountRepository,
                domainRepository,
                userRepository,
                passwordEncoder,
                sessionService,
                javaMailSender,
                welcomeEmailService
        );
        ReflectionTestUtils.setField(mailboxService, "mailDomain", "bnxmail.com");
        ReflectionTestUtils.setField(mailboxService, "basePath", tempRoot.toAbsolutePath().toString());
    }

    @Test
    @DisplayName("ensureMailboxProvisioned preserves existing valid Maildir path and historical messages without overwriting DB or creating new directory")
    void testEnsureMailboxProvisionedPreservesExistingPopulatedMaildir() throws Exception {
        Path legacyBase = tempRoot.resolve("legacy-mail");
        Path legacyMailbox = legacyBase.resolve("btctech.shop").resolve("alice");
        Path legacyCur = legacyMailbox.resolve("Maildir").resolve("cur");
        Files.createDirectories(legacyCur);
        Path historicalMsg = legacyCur.resolve("1700000000.M123P1.mail");
        Files.writeString(historicalMsg, "Subject: Historical Email\r\n\r\nRetained body");

        MailAccount account = new MailAccount();
        account.setId(42L);
        account.setUserId(10L);
        account.setEmail("alice@bnxmail.com");
        account.setEmailName("alice");
        account.setMaildirPath(legacyMailbox.toAbsolutePath().toString());

        when(mailAccountRepository.findByEmail("alice@bnxmail.com")).thenReturn(Optional.of(account));

        mailboxService.ensureMailboxProvisioned("alice@bnxmail.com");

        assertEquals(legacyMailbox.toAbsolutePath().toString(), account.getMaildirPath());
        assertTrue(Files.exists(historicalMsg), "Historical message file must remain intact");
        assertFalse(Files.exists(tempRoot.resolve("bnxmail.com").resolve("alice")),
                "Must not create a competing empty Maildir when existing maildir_path is valid");
        verify(mailAccountRepository, never()).save(any(MailAccount.class));
    }

    @Test
    @DisplayName("ensureMailboxProvisioned adopts existing Maildir at storage base when DB maildir_path was stale without wiping files")
    void testEnsureMailboxProvisionedAdoptsExistingMaildirWhenDbPathStale() throws Exception {
        Path existingDir = tempRoot.resolve("bnxmail.com").resolve("bob");
        Path existingCur = existingDir.resolve("Maildir").resolve("cur");
        Files.createDirectories(existingCur);
        Path existingMsg = existingCur.resolve("1700000001.M456P1.mail");
        Files.writeString(existingMsg, "Subject: Old Retained Email\r\n\r\nBody");

        MailAccount account = new MailAccount();
        account.setId(43L);
        account.setUserId(11L);
        account.setEmail("bob@bnxmail.com");
        account.setEmailName("bob");
        account.setMaildirPath("/nonexistent/stale/path");

        when(mailAccountRepository.findByEmail("bob@bnxmail.com")).thenReturn(Optional.of(account));

        mailboxService.ensureMailboxProvisioned("bob@bnxmail.com");

        assertEquals(existingDir.toAbsolutePath().toString(), account.getMaildirPath());
        assertTrue(Files.exists(existingMsg), "Existing messages must remain untouched");
        verify(mailAccountRepository, times(1)).save(account);
    }

    @Test
    @DisplayName("createCustomEmail rejects case-insensitive duplicate email and preserves existing user.email when adding secondary mailbox")
    void testCreateCustomEmailDoesNotOverwriteExistingUserEmailOrDuplicate() {
        User user = new User();
        user.setId(99L);
        user.setUsername("legacyuser");
        user.setEmail("legacyuser@btctech.shop");
        user.setAccountType(AccountType.PUBLIC);

        MailAccount existingPrimary = new MailAccount();
        existingPrimary.setId(1L);
        existingPrimary.setUserId(99L);
        existingPrimary.setEmail("legacyuser@btctech.shop");
        existingPrimary.setIsPrimary(true);

        Domain dom = new Domain();
        dom.setId(2L);
        dom.setDomain("bnxmail.com");
        when(domainRepository.findByDomain("bnxmail.com")).thenReturn(Optional.of(dom));
        when(mailAccountRepository.findByUserId(99L)).thenReturn(List.of(existingPrimary));
        when(mailAccountRepository.existsByEmail("alias1@bnxmail.com")).thenReturn(false);
        when(mailAccountRepository.findAllByEmailIgnoreCase("alias1@bnxmail.com")).thenReturn(List.of());

        CreateEmailRequest req = new CreateEmailRequest();
        req.setEmailName("alias1");
        req.setIsPrimary(false);

        MailAccount created = mailboxService.createCustomEmail(user, req, "SecretPass123", null);
        assertEquals("alias1@bnxmail.com", created.getEmail());
        assertEquals("legacyuser@btctech.shop", user.getEmail(),
                "Creating a secondary mailbox must not overwrite an existing user's legacy primary email");

        when(mailAccountRepository.findAllByEmailIgnoreCase("alias1@bnxmail.com")).thenReturn(List.of(created));
        assertThrows(MailException.class, () -> mailboxService.createCustomEmail(user, req, "SecretPass123", null));
    }

    @Test
    @DisplayName("resolveMailboxEmail prefers active primary MailAccount and resolves case-insensitively")
    void testResolveMailboxEmailPreservesLegacyPrimaryMailbox() {
        User user = new User();
        user.setId(55L);
        user.setUsername("legacyacct");
        user.setEmail("legacyacct@btctech.shop");

        MailAccount primary = new MailAccount();
        primary.setId(101L);
        primary.setUserId(55L);
        primary.setEmail("legacyacct@btctech.shop");
        primary.setIsPrimary(true);
        primary.setActive(true);

        when(mailAccountRepository.findByEmail("legacyacct")).thenReturn(Optional.empty());
        when(mailAccountRepository.findAllByEmailIgnoreCase("legacyacct")).thenReturn(List.of());
        when(userRepository.findByEmail("legacyacct")).thenReturn(Optional.empty());
        when(userRepository.findFirstByEmailIgnoreCase("legacyacct")).thenReturn(Optional.empty());
        when(userRepository.findByUsername("legacyacct")).thenReturn(Optional.of(user));
        when(mailAccountRepository.findByUserId(55L)).thenReturn(List.of(primary));

        assertEquals("legacyacct@btctech.shop", mailboxService.resolveMailboxEmail("LegacyAcct"));
    }
}
