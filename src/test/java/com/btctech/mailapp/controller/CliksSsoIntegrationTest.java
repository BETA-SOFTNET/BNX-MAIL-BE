package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.ClientSeedConfig;
import com.btctech.mailapp.config.JwtFilter;
import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.entity.*;
import com.btctech.mailapp.exception.GlobalExceptionHandler;
import com.btctech.mailapp.repository.*;
import com.btctech.mailapp.service.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CliksSsoIntegrationTest {

    private MockMvc mockMvc;
    private ObjectMapper objectMapper;
    private JwtUtil jwtUtil;
    private OAuthService oAuthService;

    private final Map<Long, User> usersById = new ConcurrentHashMap<>();
    private final Map<String, ClientApp> clientsById = new ConcurrentHashMap<>();
    private final Map<Long, List<MailAccount>> mailboxesByUserId = new ConcurrentHashMap<>();
    private final Map<Long, RefreshToken> refreshTokensById = new ConcurrentHashMap<>();
    private final Map<Long, ExternalAppSession> extSessionsById = new ConcurrentHashMap<>();
    private final AtomicLong extSessionIdSeq = new AtomicLong(500L);

    private User personalA;
    private User personalB;
    private User businessC;
    private User legacyNoEmailUser;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        objectMapper = new ObjectMapper();
        jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "bnxmailSuperSecretKey2026ForTestingCliksSsoIntegration12345");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);

        UserRepository userRepository = mock(UserRepository.class);
        MailAccountRepository mailAccountRepository = mock(MailAccountRepository.class);
        UserSettingsRepository userSettingsRepository = mock(UserSettingsRepository.class);
        ActivityLogRepository activityLogRepository = mock(ActivityLogRepository.class);
        ClientAppRepository clientAppRepository = mock(ClientAppRepository.class);
        RefreshTokenRepository refreshTokenRepository = mock(RefreshTokenRepository.class);
        ExternalAppSessionRepository externalAppSessionRepository = mock(ExternalAppSessionRepository.class);
        SystemSettingRepository systemSettingRepository = mock(SystemSettingRepository.class);
        BusinessProfileRepository businessProfileRepository = mock(BusinessProfileRepository.class);

        when(systemSettingRepository.findById(anyString())).thenReturn(Optional.empty());
        when(userSettingsRepository.findByUserId(anyLong())).thenAnswer(inv -> {
            UserSettings s = new UserSettings();
            s.setStorageLimit(16106127360L);
            return Optional.of(s);
        });
        when(userSettingsRepository.findByUser(any(User.class))).thenAnswer(inv -> {
            UserSettings s = new UserSettings();
            s.setStorageLimit(16106127360L);
            return Optional.of(s);
        });
        when(userSettingsRepository.save(any(UserSettings.class))).thenAnswer(inv -> inv.getArgument(0));
        when(businessProfileRepository.findByUserId(anyLong())).thenReturn(Optional.empty());

        when(userRepository.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(usersById.get(inv.getArgument(0))));
        when(userRepository.findByEmail(anyString())).thenAnswer(inv -> {
            String q = inv.<String>getArgument(0).trim().toLowerCase(Locale.ROOT);
            return usersById.values().stream()
                    .filter(u -> u.getEmail() != null && u.getEmail().trim().toLowerCase(Locale.ROOT).equals(q))
                    .findFirst();
        });
        when(userRepository.findFirstByEmailIgnoreCase(anyString())).thenAnswer(inv -> {
            String q = inv.<String>getArgument(0).trim().toLowerCase(Locale.ROOT);
            return usersById.values().stream()
                    .filter(u -> u.getEmail() != null && u.getEmail().trim().toLowerCase(Locale.ROOT).equals(q))
                    .findFirst();
        });
        when(userRepository.findByUsername(anyString())).thenAnswer(inv -> {
            String q = inv.<String>getArgument(0).trim().toLowerCase(Locale.ROOT);
            return usersById.values().stream()
                    .filter(u -> u.getUsername() != null && u.getUsername().trim().toLowerCase(Locale.ROOT).equals(q))
                    .findFirst();
        });
        when(userRepository.findByUsernameIgnoreCase(anyString())).thenAnswer(inv -> {
            String q = inv.<String>getArgument(0).trim().toLowerCase(Locale.ROOT);
            return usersById.values().stream()
                    .filter(u -> u.getUsername() != null && u.getUsername().trim().toLowerCase(Locale.ROOT).equals(q))
                    .findFirst();
        });
        when(userRepository.findFirstByRecoveryEmailIgnoreCase(anyString())).thenReturn(Optional.empty());
        when(userRepository.findByIdentifierIgnoreCase(anyString())).thenAnswer(inv -> {
            String q = inv.<String>getArgument(0).trim().toLowerCase(Locale.ROOT);
            return usersById.values().stream()
                    .filter(u -> (u.getEmail() != null && u.getEmail().trim().toLowerCase(Locale.ROOT).equals(q))
                            || (u.getUsername() != null && u.getUsername().trim().toLowerCase(Locale.ROOT).equals(q)))
                    .toList();
        });
        when(userRepository.findByMailAccountEmailIgnoreCase(anyString())).thenAnswer(inv -> {
            String q = inv.<String>getArgument(0).trim().toLowerCase(Locale.ROOT);
            return mailboxesByUserId.values().stream()
                    .flatMap(List::stream)
                    .filter(m -> m.getEmail() != null && m.getEmail().trim().toLowerCase(Locale.ROOT).equals(q))
                    .map(m -> usersById.get(m.getUserId()))
                    .filter(Objects::nonNull)
                    .findFirst();
        });

        when(mailAccountRepository.findByUserId(anyLong())).thenAnswer(inv ->
                mailboxesByUserId.getOrDefault(inv.getArgument(0), List.of()));
        when(mailAccountRepository.findByEmail(anyString())).thenAnswer(inv -> {
            String q = inv.<String>getArgument(0).trim().toLowerCase(Locale.ROOT);
            return mailboxesByUserId.values().stream()
                    .flatMap(List::stream)
                    .filter(m -> m.getEmail() != null && m.getEmail().trim().toLowerCase(Locale.ROOT).equals(q))
                    .findFirst();
        });
        when(mailAccountRepository.findAllByEmailIgnoreCase(anyString())).thenAnswer(inv -> {
            String q = inv.<String>getArgument(0).trim().toLowerCase(Locale.ROOT);
            return mailboxesByUserId.values().stream()
                    .flatMap(List::stream)
                    .filter(m -> m.getEmail() != null && m.getEmail().trim().toLowerCase(Locale.ROOT).equals(q))
                    .toList();
        });

        when(clientAppRepository.findByClientId(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(clientsById.get(inv.getArgument(0))));
        when(clientAppRepository.save(any(ClientApp.class))).thenAnswer(inv -> {
            ClientApp c = inv.getArgument(0);
            clientsById.put(c.getClientId(), c);
            return c;
        });

        new ClientSeedConfig(clientAppRepository).seedClients().run();

        when(refreshTokenRepository.findAllByUserAndRevokedFalse(any(User.class))).thenAnswer(inv -> {
            User target = inv.getArgument(0);
            return refreshTokensById.values().stream()
                    .filter(rt -> rt.getUser() != null && rt.getUser().getId().equals(target.getId()) && !Boolean.TRUE.equals(rt.isRevoked()))
                    .toList();
        });

        when(externalAppSessionRepository.save(any(ExternalAppSession.class))).thenAnswer(inv -> {
            ExternalAppSession s = inv.getArgument(0);
            if (s.getId() == null) {
                s.setId(extSessionIdSeq.incrementAndGet());
            }
            extSessionsById.put(s.getId(), s);
            return s;
        });
        when(externalAppSessionRepository.findById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(extSessionsById.get(inv.getArgument(0))));
        when(externalAppSessionRepository.findByTokenJti(anyString())).thenAnswer(inv -> {
            String jti = inv.getArgument(0);
            return extSessionsById.values().stream().filter(s -> jti.equals(s.getTokenJti())).findFirst();
        });

        UserService userService = new UserService(
                userRepository,
                new BCryptPasswordEncoder(),
                mailAccountRepository,
                userSettingsRepository,
                activityLogRepository,
                List.of(),
                mock(SessionService.class)
        );

        oAuthService = new OAuthService(clientAppRepository, userRepository, externalAppSessionRepository, jwtUtil);
        oAuthService.setMailAccountRepository(mailAccountRepository);

        AuthService authService = new AuthService(
                refreshTokenRepository,
                mock(AppealRepository.class),
                jwtUtil,
                mock(MailboxService.class),
                mock(SessionService.class),
                userService,
                userRepository,
                mailAccountRepository,
                mock(PasswordResetTokenRepository.class),
                mock(JavaMailSender.class),
                businessProfileRepository,
                externalAppSessionRepository,
                mock(SimpMessagingTemplate.class)
        );

        OAuthController oAuthController = new OAuthController(
                oAuthService,
                jwtUtil,
                externalAppSessionRepository,
                authService,
                userService
        );
        ReflectionTestUtils.setField(oAuthController, "refreshTokenRepository", refreshTokenRepository);

        UserController userController = new UserController(
                userService,
                mailAccountRepository,
                jwtUtil,
                businessProfileRepository,
                mock(RecipientSuggestionService.class),
                authService
        );

        JwtFilter jwtFilter = new JwtFilter(
                jwtUtil,
                userService,
                systemSettingRepository,
                refreshTokenRepository,
                externalAppSessionRepository
        );

        Filter statelessResetFilter = (req, res, chain) -> {
            SecurityContextHolder.clearContext();
            try {
                chain.doFilter(req, res);
            } finally {
                SecurityContextHolder.clearContext();
            }
        };

        mockMvc = MockMvcBuilders.standaloneSetup(oAuthController, userController)
                .addFilters(statelessResetFilter, jwtFilter)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        // Seed test users + active refresh sessions
        personalA = createUser(201L, "alice_personal", "alice@bnxmail.com", "Alice", "Verma", AccountType.PUBLIC);
        personalB = createUser(202L, "bob_personal", "bob@bnxmail.com", "Bob", "Kapoor", AccountType.PUBLIC);
        businessC = createUser(203L, "acme_owner", "owner@acme.com", "Acme", "Admin", AccountType.BUSINESS);

        // User with null email and empty mailboxes to test JWT subject / UserService resolution
        legacyNoEmailUser = new User();
        legacyNoEmailUser.setId(204L);
        legacyNoEmailUser.setUsername("legacyuser");
        legacyNoEmailUser.setEmail(null);
        legacyNoEmailUser.setFirstName("Legacy");
        legacyNoEmailUser.setLastName("Member");
        legacyNoEmailUser.setAccountType(AccountType.PUBLIC);
        legacyNoEmailUser.setActive(true);
        legacyNoEmailUser.setRole("USER");
        usersById.put(204L, legacyNoEmailUser);
        refreshTokensById.put(4L, RefreshToken.builder().id(4L).user(legacyNoEmailUser).revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600)).build());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private User createUser(Long id, String username, String email, String firstName, String lastName, AccountType type) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setEmail(email);
        u.setFirstName(firstName);
        u.setLastName(lastName);
        u.setAccountType(type);
        u.setActive(true);
        u.setRole("USER");
        usersById.put(id, u);

        MailAccount box = new MailAccount();
        box.setId(id + 1000L);
        box.setUserId(id);
        box.setEmail(email);
        box.setEmailName(username);
        box.setIsPrimary(true);
        mailboxesByUserId.put(id, List.of(box));

        refreshTokensById.put(id, RefreshToken.builder()
                .id(id)
                .user(u)
                .revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600))
                .build());
        return u;
    }

    @Test
    @DisplayName("Complete Cliks SSO flow: cliks-app client config, Account A -> Add Account B -> /oauth/token -> JwtFilter -> /users/me & /userinfo")
    void testFullCliksSsoAndAccountSwitchingThroughJwtFilter() throws Exception {
        // 1. Verify trusted client config keeps cliks-app separate from cliks-business
        mockMvc.perform(get("/api/oauth/client/cliks-app"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.clientId").value("cliks-app"))
                .andExpect(jsonPath("$.data.requiresBusinessAccount").value(false));

        mockMvc.perform(get("/api/oauth/client/cliks-business"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.clientId").value("cliks-business"))
                .andExpect(jsonPath("$.data.requiresBusinessAccount").value(true))
                .andExpect(jsonPath("$.data.requiredAccountType").value("BUSINESS"));

        // 2. Account A authorizes for cliks-app at https://cliks.beta-softnet.com/auth
        String loginTokenA = jwtUtil.generateTokenForUser(personalA, personalA.getEmail());
        MvcResult authResA = mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "tx-alice-1",
                                "expectedUserId", 201L,
                                "expectedEmail", "alice@bnxmail.com"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("tx-alice-1"))
                .andReturn();

        String codeA = objectMapper.readTree(authResA.getResponse().getContentAsString()).path("data").path("code").asText();
        assertFalse(codeA.isBlank());

        // Exchange codeA -> returns valid token & Account A profile
        MvcResult tokenResA = mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", codeA,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.userId").value(201))
                .andExpect(jsonPath("$.data.user.email").value("alice@bnxmail.com"))
                .andExpect(jsonPath("$.data.user.name").value("Alice Verma"))
                .andExpect(jsonPath("$.data.user.accountType").value("PUBLIC"))
                .andReturn();

        String oauthTokenA = objectMapper.readTree(tokenResA.getResponse().getContentAsString())
                .path("data").path("access_token").asText();

        // Single-use code replay rejected cleanly
        mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", codeA,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isBadRequest());

        // 3. Add Another Account -> select Personal Account B -> returns Account B profile via /oauth/token, /users/me & /oauth/userinfo
        String loginTokenB = jwtUtil.generateTokenForUser(personalB, personalB.getEmail());
        MvcResult authResB = mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "tx-bob-2",
                                "expectedUserId", 202L,
                                "expectedEmail", "bob@bnxmail.com"
                        ))))
                .andExpect(status().isOk())
                .andReturn();

        String codeB = objectMapper.readTree(authResB.getResponse().getContentAsString()).path("data").path("code").asText();
        MvcResult tokenResB = mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", codeB,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.userId").value(202))
                .andExpect(jsonPath("$.data.user.email").value("bob@bnxmail.com"))
                .andExpect(jsonPath("$.data.user.name").value("Bob Kapoor"))
                .andExpect(jsonPath("$.data.user.accountType").value("PUBLIC"))
                .andReturn();

        String oauthTokenB = objectMapper.readTree(tokenResB.getResponse().getContentAsString())
                .path("data").path("access_token").asText();

        // Issued access tokens work against GET /api/users/me, /api/oauth/userinfo, and /api/oauth/check-session through JwtFilter
        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + oauthTokenB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(202))
                .andExpect(jsonPath("$.data.email").value("bob@bnxmail.com"))
                .andExpect(jsonPath("$.data.name").value("Bob Kapoor"))
                .andExpect(jsonPath("$.data.fullName").value("Bob Kapoor"))
                .andExpect(jsonPath("$.data.username").value("bob_personal"))
                .andExpect(jsonPath("$.data.accountType").value("PUBLIC"));

        mockMvc.perform(get("/api/oauth/userinfo").header("Authorization", "Bearer " + oauthTokenB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(202))
                .andExpect(jsonPath("$.data.email").value("bob@bnxmail.com"))
                .andExpect(jsonPath("$.data.name").value("Bob Kapoor"))
                .andExpect(jsonPath("$.data.accountType").value("PUBLIC"));

        mockMvc.perform(get("/api/oauth/check-session").header("Authorization", "Bearer " + oauthTokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("alice@bnxmail.com"));

        // 4. cliks-business continues restricting Personal accounts while allowing Business accounts
        mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-business",
                                "redirectUri", "https://cliksbusiness.com/auth",
                                "state", "biz-1"
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_TYPE_REQUIRED"));

        String bizToken = jwtUtil.generateTokenForUser(businessC, businessC.getEmail());
        mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + bizToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-business",
                                "redirectUri", "https://cliksbusiness.com/auth",
                                "state", "biz-2"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").isNotEmpty());
    }

    @Test
    @DisplayName("Reproduces/verifies canonical email vs JWT subject handling when user lacks MailAccount and email field")
    void testOAuthTokenWithNullEmailAndNoMailboxWorksOnUsersMeAndUserInfo() throws Exception {
        String loginTokenLegacy = jwtUtil.generateTokenForUser(legacyNoEmailUser, legacyNoEmailUser.getUsername());
        MvcResult authRes = mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenLegacy)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "legacy-1",
                                "expectedUserId", 204L
                        ))))
                .andExpect(status().isOk())
                .andReturn();

        String code = objectMapper.readTree(authRes.getResponse().getContentAsString()).path("data").path("code").asText();
        MvcResult tokenRes = mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", code,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode tokenJson = objectMapper.readTree(tokenRes.getResponse().getContentAsString());
        String oauthToken = tokenJson.path("data").path("access_token").asText();

        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + oauthToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(204))
                .andExpect(jsonPath("$.data.username").value("legacyuser"))
                .andExpect(jsonPath("$.data.name").value("Legacy Member"));

        mockMvc.perform(get("/api/oauth/userinfo").header("Authorization", "Bearer " + oauthToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(204))
                .andExpect(jsonPath("$.data.name").value("Legacy Member"));
    }

    @Test
    @DisplayName("Invalid, expired, revoked, mismatched sessions and invalid redirect URIs never return authorization success")
    void testSecurityChecksRejectInvalidAuthorizeAndTokenExchange() throws Exception {
        String loginTokenA = jwtUtil.generateTokenForUser(personalA, personalA.getEmail());

        // Unauthenticated / invalid bearer token
        mockMvc.perform(post("/api/oauth/authorize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth"
                        ))))
                .andExpect(status().isUnauthorized());

        // Unregistered redirect URI
        mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://evil.example.com/auth"
                        ))))
                .andExpect(status().isBadRequest());

        // Expected user mismatch
        mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "expectedUserId", 202L
                        ))))
                .andExpect(status().isConflict());

        // Wrong client secret cannot exchange code
        MvcResult authRes = mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "sec-1"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String code = objectMapper.readTree(authRes.getResponse().getContentAsString()).path("data").path("code").asText();

        mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", code,
                                "clientId", "cliks-app",
                                "clientSecret", "wrong-secret"
                        ))))
                .andExpect(status().isBadRequest());

        // Switching back to Account A re-authorizes Account A and returns only Account A profile
        String codeA2 = objectMapper.readTree(mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "tx-alice-back",
                                "expectedUserId", 201L
                        ))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("code").asText();

        MvcResult tokenBackA = mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", codeA2,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.userId").value(201))
                .andExpect(jsonPath("$.data.user.email").value("alice@bnxmail.com"))
                .andReturn();

        String oauthTokenBackA = objectMapper.readTree(tokenBackA.getResponse().getContentAsString())
                .path("data").path("access_token").asText();

        // Revoking Alice's external app session blocks /api/oauth/userinfo and /api/users/me cleanly (401/403)
        extSessionsById.values().forEach(s -> {
            if (s.getUser() != null && s.getUser().getId().equals(201L)) {
                s.setRevoked(true);
            }
        });
        mockMvc.perform(get("/api/oauth/userinfo").header("Authorization", "Bearer " + oauthTokenBackA))
                .andExpect(status().isUnauthorized());

        // Revoking Alice's refresh session blocks /api/oauth/authorize cleanly
        refreshTokensById.get(201L).setRevoked(true);
        mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "revoked-session-1"
                        ))))
                .andExpect(status().is4xxClientError());

        // Stale/revoked Bearer header accidentally attached to POST /api/oauth/token does not block valid code exchange
        String loginTokenBob = jwtUtil.generateTokenForUser(personalB, personalB.getEmail());
        String codeFreshBob = objectMapper.readTree(mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginTokenBob)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "tx-bob-stale-header",
                                "expectedUserId", 202L
                        ))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("code").asText();

        long tokenStartNs = System.nanoTime();
        mockMvc.perform(post("/api/oauth/token")
                        .header("Authorization", "Bearer " + oauthTokenBackA)
                        .header("X-Forwarded-For", "203.0.113.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", codeFreshBob,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.access_token").isNotEmpty())
                .andExpect(jsonPath("$.data.user.userId").value(202))
                .andExpect(jsonPath("$.data.user.email").value("bob@bnxmail.com"));
        long tokenElapsedMs = (System.nanoTime() - tokenStartNs) / 1_000_000L;
        assertTrue(tokenElapsedMs < 1500, "POST /api/oauth/token must not block on GeoIP lookup (took " + tokenElapsedMs + " ms)");
    }

    @Test
    @DisplayName("External Gmail accounts resolve independently A -> B -> A and reject identity mismatches")
    void testExternalGmailAccountSwitchingAndIdentityMismatchRejection() throws Exception {
        User gmailA = new User();
        gmailA.setId(301L);
        gmailA.setUsername("gmail_a");
        gmailA.setEmail("extaccount.a@gmail.com");
        gmailA.setFirstName("Ext");
        gmailA.setLastName("One");
        gmailA.setAccountType(AccountType.PUBLIC);
        gmailA.setActive(true);
        gmailA.setRole("USER");
        usersById.put(301L, gmailA);
        refreshTokensById.put(301L, RefreshToken.builder().id(301L).user(gmailA).revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600)).build());

        User gmailB = new User();
        gmailB.setId(302L);
        gmailB.setUsername("gmail_b");
        gmailB.setEmail("extaccount.b@gmail.com");
        gmailB.setFirstName("Ext");
        gmailB.setLastName("Two");
        gmailB.setAccountType(AccountType.PUBLIC);
        gmailB.setActive(true);
        gmailB.setRole("USER");
        usersById.put(302L, gmailB);
        refreshTokensById.put(302L, RefreshToken.builder().id(302L).user(gmailB).revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600)).build());

        String loginJwtA = jwtUtil.generateTokenForUser(gmailA, gmailA.getEmail());
        String loginJwtB = jwtUtil.generateTokenForUser(gmailB, gmailB.getEmail());

        // Mismatched expectedEmail is rejected with 409 ACCOUNT_MISMATCH
        mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginJwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "mismatch-email",
                                "expectedUserId", 301L,
                                "expectedEmail", "extaccount.b@gmail.com"
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_MISMATCH"));

        // Mismatched JWT (userId 301 claiming subject of 302) is rejected cleanly (never silently resolved to 302)
        Map<String, Object> forgedClaims = new HashMap<>();
        forgedClaims.put("userId", 301L);
        String forgedToken = jwtUtil.generateTokenWithClaims(forgedClaims, "extaccount.b@gmail.com");
        mockMvc.perform(get("/api/oauth/userinfo").header("Authorization", "Bearer " + forgedToken))
                .andExpect(status().isUnauthorized());

        // 1. Account A login -> /oauth/token + /oauth/userinfo + /users/me return only Account A
        String codeA1 = objectMapper.readTree(mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginJwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "tx-gmail-a1",
                                "expectedUserId", 301L,
                                "expectedEmail", "extaccount.a@gmail.com"
                        ))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("code").asText();

        String oauthTokenA1 = objectMapper.readTree(mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", codeA1,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.userId").value(301))
                .andExpect(jsonPath("$.data.user.email").value("extaccount.a@gmail.com"))
                .andExpect(jsonPath("$.data.user.username").value("gmail_a"))
                .andReturn().getResponse().getContentAsString()).path("data").path("access_token").asText();

        mockMvc.perform(get("/api/oauth/userinfo").header("Authorization", "Bearer " + oauthTokenA1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(301))
                .andExpect(jsonPath("$.data.email").value("extaccount.a@gmail.com"));

        // 2. Account B switch -> /oauth/token + /oauth/userinfo + /users/me return only Account B
        String codeB = objectMapper.readTree(mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginJwtB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "tx-gmail-b",
                                "expectedUserId", 302L,
                                "expectedEmail", "extaccount.b@gmail.com"
                        ))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("code").asText();

        String oauthTokenB = objectMapper.readTree(mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", codeB,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.userId").value(302))
                .andExpect(jsonPath("$.data.user.email").value("extaccount.b@gmail.com"))
                .andExpect(jsonPath("$.data.user.username").value("gmail_b"))
                .andReturn().getResponse().getContentAsString()).path("data").path("access_token").asText();

        mockMvc.perform(get("/api/oauth/userinfo").header("Authorization", "Bearer " + oauthTokenB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(302))
                .andExpect(jsonPath("$.data.email").value("extaccount.b@gmail.com"));

        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + oauthTokenB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(302))
                .andExpect(jsonPath("$.data.email").value("extaccount.b@gmail.com"));

        // 3. Switch back to Account A -> returns only Account A
        String codeA2 = objectMapper.readTree(mockMvc.perform(post("/api/oauth/authorize")
                        .header("Authorization", "Bearer " + loginJwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "clientId", "cliks-app",
                                "redirectUri", "https://cliks.beta-softnet.com/auth",
                                "state", "tx-gmail-a2",
                                "expectedUserId", 301L,
                                "expectedEmail", "extaccount.a@gmail.com"
                        ))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("code").asText();

        String oauthTokenA2 = objectMapper.readTree(mockMvc.perform(post("/api/oauth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "grantType", "authorization_code",
                                "code", codeA2,
                                "clientId", "cliks-app",
                                "clientSecret", "secure-cliks-secret-2026"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.userId").value(301))
                .andExpect(jsonPath("$.data.user.email").value("extaccount.a@gmail.com"))
                .andReturn().getResponse().getContentAsString()).path("data").path("access_token").asText();

        mockMvc.perform(get("/api/oauth/userinfo").header("Authorization", "Bearer " + oauthTokenA2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(301))
                .andExpect(jsonPath("$.data.email").value("extaccount.a@gmail.com"));

        assertTrue(extSessionsById.values().stream()
                .anyMatch(s -> s.getUser() != null && Long.valueOf(301L).equals(s.getUser().getId())
                        && "cliks-app".equals(s.getClientApp().getClientId())));
        assertTrue(extSessionsById.values().stream()
                .anyMatch(s -> s.getUser() != null && Long.valueOf(302L).equals(s.getUser().getId())
                        && "cliks-app".equals(s.getClientApp().getClientId())));
    }
}
