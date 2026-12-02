package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.CreateEmailRequest;
import com.btctech.mailapp.dto.RegisterRequest;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.Domain;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.Organization;
import com.btctech.mailapp.entity.RefreshToken;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.GlobalExceptionHandler;
import com.btctech.mailapp.repository.ActivityLogRepository;
import com.btctech.mailapp.repository.AppealRepository;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.DomainRepository;
import com.btctech.mailapp.repository.ExternalAppSessionRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.OrganizationRepository;
import com.btctech.mailapp.repository.PasswordResetTokenRepository;
import com.btctech.mailapp.repository.RefreshTokenRepository;
import com.btctech.mailapp.repository.SystemSettingRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.UserSettingsRepository;
import com.btctech.mailapp.service.AuthService;
import com.btctech.mailapp.service.MailboxService;
import com.btctech.mailapp.service.OrganizationService;
import com.btctech.mailapp.service.SessionService;
import com.btctech.mailapp.service.TwoFactorService;
import com.btctech.mailapp.service.UserService;
import com.btctech.mailapp.service.WelcomeEmailService;
import com.btctech.mailapp.strategy.BusinessRegistrationStrategy;
import com.btctech.mailapp.strategy.PersonalRegistrationStrategy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthenticationLoginFlowTest {

    @TempDir
    Path tempMailRoot;

    private MockMvc mockMvc;
    private ObjectMapper objectMapper;
    private PasswordEncoder passwordEncoder;
    private JwtUtil jwtUtil;
    private UserService userService;
    private MailboxService mailboxService;
    private AuthService authService;
    private com.btctech.mailapp.service.MailReceiveService mailReceiveService;

    private final Map<Long, User> usersById = new ConcurrentHashMap<>();
    private final Map<Long, MailAccount> mailAccountsById = new ConcurrentHashMap<>();
    private final Map<String, Organization> organizationsByDomain = new ConcurrentHashMap<>();
    private final Map<String, RefreshToken> refreshTokens = new ConcurrentHashMap<>();
    private final Map<Long, String> activeSessionPasswords = new ConcurrentHashMap<>();
    private final Map<String, String> tokenSessionPasswords = new ConcurrentHashMap<>();
    private final AtomicLong userIdSeq = new AtomicLong(100L);
    private final AtomicLong mailAccountIdSeq = new AtomicLong(1000L);
    private final AtomicLong orgIdSeq = new AtomicLong(10L);
    private final AtomicLong tokenIdSeq = new AtomicLong(1L);

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        passwordEncoder = new BCryptPasswordEncoder();
        jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "bnxmailSuperSecretKey2026ForTestingJwtGenerationWithHS256Algorithm");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);

        UserRepository userRepo = createUserRepositoryProxy();
        MailAccountRepository mailAccountRepo = createMailAccountRepositoryProxy();
        RefreshTokenRepository refreshTokenRepo = createRefreshTokenRepositoryProxy();

        DomainRepository domainRepo = mock(DomainRepository.class);
        Domain defaultDomain = new Domain();
        defaultDomain.setId(1L);
        defaultDomain.setDomain("bnxmail.com");
        when(domainRepo.findByDomain("bnxmail.com")).thenReturn(Optional.of(defaultDomain));

        SessionService sessionService = mock(SessionService.class);
        when(sessionService.encrypt(anyString())).thenAnswer(inv -> "ENC:" + inv.getArgument(0));
        when(sessionService.decrypt(anyString())).thenAnswer(inv -> {
            String raw = inv.getArgument(0);
            return raw != null && raw.startsWith("ENC:") ? raw.substring(4) : raw;
        });
        when(sessionService.getPasswordByUserId(anyLong())).thenAnswer(inv -> activeSessionPasswords.get((Long) inv.getArgument(0)));
        when(sessionService.getPasswordFromSession(anyString())).thenAnswer(inv -> tokenSessionPasswords.get((String) inv.getArgument(0)));
        org.mockito.Mockito.doAnswer(inv -> {
            activeSessionPasswords.put((Long) inv.getArgument(0), (String) inv.getArgument(2));
            tokenSessionPasswords.put((String) inv.getArgument(3), (String) inv.getArgument(2));
            return null;
        }).when(sessionService).createSession(anyLong(), anyLong(), anyString(), anyString());

        WelcomeEmailService welcomeEmailService = mock(WelcomeEmailService.class);
        JavaMailSender mailSender = mock(JavaMailSender.class);

        mailboxService = new MailboxService(
                mailAccountRepo, domainRepo, userRepo, passwordEncoder, sessionService, mailSender, welcomeEmailService);
        ReflectionTestUtils.setField(mailboxService, "mailDomain", "bnxmail.com");
        ReflectionTestUtils.setField(mailboxService, "basePath", tempMailRoot.toAbsolutePath().toString());

        BusinessProfileRepository businessProfileRepo = mock(BusinessProfileRepository.class);
        OrganizationRepository orgRepo = createOrganizationRepositoryProxy();
        OrganizationService orgService = new OrganizationService(orgRepo);

        PersonalRegistrationStrategy personalStrategy = new PersonalRegistrationStrategy(userRepo, passwordEncoder);
        BusinessRegistrationStrategy businessStrategy = new BusinessRegistrationStrategy(
                userRepo, orgService, businessProfileRepo, passwordEncoder);
        userService = new UserService(
                userRepo,
                passwordEncoder,
                mailAccountRepo,
                mock(UserSettingsRepository.class),
                mock(ActivityLogRepository.class),
                List.of(personalStrategy, businessStrategy),
                sessionService
        );

        SystemSettingRepository settingRepo = mock(SystemSettingRepository.class);
        when(settingRepo.findById(anyString())).thenReturn(Optional.empty());

        authService = new AuthService(
                refreshTokenRepo,
                mock(AppealRepository.class),
                jwtUtil,
                mailboxService,
                sessionService,
                userService,
                userRepo,
                mailAccountRepo,
                mock(PasswordResetTokenRepository.class),
                mailSender,
                mock(BusinessProfileRepository.class),
                mock(ExternalAppSessionRepository.class),
                mock(SimpMessagingTemplate.class)
        );

        AuthController authController = new AuthController(
                userService,
                mailboxService,
                jwtUtil,
                sessionService,
                authService,
                mock(TwoFactorService.class),
                settingRepo,
                mock(BusinessProfileRepository.class),
                userRepo
        );

        EmailManagementController emailController = new EmailManagementController(
                mailboxService,
                userService,
                sessionService,
                jwtUtil
        );

        mailReceiveService = mock(com.btctech.mailapp.service.MailReceiveService.class);
        MailReceiveController mailReceiveController = new MailReceiveController(
                mailReceiveService,
                sessionService,
                mock(com.btctech.mailapp.service.RecipientSuggestionService.class),
                mailboxService
        );

        mockMvc = MockMvcBuilders.standaloneSetup(authController, emailController, mailReceiveController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("Full HTTP login, refresh, and mailbox isolation flow works for existing and newly registered users")
    void testEndToEndLoginRefreshAndIsolation() throws Exception {
        // 1. Seed an existing account using Dovecot {BLF-CRYPT}-prefixed hash
        User existing = new User();
        existing.setUsername("existing.alpha");
        existing.setEmail("existing.alpha@bnxmail.com");
        existing.setPassword("{BLF-CRYPT}" + passwordEncoder.encode("AlphaSecret1!"));
        existing.setAccountType(AccountType.PUBLIC);
        existing.setActive(true);
        existing.setTwoFactorEnabled(false);
        existing.setWelcomeEmailSent(true);
        User savedExisting = saveUser(existing);

        CreateEmailRequest existingBoxReq = new CreateEmailRequest();
        existingBoxReq.setEmailName("existing.alpha");
        existingBoxReq.setIsPrimary(true);
        mailboxService.createCustomEmail(savedExisting, existingBoxReq, "AlphaSecret1!", "bnxmail.com");

        // 2. Register a brand-new personal account and provision its mailbox
        RegisterRequest registerReq = new RegisterRequest();
        registerReq.setUsername("newuser.beta");
        registerReq.setPassword("BetaSecret2!");
        registerReq.setMode("PERSONAL");
        registerReq.setFirstName("New");
        registerReq.setLastName("Beta");
        registerReq.setDob(LocalDate.of(1995, 5, 10));
        registerReq.setPhoneNumber("+15551234567");
        User registeredNew = userService.createUser(registerReq);

        CreateEmailRequest newBoxReq = new CreateEmailRequest();
        newBoxReq.setEmailName("newuser.beta");
        newBoxReq.setIsPrimary(true);
        mailboxService.createCustomEmail(registeredNew, newBoxReq, "BetaSecret2!", "bnxmail.com");

        // 3. Wrong password & unknown account MUST return 400 Invalid credentials
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "newuser.beta@bnxmail.com",
                                "password", "WrongPassword!"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value("Invalid credentials"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "nobody@bnxmail.com",
                                "password", "BetaSecret2!"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value("Invalid credentials"));

        // 4. Existing user logs in (even with leading/trailing spaces & mixed case)
        MvcResult existingLoginResult = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "  Existing.Alpha@BnxMail.com ",
                                "password", "AlphaSecret1!"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andReturn();

        JsonNode existingData = objectMapper.readTree(existingLoginResult.getResponse().getContentAsString()).get("data");
        assertEquals(savedExisting.getId(), existingData.get("userId").asLong());
        assertEquals("existing.alpha@bnxmail.com", existingData.get("email").asText());
        String existingAccess = existingData.get("accessToken").asText();
        String existingRefresh = existingData.get("refreshToken").asText();
        assertEquals(savedExisting.getId(), jwtUtil.extractUserId(existingAccess));
        assertEquals("existing.alpha@bnxmail.com", jwtUtil.extractEmail(existingAccess));

        // 5. Newly registered user logs in with full email and then bare username
        MvcResult newLoginResult = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "newuser.beta@bnxmail.com",
                                "password", "BetaSecret2!"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andReturn();

        JsonNode newData = objectMapper.readTree(newLoginResult.getResponse().getContentAsString()).get("data");
        assertEquals(registeredNew.getId(), newData.get("userId").asLong());
        assertEquals("newuser.beta@bnxmail.com", newData.get("email").asText());
        String newAccess = newData.get("accessToken").asText();
        String newRefresh = newData.get("refreshToken").asText();
        assertEquals(registeredNew.getId(), jwtUtil.extractUserId(newAccess));
        assertEquals("newuser.beta@bnxmail.com", jwtUtil.extractEmail(newAccess));
        assertNotEquals(existingRefresh, newRefresh);

        // Bare username login also succeeds and resolves to the exact same account
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "newuser.beta",
                                "password", "BetaSecret2!"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(registeredNew.getId()))
                .andExpect(jsonPath("$.data.email").value("newuser.beta@bnxmail.com"));

        // 6. Token refresh keeps each account strictly isolated and resolves exact mailboxes
        MvcResult refreshedExistingRes = mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", existingRefresh))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(savedExisting.getId()))
                .andExpect(jsonPath("$.data.email").value("existing.alpha@bnxmail.com"))
                .andReturn();
        String refreshedExistingAccess = objectMapper.readTree(refreshedExistingRes.getResponse().getContentAsString())
                .get("data").get("accessToken").asText();
        assertEquals(savedExisting.getId(), jwtUtil.extractUserId(refreshedExistingAccess));
        assertEquals("existing.alpha@bnxmail.com", jwtUtil.extractEmail(refreshedExistingAccess));

        MvcResult refreshedNewRes = mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", newRefresh))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(registeredNew.getId()))
                .andExpect(jsonPath("$.data.email").value("newuser.beta@bnxmail.com"))
                .andReturn();
        String refreshedNewAccess = objectMapper.readTree(refreshedNewRes.getResponse().getContentAsString())
                .get("data").get("accessToken").asText();
        assertEquals(registeredNew.getId(), jwtUtil.extractUserId(refreshedNewAccess));
        assertEquals("newuser.beta@bnxmail.com", jwtUtil.extractEmail(refreshedNewAccess));

        // 7. Claims validation rejects cross-account identity mixing
        assertEquals(savedExisting.getId(),
                userService.resolveUserFromClaims(savedExisting.getId(), jwtUtil.extractEmail(refreshedExistingAccess)).getId());
        assertEquals(registeredNew.getId(),
                userService.resolveUserFromClaims(registeredNew.getId(), jwtUtil.extractEmail(refreshedNewAccess)).getId());
        assertThrows(com.btctech.mailapp.exception.MailException.class,
                () -> userService.resolveUserFromClaims(registeredNew.getId(), "existing.alpha@bnxmail.com"));
        assertEquals("existing.alpha@bnxmail.com", mailboxService.resolveMailboxEmail("existing.alpha@bnxmail.com"));
        assertEquals("newuser.beta@bnxmail.com", mailboxService.resolveMailboxEmail("newuser.beta@bnxmail.com"));
    }

    @Test
    @DisplayName("HTTP register -> createEmail -> logout -> login -> Inbox/Sent retrieval and mislinked/missing mailbox recovery")
    void testRegistrationEndToEndWithMailboxAndRecovery() throws Exception {
        // Seed existing User A with a primary mailbox
        User existingA = new User();
        existingA.setUsername("existingone123");
        existingA.setEmail("existingone123@bnxmail.com");
        existingA.setPassword(passwordEncoder.encode("ExistingPass1!"));
        existingA.setAccountType(AccountType.PUBLIC);
        existingA.setActive(true);
        existingA.setTwoFactorEnabled(false);
        existingA.setWelcomeEmailSent(true);
        User savedExistingA = saveUser(existingA);

        CreateEmailRequest boxAReq = new CreateEmailRequest();
        boxAReq.setEmailName("existingone123");
        boxAReq.setIsPrimary(true);
        mailboxService.createCustomEmail(savedExistingA, boxAReq, "ExistingPass1!", "bnxmail.com");

        // 1. Register brand-new account via HTTP POST /api/auth/register (mixed-case + spacing normalized)
        MvcResult regRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "mode", "PERSONAL",
                                "username", "  FreshUser123  ",
                                "password", "FreshPass!99",
                                "firstName", "Fresh",
                                "lastName", "Tester",
                                "dob", "1996-03-14",
                                "phoneNumber", "+15550001111"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.username").value("freshuser123"))
                .andReturn();

        JsonNode regData = objectMapper.readTree(regRes.getResponse().getContentAsString()).get("data");
        long freshUserId = regData.get("userId").asLong();
        String tempToken = regData.get("tempToken").asText();
        assertNotNull(tempToken);

        // 2. Provision mailbox via HTTP POST /api/emails/create using tempToken
        mockMvc.perform(post("/api/emails/create")
                        .header("Authorization", "Bearer " + tempToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "emailName", "FreshUser123",
                                "password", "FreshPass!99"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.email").value("freshuser123@bnxmail.com"));

        // 3. Log in with the newly registered account & password -> succeeds immediately
        MvcResult freshLoginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "freshuser123@bnxmail.com",
                                "password", "FreshPass!99"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.userId").value(freshUserId))
                .andExpect(jsonPath("$.data.email").value("freshuser123@bnxmail.com"))
                .andReturn();

        JsonNode freshLoginData = objectMapper.readTree(freshLoginRes.getResponse().getContentAsString()).get("data");
        String freshAccess = freshLoginData.get("accessToken").asText();
        String freshRefresh = freshLoginData.get("refreshToken").asText();

        // Logout then re-login
        mockMvc.perform(post("/api/auth/logout")
                        .header("Authorization", "Bearer " + freshAccess)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", freshRefresh))))
                .andExpect(status().isOk());

        MvcResult reloginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "freshuser123@bnxmail.com",
                                "password", "FreshPass!99"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(freshUserId))
                .andReturn();
        String reloginAccess = objectMapper.readTree(reloginRes.getResponse().getContentAsString())
                .get("data").get("accessToken").asText();

        // 4. Verify Inbox & Sent retrieval for newly registered account uses only its own mailbox
        when(mailReceiveService.getInbox("freshuser123@bnxmail.com", "FreshPass!99", 1, 20))
                .thenReturn(com.btctech.mailapp.dto.FolderResult.builder()
                        .totalCount(1).unreadCount(1).emails(List.of()).build());
        when(mailReceiveService.getSent("freshuser123@bnxmail.com", "FreshPass!99", 1, 20))
                .thenReturn(com.btctech.mailapp.dto.FolderResult.builder()
                        .totalCount(0).unreadCount(0).emails(List.of()).build());

        org.springframework.security.core.Authentication freshAuth =
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        "freshuser123@bnxmail.com", null, List.of());

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/mail/inbox?page=1&limit=20")
                        .header("Authorization", "Bearer " + reloginAccess)
                        .principal(freshAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("freshuser123@bnxmail.com"))
                .andExpect(jsonPath("$.data.totalCount").value(1));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/mail/sent?page=1&limit=20")
                        .header("Authorization", "Bearer " + reloginAccess)
                        .principal(freshAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("freshuser123@bnxmail.com"));

        // 5. Recovery Scenario A: Previously inaccessible new User B whose MailAccount was mislinked to User A
        User stuckUserB = new User();
        stuckUserB.setUsername("stucknew999");
        stuckUserB.setEmail("stucknew999@bnxmail.com");
        stuckUserB.setPassword(passwordEncoder.encode("StuckPass!22"));
        stuckUserB.setAccountType(AccountType.PUBLIC);
        stuckUserB.setActive(true);
        stuckUserB.setTwoFactorEnabled(false);
        User savedStuckB = saveUser(stuckUserB);

        // Simulate earlier FE tempToken overwrite bug: MailAccount created under savedExistingA instead of savedStuckB
        MailAccount mislinkedBox = new MailAccount();
        mislinkedBox.setId(mailAccountIdSeq.getAndIncrement());
        mislinkedBox.setUserId(savedExistingA.getId());
        mislinkedBox.setDomainId(1L);
        mislinkedBox.setEmailName("stucknew999");
        mislinkedBox.setEmail("stucknew999@bnxmail.com");
        mislinkedBox.setMaildirPath(tempMailRoot.toAbsolutePath() + "/bnxmail.com/stucknew999");
        mislinkedBox.setPassword("{BLF-CRYPT}" + passwordEncoder.encode("ExistingPass1!"));
        mislinkedBox.setIsPrimary(false);
        mislinkedBox.setActive(true);
        mailAccountsById.put(mislinkedBox.getId(), mislinkedBox);

        // Wrong password for stucknew999 must still fail 400 Invalid credentials
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "stucknew999@bnxmail.com",
                                "password", "ExistingPass1!"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid credentials"));

        // Correct password for stucknew999 succeeds and safely recovers MailAccount ownership to User B
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "stucknew999@bnxmail.com",
                                "password", "StuckPass!22"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(savedStuckB.getId()))
                .andExpect(jsonPath("$.data.email").value("stucknew999@bnxmail.com"));
        assertEquals(savedStuckB.getId(), mislinkedBox.getUserId());

        // Existing User A still logs in cleanly with its own credentials
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "existingone123@bnxmail.com",
                                "password", "ExistingPass1!"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(savedExistingA.getId()));

        // 6. Recovery Scenario B: Registered User C missing a MailAccount auto-provisions on login
        User missingBoxUserC = new User();
        missingBoxUserC.setUsername("missingbox123");
        missingBoxUserC.setEmail("missingbox123@bnxmail.com");
        missingBoxUserC.setPassword(passwordEncoder.encode("MissingPass!33"));
        missingBoxUserC.setAccountType(AccountType.PUBLIC);
        missingBoxUserC.setActive(true);
        missingBoxUserC.setTwoFactorEnabled(false);
        User savedC = saveUser(missingBoxUserC);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "missingbox123@bnxmail.com",
                                "password", "MissingPass!33"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(savedC.getId()))
                .andExpect(jsonPath("$.data.mailboxes[0].email").value("missingbox123@bnxmail.com"));
        assertEquals("freshuser123@bnxmail.com", mailboxService.resolveMailboxEmail("freshuser123@bnxmail.com"));
        assertNotNull(freshAccess);
    }

    @Test
    @DisplayName("Business custom-domain registration, auto-provision login, logout, re-login, and account switching preserve isolation")
    void testBusinessDomainRegistrationLogoutReloginAndAccountSwitching() throws Exception {
        // 1. Register existing personal user A with mailbox
        MvcResult regPersonalRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "mode", "PERSONAL",
                                "username", "acctowner123",
                                "password", "OwnerPass1!",
                                "firstName", "Owner",
                                "lastName", "One",
                                "dob", "1993-06-15"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String personalTempToken = objectMapper.readTree(regPersonalRes.getResponse().getContentAsString())
                .get("data").get("tempToken").asText();

        CreateEmailRequest createPersonalMail = new CreateEmailRequest();
        createPersonalMail.setEmailName("acctowner123");
        createPersonalMail.setPassword("OwnerPass1!");
        mockMvc.perform(post("/api/emails/create")
                        .header("Authorization", "Bearer " + personalTempToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createPersonalMail)))
                .andExpect(status().isOk());

        // 2. Register business user B with mixed-case / whitespace custom domain (simulating /verify-domain skip of createEmail)
        RegisterRequest bizReq = new RegisterRequest();
        bizReq.setMode("BUSINESS");
        bizReq.setUsername("bizfounder123");
        bizReq.setPassword("BizFounder!99");
        bizReq.setBusinessName("Custom Biz Corp");
        bizReq.setOwnerFirstName("Biz");
        bizReq.setOwnerLastName("Founder");
        bizReq.setDomain("  CustomBiz.COM  ");

        MvcResult regBizRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(bizReq)))
                .andExpect(status().isOk())
                .andReturn();
        long bizUserId = objectMapper.readTree(regBizRes.getResponse().getContentAsString())
                .get("data").get("userId").asLong();

        // 3. Wrong password must still fail with 400 Invalid credentials
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "bizfounder123@custombiz.com",
                                "password", "WrongBizPass!"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid credentials"));

        // 4. Correct login auto-provisions custombiz.com MailAccount and opens original account mailbox
        MvcResult bizLoginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "BizFounder123@CUSTOMBIZ.com",
                                "password", "BizFounder!99"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(bizUserId))
                .andExpect(jsonPath("$.data.email").value("bizfounder123@custombiz.com"))
                .andExpect(jsonPath("$.data.mailboxes[0].email").value("bizfounder123@custombiz.com"))
                .andReturn();

        JsonNode bizData = objectMapper.readTree(bizLoginRes.getResponse().getContentAsString()).get("data");
        String bizAccess = bizData.get("accessToken").asText();
        String bizRefresh = bizData.get("refreshToken").asText();

        // Verify Inbox, Sent, and Drafts access for business user B
        when(mailReceiveService.getInbox("bizfounder123@custombiz.com", "BizFounder!99", 1, 20))
                .thenReturn(com.btctech.mailapp.dto.FolderResult.builder().totalCount(3).unreadCount(1).emails(List.of()).build());
        when(mailReceiveService.getSent("bizfounder123@custombiz.com", "BizFounder!99", 1, 20))
                .thenReturn(com.btctech.mailapp.dto.FolderResult.builder().totalCount(4).unreadCount(0).emails(List.of()).build());
        when(mailReceiveService.getDrafts("bizfounder123@custombiz.com", "BizFounder!99", 1, 20))
                .thenReturn(com.btctech.mailapp.dto.FolderResult.builder().totalCount(2).unreadCount(0).emails(List.of()).build());

        org.springframework.security.core.Authentication bizAuth =
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        "bizfounder123@custombiz.com", null, List.of());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/mail/inbox?page=1&limit=20")
                        .header("Authorization", "Bearer " + bizAccess)
                        .principal(bizAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("bizfounder123@custombiz.com"))
                .andExpect(jsonPath("$.data.totalCount").value(3));
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/mail/sent?page=1&limit=20")
                        .header("Authorization", "Bearer " + bizAccess)
                        .principal(bizAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(4));
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/mail/draft?page=1&limit=20")
                        .header("Authorization", "Bearer " + bizAccess)
                        .principal(bizAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(2));

        // 5. Logout, switch to User A, and re-login as User B cleanly
        mockMvc.perform(post("/api/auth/logout")
                        .header("Authorization", "Bearer " + bizAccess)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", bizRefresh))))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "acctowner123@bnxmail.com",
                                "password", "OwnerPass1!"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("acctowner123@bnxmail.com"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "bizfounder123@custombiz.com",
                                "password", "BizFounder!99"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(bizUserId))
                .andExpect(jsonPath("$.data.email").value("bizfounder123@custombiz.com"));
    }

    private User saveUser(User u) {
        if (u.getId() == null) {
            u.setId(userIdSeq.getAndIncrement());
        }
        usersById.put(u.getId(), u);
        return u;
    }

    private UserRepository createUserRepositoryProxy() {
        return (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "save":
                            return saveUser((User) args[0]);
                        case "findById":
                            return Optional.ofNullable(usersById.get((Long) args[0]));
                        case "existsByUsername": {
                            String uname = (String) args[0];
                            return usersById.values().stream()
                                    .anyMatch(u -> u.getUsername() != null && u.getUsername().equalsIgnoreCase(uname));
                        }
                        case "findByEmail":
                        case "findByMailAccountEmailIgnoreCase": {
                            String email = ((String) args[0]).trim();
                            return mailAccountsById.values().stream()
                                    .filter(m -> m.getEmail() != null && m.getEmail().equalsIgnoreCase(email))
                                    .findFirst()
                                    .flatMap(m -> Optional.ofNullable(usersById.get(m.getUserId())));
                        }
                        case "findAllByMailAccountEmailIgnoreCase": {
                            String email = ((String) args[0]).trim();
                            return mailAccountsById.values().stream()
                                    .filter(m -> m.getEmail() != null && m.getEmail().equalsIgnoreCase(email))
                                    .map(m -> usersById.get(m.getUserId()))
                                    .filter(java.util.Objects::nonNull)
                                    .toList();
                        }
                        case "findFirstByEmailIgnoreCase": {
                            String email = ((String) args[0]).trim();
                            return usersById.values().stream()
                                    .filter(u -> u.getEmail() != null && u.getEmail().equalsIgnoreCase(email))
                                    .findFirst();
                        }
                        case "findByUsername":
                        case "findByUsernameIgnoreCase": {
                            String uname = ((String) args[0]).trim();
                            return usersById.values().stream()
                                    .filter(u -> u.getUsername() != null && u.getUsername().equalsIgnoreCase(uname))
                                    .findFirst();
                        }
                        case "findByIdentifierIgnoreCase": {
                            String id = ((String) args[0]).trim();
                            return usersById.values().stream()
                                    .filter(u -> (u.getEmail() != null && u.getEmail().equalsIgnoreCase(id))
                                            || (u.getUsername() != null && u.getUsername().equalsIgnoreCase(id))
                                            || (u.getRecoveryEmail() != null && u.getRecoveryEmail().equalsIgnoreCase(id)))
                                    .toList();
                        }
                        case "findFirstByRecoveryEmailIgnoreCase": {
                            String rec = ((String) args[0]).trim();
                            return usersById.values().stream()
                                    .filter(u -> u.getRecoveryEmail() != null && u.getRecoveryEmail().equalsIgnoreCase(rec))
                                    .findFirst();
                        }
                        default:
                            return null;
                    }
                }
        );
    }

    private MailAccountRepository createMailAccountRepositoryProxy() {
        return (MailAccountRepository) Proxy.newProxyInstance(
                MailAccountRepository.class.getClassLoader(),
                new Class<?>[]{MailAccountRepository.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "save": {
                            MailAccount ma = (MailAccount) args[0];
                            if (ma.getId() == null) {
                                ma.setId(mailAccountIdSeq.getAndIncrement());
                            }
                            mailAccountsById.put(ma.getId(), ma);
                            return ma;
                        }
                        case "findByUserId": {
                            Long uid = (Long) args[0];
                            return mailAccountsById.values().stream()
                                    .filter(m -> uid.equals(m.getUserId()))
                                    .toList();
                        }
                        case "findByUserIdAndIsPrimary": {
                            Long uid = (Long) args[0];
                            Boolean primary = (Boolean) args[1];
                            return mailAccountsById.values().stream()
                                    .filter(m -> uid.equals(m.getUserId()) && primary.equals(m.getIsPrimary()))
                                    .findFirst();
                        }
                        case "findByEmail": {
                            String email = ((String) args[0]).trim();
                            return mailAccountsById.values().stream()
                                    .filter(m -> m.getEmail() != null && m.getEmail().equalsIgnoreCase(email))
                                    .findFirst();
                        }
                        case "findAllByEmailIgnoreCase": {
                            String email = ((String) args[0]).trim();
                            return mailAccountsById.values().stream()
                                    .filter(m -> m.getEmail() != null && m.getEmail().equalsIgnoreCase(email))
                                    .toList();
                        }
                        case "existsByEmail": {
                            String email = ((String) args[0]).trim();
                            return mailAccountsById.values().stream()
                                    .anyMatch(m -> m.getEmail() != null && m.getEmail().equalsIgnoreCase(email));
                        }
                        default:
                            return null;
                    }
                }
        );
    }

    private RefreshTokenRepository createRefreshTokenRepositoryProxy() {
        return (RefreshTokenRepository) Proxy.newProxyInstance(
                RefreshTokenRepository.class.getClassLoader(),
                new Class<?>[]{RefreshTokenRepository.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "save": {
                            RefreshToken rt = (RefreshToken) args[0];
                            if (rt.getId() == null) {
                                rt.setId(tokenIdSeq.getAndIncrement());
                            }
                            refreshTokens.put(rt.getToken(), rt);
                            return rt;
                        }
                        case "findByToken":
                            return Optional.ofNullable(refreshTokens.get((String) args[0]));
                        case "findAllByUserAndRevokedFalse": {
                            User u = (User) args[0];
                            return refreshTokens.values().stream()
                                    .filter(t -> t.getUser() != null && t.getUser().getId().equals(u.getId()) && !t.isRevoked())
                                    .toList();
                        }
                        default:
                            return null;
                    }
                }
        );
    }

    private OrganizationRepository createOrganizationRepositoryProxy() {
        return (OrganizationRepository) Proxy.newProxyInstance(
                OrganizationRepository.class.getClassLoader(),
                new Class<?>[]{OrganizationRepository.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "save": {
                            Organization org = (Organization) args[0];
                            if (org.getId() == null) {
                                org.setId(orgIdSeq.getAndIncrement());
                            }
                            if (org.getDomain() != null) {
                                organizationsByDomain.put(org.getDomain().trim().toLowerCase(), org);
                            }
                            return org;
                        }
                        case "findByDomain":
                        case "findFirstByDomainIgnoreCase": {
                            String dom = ((String) args[0]).trim().toLowerCase();
                            return Optional.ofNullable(organizationsByDomain.get(dom));
                        }
                        case "existsByDomain":
                        case "existsByDomainIgnoreCase": {
                            String dom = ((String) args[0]).trim().toLowerCase();
                            return organizationsByDomain.containsKey(dom);
                        }
                        default:
                            return null;
                    }
                }
        );
    }
}
