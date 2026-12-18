package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.config.MailboxProvisioningReconciler;
import com.btctech.mailapp.controller.AuthController;
import com.btctech.mailapp.controller.EmailManagementController;
import com.btctech.mailapp.dto.AcceptInviteRequest;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.CreateEmailRequest;
import com.btctech.mailapp.dto.RegisterRequest;
import com.btctech.mailapp.entity.*;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.*;
import com.btctech.mailapp.strategy.BusinessRegistrationStrategy;
import com.btctech.mailapp.strategy.PersonalRegistrationStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class MailboxRegistrationAndReconciliationTest {

    @TempDir
    Path tempMailRoot;

    private final Map<Long, User> usersById = new LinkedHashMap<>();
    private final Map<Long, MailAccount> mailAccountsById = new LinkedHashMap<>();
    private final Map<Long, Domain> domainsById = new LinkedHashMap<>();
    private final Map<Long, Organization> orgsById = new LinkedHashMap<>();
    private final AtomicLong userIdSeq = new AtomicLong(100);
    private final AtomicLong mailIdSeq = new AtomicLong(500);
    private final AtomicLong domainIdSeq = new AtomicLong(1);
    private final AtomicLong orgIdSeq = new AtomicLong(10);

    private UserRepository userRepository;
    private MailAccountRepository mailAccountRepository;
    private DomainRepository domainRepository;
    private OrganizationRepository organizationRepository;
    private PasswordEncoder passwordEncoder;
    private SessionService sessionService;
    private WelcomeEmailService welcomeEmailService;
    private MailboxService mailboxService;
    private UserService userService;
    private AuthController authController;
    private EmailManagementController emailController;
    private JwtUtil jwtUtil;

    @BeforeEach
    void setUp() throws Exception {
        usersById.clear();
        mailAccountsById.clear();
        domainsById.clear();
        orgsById.clear();

        Domain legacyDomain = new Domain();
        legacyDomain.setId(domainIdSeq.getAndIncrement());
        legacyDomain.setDomain("btctech.shop");
        legacyDomain.setActive(true);
        domainsById.put(legacyDomain.getId(), legacyDomain);

        userRepository = createUserRepositoryProxy();
        mailAccountRepository = createMailAccountRepositoryProxy();
        domainRepository = createDomainRepositoryProxy();
        organizationRepository = createOrganizationRepositoryProxy();

        passwordEncoder = mock(PasswordEncoder.class);
        when(passwordEncoder.encode(anyString())).thenAnswer(inv -> "$2a$10$" + inv.getArgument(0));
        when(passwordEncoder.matches(anyString(), anyString())).thenAnswer(inv -> {
            String raw = inv.getArgument(0);
            String encoded = inv.getArgument(1);
            return ("$2a$10$" + raw).equals(encoded);
        });

        sessionService = mock(SessionService.class);
        when(sessionService.encrypt(anyString())).thenAnswer(inv -> "ENC:" + inv.getArgument(0));
        when(sessionService.decrypt(anyString())).thenAnswer(inv -> {
            String val = inv.getArgument(0);
            return val != null && val.startsWith("ENC:") ? val.substring(4) : val;
        });

        welcomeEmailService = mock(WelcomeEmailService.class);
        mailboxService = new MailboxService(
                mailAccountRepository,
                domainRepository,
                userRepository,
                passwordEncoder,
                sessionService,
                mock(JavaMailSender.class),
                welcomeEmailService
        );
        ReflectionTestUtils.setField(mailboxService, "mailDomain", "bnxmail.com");
        ReflectionTestUtils.setField(mailboxService, "basePath", tempMailRoot.toAbsolutePath().toString());

        OrganizationService orgService = new OrganizationService(organizationRepository);
        PersonalRegistrationStrategy personalStrategy = new PersonalRegistrationStrategy(userRepository, passwordEncoder);
        BusinessRegistrationStrategy businessStrategy = new BusinessRegistrationStrategy(
                userRepository, orgService, mock(BusinessProfileRepository.class), passwordEncoder);
        userService = new UserService(
                userRepository,
                passwordEncoder,
                mailAccountRepository,
                mock(UserSettingsRepository.class),
                mock(ActivityLogRepository.class),
                List.of(personalStrategy, businessStrategy),
                sessionService
        );

        jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret",
                "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);

        AuthService authService = new AuthService(
                mock(RefreshTokenRepository.class),
                mock(AppealRepository.class),
                jwtUtil,
                mailboxService,
                sessionService,
                userService,
                userRepository,
                mailAccountRepository,
                mock(PasswordResetTokenRepository.class),
                mock(JavaMailSender.class),
                mock(BusinessProfileRepository.class),
                mock(ExternalAppSessionRepository.class),
                mock(org.springframework.messaging.simp.SimpMessagingTemplate.class)
        );

        SystemSettingRepository settingRepo = mock(SystemSettingRepository.class);
        when(settingRepo.findById(anyString())).thenReturn(Optional.empty());

        authController = new AuthController(
                userService,
                mailboxService,
                jwtUtil,
                sessionService,
                authService,
                mock(TwoFactorService.class),
                settingRepo,
                mock(BusinessProfileRepository.class),
                userRepository
        );
        emailController = new EmailManagementController(mailboxService, userService, sessionService, jwtUtil);
    }

    @Test
    @DisplayName("New registration provisions MailAccount, active Domain bnxmail.com, Maildir, and keeps Step 2 idempotent")
    void testRegisterImmediatelyProvisionsMailboxAndStep2RemainsIdempotent() {
        RegisterRequest req = new RegisterRequest();
        req.setMode("PERSONAL");
        req.setUsername("DilliPrasath124");
        req.setPassword("SecurePass!124");
        req.setFirstName("Dilli");
        req.setLastName("Prasath");
        req.setDob(LocalDate.of(1998, 7, 12));
        req.setPhoneNumber("+919876543210");

        ResponseEntity<ApiResponse<Map<String, Object>>> regResponse = authController.register(req);
        assertTrue(regResponse.getStatusCode().is2xxSuccessful());
        assertNotNull(regResponse.getBody());
        assertTrue(regResponse.getBody().isSuccess());

        Map<String, Object> regData = regResponse.getBody().getData();
        String tempToken = (String) regData.get("tempToken");
        assertEquals("dilliprasath124@bnxmail.com", regData.get("email"));
        assertEquals(Boolean.TRUE, regData.get("mailboxProvisioned"));

        // Verify MailAccount, Domain, Dovecot password, active=true, and Maildir exist immediately after Step 1
        MailAccount provisioned = mailAccountRepository.findByEmail("dilliprasath124@bnxmail.com").orElse(null);
        assertNotNull(provisioned, "MailAccount must exist immediately after registration");
        assertTrue(Boolean.TRUE.equals(provisioned.getActive()), "MailAccount must be active");
        assertTrue(Boolean.TRUE.equals(provisioned.getIsPrimary()));
        assertEquals("dilliprasath124", provisioned.getEmailName());
        assertTrue(provisioned.getPassword().startsWith("{BLF-CRYPT}"), "Must store Dovecot {BLF-CRYPT} password hash");
        assertEquals("ENC:SecurePass!124", provisioned.getEncryptedPassword());

        Domain bnxDomain = domainRepository.findByDomain("bnxmail.com").orElse(null);
        assertNotNull(bnxDomain, "bnxmail.com domain record must exist");
        assertTrue(Boolean.TRUE.equals(bnxDomain.getActive()));
        assertEquals(bnxDomain.getId(), provisioned.getDomainId(), "MailAccount.domainId must match bnxmail.com domain");

        Path maildirCur = tempMailRoot.resolve("bnxmail.com").resolve("dilliprasath124").resolve("Maildir").resolve("cur");
        assertTrue(Files.isDirectory(maildirCur), "Maildir structure must be created on disk");

        // Step 2 (/api/emails/create with tempToken) succeeds idempotently without creating a duplicate row
        CreateEmailRequest step2Req = new CreateEmailRequest();
        step2Req.setEmailName("dilliprasath124");
        step2Req.setPassword("SecurePass!124");
        ResponseEntity<ApiResponse<Map<String, Object>>> step2Res = emailController.createEmail(step2Req, "Bearer " + tempToken);
        assertTrue(step2Res.getStatusCode().is2xxSuccessful());
        assertTrue(step2Res.getBody().isSuccess());
        assertEquals("dilliprasath124@bnxmail.com", step2Res.getBody().getData().get("email"));
        assertEquals(1, mailAccountsById.size(), "Step 2 must not duplicate the provisioned MailAccount");
    }

    @Test
    @DisplayName("Failed mailbox provisioning during registration rolls back partial User instead of leaving unprovisioned user")
    void testFailedProvisioningRollsBackPartialUser() {
        // Point basePath to an invalid file so directory creation fails cleanly
        Path blockingFile = tempMailRoot.resolve("not-a-directory");
        assertDoesNotThrow(() -> Files.writeString(blockingFile, "lock"));
        ReflectionTestUtils.setField(mailboxService, "basePath", blockingFile.toAbsolutePath().toString());

        RegisterRequest req = new RegisterRequest();
        req.setMode("PERSONAL");
        req.setUsername("brokenuser999");
        req.setPassword("BrokenPass!99");
        req.setFirstName("Broken");
        req.setLastName("User");
        req.setDob(LocalDate.of(1996, 2, 2));

        assertThrows(MailException.class, () -> authController.register(req));
        assertTrue(usersById.isEmpty(), "Partial User must not remain persisted when provisioning fails");
        assertTrue(mailAccountsById.isEmpty(), "No MailAccount should exist after failed provisioning");
    }

    @Test
    @DisplayName("Handles long (>30 char) usernames cleanly during registration provisioning")
    void testLongUsernameProvisioningSucceeds() {
        String longUsername = "verylongenterpriseusername1234567890";
        RegisterRequest req = new RegisterRequest();
        req.setMode("PERSONAL");
        req.setUsername(longUsername);
        req.setPassword("LongPass!123");
        req.setFirstName("Long");
        req.setLastName("Handle");
        req.setDob(LocalDate.of(1994, 4, 4));

        ResponseEntity<ApiResponse<Map<String, Object>>> regRes = authController.register(req);
        assertTrue(regRes.getStatusCode().is2xxSuccessful());

        MailAccount box = mailAccountRepository.findByEmail(longUsername + "@bnxmail.com").orElse(null);
        assertNotNull(box);
        assertEquals(longUsername, box.getEmailName());
        assertTrue(Boolean.TRUE.equals(box.getActive()));
    }

    @Test
    @DisplayName("Idempotent reconciliation repairs unprovisioned & misconfigured active users while preserving working/legacy accounts")
    void testIdempotentReconciliationRepairsMissingAndBrokenAccountsOnly() throws Exception {
        Domain bnxDomain = new Domain();
        bnxDomain.setId(domainIdSeq.getAndIncrement()); // 2L
        bnxDomain.setDomain("bnxmail.com");
        bnxDomain.setActive(true);
        domainsById.put(bnxDomain.getId(), bnxDomain);

        // 1. Healthy old account with existing Maildir & historical message + legacy domain
        Path legacyCur = tempMailRoot.resolve("btctech.shop").resolve("oldworking").resolve("Maildir").resolve("cur");
        Files.createDirectories(legacyCur);
        Path historicalMsg = legacyCur.resolve("1700000000.M1.mail");
        Files.writeString(historicalMsg, "Subject: Old mail\r\n\r\nKeep intact");

        User oldUser = new User();
        oldUser.setId(userIdSeq.getAndIncrement());
        oldUser.setUsername("oldworking");
        oldUser.setEmail("oldworking@btctech.shop");
        oldUser.setPassword("$2a$10$oldhash");
        oldUser.setActive(true);
        oldUser.setWelcomeEmailSent(true);
        usersById.put(oldUser.getId(), oldUser);

        MailAccount oldBox = new MailAccount();
        oldBox.setId(mailIdSeq.getAndIncrement());
        oldBox.setUserId(oldUser.getId());
        oldBox.setDomainId(1L); // btctech.shop
        oldBox.setEmailName("oldworking");
        oldBox.setEmail("oldworking@btctech.shop");
        oldBox.setMaildirPath(tempMailRoot.resolve("btctech.shop").resolve("oldworking").toAbsolutePath().toString());
        oldBox.setPassword("{BLF-CRYPT}$2a$10$oldhash");
        oldBox.setIsPrimary(true);
        oldBox.setActive(true);
        mailAccountsById.put(oldBox.getId(), oldBox);

        // 2. Affected recently registered user: exists in users, NO MailAccount row at all
        User affectedUser = new User();
        affectedUser.setId(userIdSeq.getAndIncrement());
        affectedUser.setUsername("dilliprasath124");
        affectedUser.setEmail("dilliprasath124@bnxmail.com");
        affectedUser.setPassword("$2a$10$affectedhash");
        affectedUser.setActive(true);
        affectedUser.setAccountType(AccountType.PUBLIC);
        usersById.put(affectedUser.getId(), affectedUser);

        // 3. Partially broken mailbox: wrong domainId (1L btctech.shop instead of 2L bnxmail.com) & active=false
        User misconfiguredUser = new User();
        misconfiguredUser.setId(userIdSeq.getAndIncrement());
        misconfiguredUser.setUsername("mislinked99");
        misconfiguredUser.setEmail("mislinked99@bnxmail.com");
        misconfiguredUser.setPassword("$2a$10$mishash");
        misconfiguredUser.setActive(true);
        misconfiguredUser.setAccountType(AccountType.PUBLIC);
        usersById.put(misconfiguredUser.getId(), misconfiguredUser);

        MailAccount brokenBox = new MailAccount();
        brokenBox.setId(mailIdSeq.getAndIncrement());
        brokenBox.setUserId(misconfiguredUser.getId());
        brokenBox.setDomainId(1L); // wrong domain (btctech.shop)
        brokenBox.setEmailName("mislinked99");
        brokenBox.setEmail("mislinked99@bnxmail.com");
        brokenBox.setActive(false);
        brokenBox.setIsPrimary(null);
        brokenBox.setPassword(null);
        mailAccountsById.put(brokenBox.getId(), brokenBox);

        // 4. Suspended/inactive user: MUST be skipped
        User inactiveUser = new User();
        inactiveUser.setId(userIdSeq.getAndIncrement());
        inactiveUser.setUsername("suspended123");
        inactiveUser.setEmail("suspended123@bnxmail.com");
        inactiveUser.setPassword("$2a$10$susp");
        inactiveUser.setActive(false);
        usersById.put(inactiveUser.getId(), inactiveUser);

        // Run startup reconciler once
        MailboxProvisioningReconciler reconciler = new MailboxProvisioningReconciler(mailboxService);
        reconciler.run(new DefaultApplicationArguments());

        // Verify affected user now has active provisioned MailAccount & Maildir
        MailAccount repairedNew = mailAccountRepository.findByEmail("dilliprasath124@bnxmail.com").orElse(null);
        assertNotNull(repairedNew);
        assertEquals(affectedUser.getId(), repairedNew.getUserId());
        assertEquals(bnxDomain.getId(), repairedNew.getDomainId());
        assertTrue(Boolean.TRUE.equals(repairedNew.getActive()));
        assertTrue(Boolean.TRUE.equals(repairedNew.getIsPrimary()));
        assertEquals("{BLF-CRYPT}$2a$10$affectedhash", repairedNew.getPassword());
        assertTrue(Files.isDirectory(tempMailRoot.resolve("bnxmail.com").resolve("dilliprasath124").resolve("Maildir").resolve("new")));

        // Verify misconfigured user was repaired to active & correct bnxmail.com domainId
        assertEquals(bnxDomain.getId(), brokenBox.getDomainId());
        assertTrue(Boolean.TRUE.equals(brokenBox.getActive()));
        assertTrue(Boolean.TRUE.equals(brokenBox.getIsPrimary()));
        assertEquals("{BLF-CRYPT}$2a$10$mishash", brokenBox.getPassword());

        // Verify old account & historical message remained untouched
        assertEquals("oldworking@btctech.shop", oldBox.getEmail());
        assertEquals(1L, oldBox.getDomainId());
        assertTrue(Files.exists(historicalMsg));
        assertEquals("oldworking@btctech.shop", oldUser.getEmail());

        // Verify inactive user was skipped
        assertTrue(mailAccountRepository.findByEmail("suspended123@bnxmail.com").isEmpty());

        // Re-running reconciliation is completely idempotent (no duplicates, no changes)
        int countAfterFirstRun = mailAccountsById.size();
        MailboxService.ReconciliationResult secondRun = mailboxService.reconcileUnprovisionedAccounts();
        assertEquals(countAfterFirstRun, mailAccountsById.size());
        assertEquals(0, secondRun.provisionedCount());
        assertEquals(0, secondRun.repairedCount());
        assertEquals(3, secondRun.alreadyHealthyCount());
        assertEquals(1, secondRun.skippedInactiveCount());
        assertTrue(secondRun.failedAccounts().isEmpty());
    }

    @Test
    @DisplayName("BusinessService.acceptInvite provisions MailAccount for invited team user")
    void testAcceptInviteProvisionsMailbox() {
        OrganizationInviteRepository inviteRepo = mock(OrganizationInviteRepository.class);
        BusinessService businessService = new BusinessService(
                organizationRepository, inviteRepo, userRepository, passwordEncoder);
        ReflectionTestUtils.setField(businessService, "mailboxService", mailboxService);

        Organization org = new Organization();
        org.setId(orgIdSeq.getAndIncrement());
        org.setName("Acme Corp");
        org.setDomain("acme.bnxmail.com");
        orgsById.put(org.getId(), org);

        OrganizationInvite invite = new OrganizationInvite();
        invite.setInviteToken("tok-123");
        invite.setEmail("member123@acme.bnxmail.com");
        invite.setOrganization(org);
        invite.setRole("USER");
        invite.setAccepted(false);
        invite.setExpiresAt(LocalDateTime.now().plusDays(1));
        when(inviteRepo.findByInviteToken("tok-123")).thenReturn(Optional.of(invite));

        AcceptInviteRequest req = new AcceptInviteRequest();
        req.setInviteToken("tok-123");
        req.setUsername("member123");
        req.setPassword("MemberPass!1");

        Map<String, Object> result = businessService.acceptInvite(req);
        assertNotNull(result.get("userId"));

        MailAccount box = mailAccountRepository.findByEmail("member123@acme.bnxmail.com").orElse(null);
        assertNotNull(box);
        assertTrue(Boolean.TRUE.equals(box.getActive()));
        Domain dom = domainRepository.findByDomain("acme.bnxmail.com").orElse(null);
        assertNotNull(dom);
        assertEquals(dom.getId(), box.getDomainId());
    }

    private UserRepository createUserRepositoryProxy() {
        return (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "save" -> {
                        User u = (User) args[0];
                        if (u.getId() == null) u.setId(userIdSeq.getAndIncrement());
                        usersById.put(u.getId(), u);
                        yield u;
                    }
                    case "delete" -> {
                        User u = (User) args[0];
                        if (u != null && u.getId() != null) usersById.remove(u.getId());
                        yield null;
                    }
                    case "findAll" -> new ArrayList<>(usersById.values());
                    case "findById" -> Optional.ofNullable(usersById.get(args[0]));
                    case "findByUsername" -> usersById.values().stream()
                            .filter(u -> args[0] != null && args[0].equals(u.getUsername())).findFirst();
                    case "findByUsernameIgnoreCase" -> usersById.values().stream()
                            .filter(u -> args[0] != null && u.getUsername() != null && ((String) args[0]).equalsIgnoreCase(u.getUsername())).findFirst();
                    case "existsByUsername" -> usersById.values().stream()
                            .anyMatch(u -> args[0] != null && args[0].equals(u.getUsername()));
                    case "findByEmail" -> usersById.values().stream()
                            .filter(u -> args[0] != null && args[0].equals(u.getEmail())).findFirst();
                    case "findFirstByEmailIgnoreCase" -> usersById.values().stream()
                            .filter(u -> args[0] != null && u.getEmail() != null && ((String) args[0]).equalsIgnoreCase(u.getEmail())).findFirst();
                    case "findAllByMailAccountEmailIgnoreCase" -> List.of();
                    default -> throw new UnsupportedOperationException("UserRepository." + method.getName());
                });
    }

    private MailAccountRepository createMailAccountRepositoryProxy() {
        return (MailAccountRepository) Proxy.newProxyInstance(
                MailAccountRepository.class.getClassLoader(),
                new Class<?>[]{MailAccountRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "save" -> {
                        MailAccount ma = (MailAccount) args[0];
                        if (ma.getId() == null) ma.setId(mailIdSeq.getAndIncrement());
                        mailAccountsById.put(ma.getId(), ma);
                        yield ma;
                    }
                    case "findAll" -> new ArrayList<>(mailAccountsById.values());
                    case "findById" -> Optional.ofNullable(mailAccountsById.get(args[0]));
                    case "findByUserId" -> mailAccountsById.values().stream()
                            .filter(m -> args[0] != null && args[0].equals(m.getUserId())).toList();
                    case "findByEmail" -> mailAccountsById.values().stream()
                            .filter(m -> args[0] != null && args[0].equals(m.getEmail())).findFirst();
                    case "existsByEmail" -> mailAccountsById.values().stream()
                            .anyMatch(m -> args[0] != null && args[0].equals(m.getEmail()));
                    case "findAllByEmailIgnoreCase" -> mailAccountsById.values().stream()
                            .filter(m -> args[0] != null && m.getEmail() != null && ((String) args[0]).equalsIgnoreCase(m.getEmail())).toList();
                    case "findByUserIdAndIsPrimary" -> mailAccountsById.values().stream()
                            .filter(m -> Objects.equals(args[0], m.getUserId()) && Objects.equals(args[1], m.getIsPrimary()))
                            .findFirst();
                    default -> throw new UnsupportedOperationException("MailAccountRepository." + method.getName());
                });
    }

    private DomainRepository createDomainRepositoryProxy() {
        return (DomainRepository) Proxy.newProxyInstance(
                DomainRepository.class.getClassLoader(),
                new Class<?>[]{DomainRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "save" -> {
                        Domain d = (Domain) args[0];
                        if (d.getId() == null) d.setId(domainIdSeq.getAndIncrement());
                        domainsById.put(d.getId(), d);
                        yield d;
                    }
                    case "findByDomain" -> domainsById.values().stream()
                            .filter(d -> args[0] != null && ((String) args[0]).equalsIgnoreCase(d.getDomain()))
                            .findFirst();
                    case "findAll" -> new ArrayList<>(domainsById.values());
                    default -> throw new UnsupportedOperationException("DomainRepository." + method.getName());
                });
    }

    private OrganizationRepository createOrganizationRepositoryProxy() {
        return (OrganizationRepository) Proxy.newProxyInstance(
                OrganizationRepository.class.getClassLoader(),
                new Class<?>[]{OrganizationRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "save" -> {
                        Organization org = (Organization) args[0];
                        if (org.getId() == null) org.setId(orgIdSeq.getAndIncrement());
                        orgsById.put(org.getId(), org);
                        yield org;
                    }
                    case "findByDomain" -> orgsById.values().stream()
                            .filter(o -> args[0] != null && ((String) args[0]).equalsIgnoreCase(o.getDomain()))
                            .findFirst();
                    case "existsByDomain" -> orgsById.values().stream()
                            .anyMatch(o -> args[0] != null && ((String) args[0]).equalsIgnoreCase(o.getDomain()));
                    default -> throw new UnsupportedOperationException("OrganizationRepository." + method.getName());
                });
    }
}
