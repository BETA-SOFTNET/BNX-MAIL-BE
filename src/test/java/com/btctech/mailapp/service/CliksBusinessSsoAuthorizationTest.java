package com.btctech.mailapp.service;

import com.btctech.mailapp.config.ClientSeedConfig;
import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.OAuthController;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.OAuthAuthorizeRequest;
import com.btctech.mailapp.dto.OAuthTokenRequest;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.ClientApp;
import com.btctech.mailapp.entity.ExternalAppSession;
import com.btctech.mailapp.entity.RefreshToken;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.repository.*;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CliksBusinessSsoAuthorizationTest {

    private JwtUtil jwtUtil;
    private UserRepository userRepository;
    private UserService userService;
    private ExternalAppSessionRepository externalAppSessionRepository;
    private ClientAppRepository clientAppRepository;
    private RefreshTokenRepository refreshTokenRepository;
    private OAuthService oAuthService;
    private OAuthController oAuthController;

    private User primaryUser;
    private User anotherUser;
    private ClientApp cliksBusinessClient;

    @BeforeEach
    void setUp() {
        jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "test_secret_key_for_cliks_business_sso_1234567890");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);

        userRepository = mock(UserRepository.class);
        userService = mock(UserService.class);
        externalAppSessionRepository = mock(ExternalAppSessionRepository.class);
        clientAppRepository = mock(ClientAppRepository.class);
        refreshTokenRepository = mock(RefreshTokenRepository.class);

        oAuthService = new OAuthService(clientAppRepository, userRepository, externalAppSessionRepository, jwtUtil);
        oAuthService.setMailAccountRepository(mock(MailAccountRepository.class));

        AuthService authService = new AuthService(
                refreshTokenRepository,
                mock(AppealRepository.class),
                jwtUtil,
                mock(MailboxService.class),
                mock(SessionService.class),
                userService,
                userRepository,
                mock(MailAccountRepository.class),
                mock(PasswordResetTokenRepository.class),
                mock(JavaMailSender.class),
                mock(BusinessProfileRepository.class),
                externalAppSessionRepository,
                mock(SimpMessagingTemplate.class)
        );

        oAuthController = new OAuthController(
                oAuthService,
                jwtUtil,
                externalAppSessionRepository,
                authService,
                userService
        );
        ReflectionTestUtils.setField(oAuthController, "refreshTokenRepository", refreshTokenRepository);

        primaryUser = new User();
        primaryUser.setId(101L);
        primaryUser.setUsername("bizowner1");
        primaryUser.setEmail("bizowner1@bnxmail.com");
        primaryUser.setFirstName("Biz");
        primaryUser.setLastName("OwnerOne");
        primaryUser.setAccountType(AccountType.BUSINESS);
        primaryUser.setActive(true);
        primaryUser.setRole("ROLE_USER");

        anotherUser = new User();
        anotherUser.setId(102L);
        anotherUser.setUsername("bizowner2");
        anotherUser.setEmail("bizowner2@bnxmail.com");
        anotherUser.setFirstName("Biz");
        anotherUser.setLastName("OwnerTwo");
        anotherUser.setAccountType(AccountType.BUSINESS);
        anotherUser.setActive(true);
        anotherUser.setRole("ROLE_USER");

        cliksBusinessClient = ClientApp.builder()
                .id(10L)
                .clientId("cliks-business")
                .clientSecret("secure-cliks-biz-secret-2026")
                .appName("Cliks Business")
                .redirectUri(ClientSeedConfig.CLIKS_BUSINESS_REDIRECT_URIS)
                .requiredAccountType("BUSINESS")
                .build();

        when(clientAppRepository.findByClientId("cliks-business")).thenReturn(Optional.of(cliksBusinessClient));

        when(userRepository.findById(101L)).thenReturn(Optional.of(primaryUser));
        when(userRepository.findByEmail("bizowner1@bnxmail.com")).thenReturn(Optional.of(primaryUser));
        when(userService.resolveUserFromClaims(eq(101L), eq("bizowner1@bnxmail.com"))).thenReturn(primaryUser);
        when(userService.getUserByEmailOrUsername("bizowner1@bnxmail.com")).thenReturn(primaryUser);

        when(userRepository.findById(102L)).thenReturn(Optional.of(anotherUser));
        when(userRepository.findByEmail("bizowner2@bnxmail.com")).thenReturn(Optional.of(anotherUser));
        when(userService.resolveUserFromClaims(eq(102L), eq("bizowner2@bnxmail.com"))).thenReturn(anotherUser);
        when(userService.getUserByEmailOrUsername("bizowner2@bnxmail.com")).thenReturn(anotherUser);

        RefreshToken rt1 = RefreshToken.builder().id(1L).user(primaryUser).revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600)).build();
        RefreshToken rt2 = RefreshToken.builder().id(2L).user(anotherUser).revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600)).build();
        when(refreshTokenRepository.findAllByUserAndRevokedFalse(primaryUser)).thenReturn(List.of(rt1));
        when(refreshTokenRepository.findAllByUserAndRevokedFalse(anotherUser)).thenReturn(List.of(rt2));

        Map<Long, ExternalAppSession> extSessionStore = new HashMap<>();
        when(externalAppSessionRepository.save(any(ExternalAppSession.class))).thenAnswer(inv -> {
            ExternalAppSession s = inv.getArgument(0);
            if (s.getId() == null) {
                s.setId(500L);
            }
            s.setClientApp(s.getClientApp());
            extSessionStore.put(s.getId(), s);
            return s;
        });
        when(externalAppSessionRepository.findById(anyLong())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            return Optional.ofNullable(extSessionStore.get(id));
        });
    }

    @Test
    @DisplayName("ClientSeedConfig registers https://cliks.beta-softnet.com/ on cliks-business while keeping existing apps intact")
    void testClientSeedConfigIncludesCliksBetaSoftnetForCliksBusiness() throws Exception {
        Map<String, ClientApp> stored = new HashMap<>();
        ClientApp existingCliksBiz = ClientApp.builder()
                .id(10L)
                .clientId("cliks-business")
                .clientSecret("secure-cliks-biz-secret-2026")
                .appName("Cliks Business")
                .redirectUri("https://cliksbusiness.com/")
                .build();
        stored.put("cliks-business", existingCliksBiz);

        when(clientAppRepository.findByClientId(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(stored.get(inv.getArgument(0))));
        when(clientAppRepository.save(any(ClientApp.class))).thenAnswer(inv -> {
            ClientApp saved = inv.getArgument(0);
            stored.put(saved.getClientId(), saved);
            return saved;
        });

        ClientSeedConfig config = new ClientSeedConfig(clientAppRepository);
        config.seedClients().run();

        ClientApp updatedBiz = stored.get("cliks-business");
        assertNotNull(updatedBiz);
        List<String> uris = Arrays.stream(updatedBiz.getRedirectUri().split(","))
                .map(String::trim).toList();
        assertTrue(uris.contains("https://cliks.beta-softnet.com/"));
        assertTrue(uris.contains("https://cliksbusiness.com/"));
        assertTrue(stored.containsKey("cliks-app"));
        assertTrue(stored.containsKey("beta_website"));
        assertTrue(stored.containsKey("bit-tool"));
        assertTrue(stored.containsKey("beta-storage"));
    }

    @Test
    @DisplayName("Cliks Business SSO authorizes existing account, another account, and Add Account flow with single-use code")
    void testCliksBusinessAddAccountAndAccountSwitchingSso() {
        String token1 = jwtUtil.generateTokenForUser(primaryUser, primaryUser.getEmail());
        OAuthAuthorizeRequest req1 = new OAuthAuthorizeRequest();
        req1.setClientId("cliks-business");
        req1.setRedirectUri("https://cliks.beta-softnet.com/");
        req1.setState("cliks-business-add-account");

        ResponseEntity<ApiResponse<Map<String, String>>> res1 = oAuthController.authorize("Bearer " + token1, req1);
        assertEquals(200, res1.getStatusCode().value());
        assertNotNull(res1.getBody());
        assertTrue(res1.getBody().isSuccess());
        String code1 = res1.getBody().getData().get("code");
        assertNotNull(code1);
        assertEquals("cliks-business-add-account", res1.getBody().getData().get("state"));

        String oauthToken1 = oAuthService.exchangeCodeForToken(
                code1, "cliks-business", "secure-cliks-biz-secret-2026", "127.0.0.1", "Chrome");
        Claims claims1 = jwtUtil.extractAllClaims(oauthToken1);
        assertEquals("cliks-business", claims1.get("client_id"));
        assertEquals(primaryUser.getEmail(), claims1.getSubject());
        assertEquals(101L, ((Number) claims1.get("userId")).longValue());

        // Single-use code cannot be replayed
        assertThrows(RuntimeException.class, () -> oAuthService.exchangeCodeForToken(
                code1, "cliks-business", "secure-cliks-biz-secret-2026", "127.0.0.1", "Chrome"));

        // Switching / signing in with another account (Add Account) succeeds with distinct user identity
        String token2 = jwtUtil.generateTokenForUser(anotherUser, anotherUser.getEmail());
        OAuthAuthorizeRequest req2 = new OAuthAuthorizeRequest();
        req2.setClientId("cliks-business");
        req2.setRedirectUri("https%3A%2F%2Fcliks.beta-softnet.com%2F");
        req2.setState("cliks-business-add-account-nonce-2");

        ResponseEntity<ApiResponse<Map<String, String>>> res2 = oAuthController.authorize("Bearer " + token2, req2);
        assertEquals(200, res2.getStatusCode().value());
        String code2 = res2.getBody().getData().get("code");
        assertEquals("cliks-business-add-account-nonce-2", res2.getBody().getData().get("state"));

        String oauthToken2 = oAuthService.exchangeCodeForToken(
                code2, "cliks-business", "secure-cliks-biz-secret-2026", "127.0.0.1", "Edge");
        Claims claims2 = jwtUtil.extractAllClaims(oauthToken2);
        assertEquals(anotherUser.getEmail(), claims2.getSubject());
        assertEquals(102L, ((Number) claims2.get("userId")).longValue());
    }

    @Test
    @DisplayName("Strict redirect URI validation rejects wildcards, scheme downgrades, port mismatches, and open-redirect tricks")
    void testStrictRedirectUriValidation() {
        String token = jwtUtil.generateTokenForUser(primaryUser, primaryUser.getEmail());

        List<String> invalidUris = List.of(
                "http://cliks.beta-softnet.com/",
                "https://evil.beta-softnet.com/",
                "https://*.beta-softnet.com/",
                "https://evil.com/",
                "https://evil.com@cliks.beta-softnet.com/",
                "https://cliks.beta-softnet.com/#evil",
                "https://cliks.beta-softnet.com/..\\evil",
                "https://cliks.beta-softnet.com/../evil",
                "http://localhost:9999/",
                "javascript:alert(1)"
        );

        for (String badUri : invalidUris) {
            OAuthAuthorizeRequest req = new OAuthAuthorizeRequest();
            req.setClientId("cliks-business");
            req.setRedirectUri(badUri);
            req.setState("state-1");

            ResponseEntity<ApiResponse<Map<String, String>>> res = oAuthController.authorize("Bearer " + token, req);
            assertEquals(400, res.getStatusCode().value(), "Should reject unsafe/unregistered redirectUri: " + badUri);
            assertNotNull(res.getBody());
            assertFalse(res.getBody().isSuccess());
        }
    }

    @Test
    @DisplayName("Authorize rejects expired, invalidated, temp, suspended, and revoked tokens before issuing codes")
    void testAuthorizeRejectsInvalidOrRevokedSessions() {
        // Missing header
        OAuthAuthorizeRequest req = new OAuthAuthorizeRequest();
        req.setClientId("cliks-business");
        req.setRedirectUri("https://cliks.beta-softnet.com/");
        req.setState("cliks-business-add-account");

        ResponseEntity<ApiResponse<Map<String, String>>> missingAuth = oAuthController.authorize(null, req);
        assertEquals(401, missingAuth.getStatusCode().value());

        // Expired token
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", -60000L);
        String expiredToken = jwtUtil.generateTokenForUser(primaryUser, primaryUser.getEmail());
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);

        ResponseEntity<ApiResponse<Map<String, String>>> expiredRes = oAuthController.authorize("Bearer " + expiredToken, req);
        assertEquals(401, expiredRes.getStatusCode().value());

        // Temp registration token
        String tempToken = jwtUtil.generateToken("temp_" + primaryUser.getUsername());
        ResponseEntity<ApiResponse<Map<String, String>>> tempRes = oAuthController.authorize("Bearer " + tempToken, req);
        assertEquals(401, tempRes.getStatusCode().value());

        // Revoked external OAuth token
        ExternalAppSession revokedSession = ExternalAppSession.builder()
                .id(88L).user(primaryUser).clientApp(cliksBusinessClient).revoked(true).tokenJti("jti-rev-88").build();
        when(externalAppSessionRepository.findById(88L)).thenReturn(Optional.of(revokedSession));
        when(externalAppSessionRepository.findByTokenJti("jti-rev-88")).thenReturn(Optional.of(revokedSession));
        Map<String, Object> extClaims = new HashMap<>();
        extClaims.put("userId", primaryUser.getId());
        extClaims.put("client_id", "cliks-business");
        extClaims.put("session_id", 88L);
        extClaims.put("jti", "jti-rev-88");
        extClaims.put("token_type", "oauth_access_token");
        String revokedExtToken = jwtUtil.generateTokenWithClaims(extClaims, primaryUser.getEmail());

        ResponseEntity<ApiResponse<Map<String, String>>> revokedRes = oAuthController.authorize("Bearer " + revokedExtToken, req);
        assertEquals(401, revokedRes.getStatusCode().value());
        assertEquals(OAuthService.REVOKED_ACCESS_MESSAGE, revokedRes.getBody().getMessage());

        // Session with 0 active refresh tokens
        String validToken = jwtUtil.generateTokenForUser(primaryUser, primaryUser.getEmail());
        when(refreshTokenRepository.findAllByUserAndRevokedFalse(primaryUser)).thenReturn(List.of());
        ResponseEntity<ApiResponse<Map<String, String>>> invalidatedRes = oAuthController.authorize("Bearer " + validToken, req);
        assertEquals(401, invalidatedRes.getStatusCode().value());

        // Suspended account
        primaryUser.setActive(false);
        ResponseEntity<ApiResponse<Map<String, String>>> suspendedRes = oAuthController.authorize("Bearer " + validToken, req);
        assertEquals(403, suspendedRes.getStatusCode().value());
    }

    @Test
    @DisplayName("Other registered applications (cliks-app, bit-tool, beta_website, beta-storage) remain unaffected")
    void testOtherRegisteredAppsContinueWorking() {
        String token = jwtUtil.generateTokenForUser(primaryUser, primaryUser.getEmail());

        ClientApp bitTool = ClientApp.builder().id(1L).clientId("bit-tool").clientSecret("s1")
                .appName("Bit Tool").redirectUri("https://app2.bit-tool.com/auth").build();
        ClientApp betaWeb = ClientApp.builder().id(2L).clientId("beta_website").clientSecret("s2")
                .appName("Beta Website").redirectUri("https://www.beta-softnet.com/").build();
        ClientApp betaStorage = ClientApp.builder().id(3L).clientId("beta-storage").clientSecret("s3")
                .appName("Beta Storage").redirectUri("https://storage.beta-softnet.com").build();
        ClientApp cliksApp = ClientApp.builder().id(4L).clientId("cliks-app").clientSecret("s4")
                .appName("Cliks").redirectUri("https://cliks.beta-softnet.com/").build();

        when(clientAppRepository.findByClientId("bit-tool")).thenReturn(Optional.of(bitTool));
        when(clientAppRepository.findByClientId("beta_website")).thenReturn(Optional.of(betaWeb));
        when(clientAppRepository.findByClientId("beta-storage")).thenReturn(Optional.of(betaStorage));
        when(clientAppRepository.findByClientId("cliks-app")).thenReturn(Optional.of(cliksApp));

        Map<String, String> appRedirects = Map.of(
                "bit-tool", "https://app2.bit-tool.com/auth",
                "beta_website", "https://www.beta-softnet.com/auth",
                "beta-storage", "https://storage.beta-softnet.com/",
                "cliks-app", "https://cliks.beta-softnet.com/"
        );

        appRedirects.forEach((cid, uri) -> {
            OAuthAuthorizeRequest req = new OAuthAuthorizeRequest();
            req.setClientId(cid);
            req.setRedirectUri(uri);
            req.setState("st-" + cid);
            ResponseEntity<ApiResponse<Map<String, String>>> res = oAuthController.authorize("Bearer " + token, req);
            assertEquals(200, res.getStatusCode().value(), "Failed for app: " + cid);
            assertNotNull(res.getBody().getData().get("code"));
        });
    }

    @Test
    @DisplayName("Normal Cliks (cliks-app) allows Personal accounts and switches A -> B -> A with exact profile details")
    void testCliksAppAllowsPersonalAccountsAndReturnsSelectedUserProfile() {
        User personalA = new User();
        personalA.setId(201L);
        personalA.setUsername("personal_alice");
        personalA.setEmail("alice@bnxmail.com");
        personalA.setFirstName("Alice");
        personalA.setLastName("Verma");
        personalA.setAccountType(AccountType.PUBLIC);
        personalA.setActive(true);
        personalA.setRole("USER");

        User personalB = new User();
        personalB.setId(202L);
        personalB.setUsername("personal_bob");
        personalB.setEmail("bob@bnxmail.com");
        personalB.setFirstName("Bob");
        personalB.setLastName("Kapoor");
        personalB.setAccountType(AccountType.PUBLIC);
        personalB.setActive(true);
        personalB.setRole("USER");

        ClientApp cliksApp = ClientApp.builder()
                .id(4L)
                .clientId("cliks-app")
                .clientSecret("secure-cliks-secret-2026")
                .appName("Cliks")
                .redirectUri("https://cliks.beta-softnet.com/auth,https://cliks.beta-softnet.com/")
                .requiredAccountType(null)
                .build();
        when(clientAppRepository.findByClientId("cliks-app")).thenReturn(Optional.of(cliksApp));

        when(userRepository.findById(201L)).thenReturn(Optional.of(personalA));
        when(userService.resolveUserFromClaims(201L, "alice@bnxmail.com")).thenReturn(personalA);
        when(userRepository.findById(202L)).thenReturn(Optional.of(personalB));
        when(userService.resolveUserFromClaims(202L, "bob@bnxmail.com")).thenReturn(personalB);

        RefreshToken rtA = RefreshToken.builder().id(11L).user(personalA).revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600)).build();
        RefreshToken rtB = RefreshToken.builder().id(12L).user(personalB).revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600)).build();
        when(refreshTokenRepository.findAllByUserAndRevokedFalse(personalA)).thenReturn(List.of(rtA));
        when(refreshTokenRepository.findAllByUserAndRevokedFalse(personalB)).thenReturn(List.of(rtB));

        // 1. Trusted client config distinguishes cliks-app vs cliks-business
        ResponseEntity<ApiResponse<Map<String, Object>>> cliksCfg = oAuthController.getClientConfig("cliks-app");
        assertEquals(200, cliksCfg.getStatusCode().value());
        assertEquals(Boolean.FALSE, cliksCfg.getBody().getData().get("requiresBusinessAccount"));
        assertNull(cliksCfg.getBody().getData().get("requiredAccountType"));

        ResponseEntity<ApiResponse<Map<String, Object>>> bizCfg = oAuthController.getClientConfig("cliks-business");
        assertEquals(200, bizCfg.getStatusCode().value());
        assertEquals(Boolean.TRUE, bizCfg.getBody().getData().get("requiresBusinessAccount"));
        assertEquals("BUSINESS", bizCfg.getBody().getData().get("requiredAccountType"));

        // 2. Cliks Business blocks Personal accounts with 403, while Cliks allows both Personal A and Personal B
        String tokenA = jwtUtil.generateTokenForUser(personalA, personalA.getEmail());
        OAuthAuthorizeRequest bizRejectReq = new OAuthAuthorizeRequest();
        bizRejectReq.setClientId("cliks-business");
        bizRejectReq.setRedirectUri("https://cliksbusiness.com/");
        bizRejectReq.setState("st-biz-reject");
        ResponseEntity<ApiResponse<Map<String, String>>> bizRejectRes =
                oAuthController.authorize("Bearer " + tokenA, bizRejectReq);
        assertEquals(403, bizRejectRes.getStatusCode().value());
        assertEquals("ACCOUNT_TYPE_REQUIRED", bizRejectRes.getBody().getErrorCode());

        // 3. Mismatched expectedUserId is rejected cleanly with 409
        OAuthAuthorizeRequest mismatchReq = new OAuthAuthorizeRequest();
        mismatchReq.setClientId("cliks-app");
        mismatchReq.setRedirectUri("https://cliks.beta-softnet.com/auth");
        mismatchReq.setExpectedUserId(202L);
        ResponseEntity<ApiResponse<Map<String, String>>> mismatchRes =
                oAuthController.authorize("Bearer " + tokenA, mismatchReq);
        assertEquals(409, mismatchRes.getStatusCode().value());

        // 4. Add Another Account -> select Personal Account B -> /oauth/token & /oauth/userinfo return Bob Kapoor
        String tokenB = jwtUtil.generateTokenForUser(personalB, personalB.getEmail());
        OAuthAuthorizeRequest authReqB = new OAuthAuthorizeRequest();
        authReqB.setClientId("cliks-app");
        authReqB.setRedirectUri("https://cliks.beta-softnet.com/auth");
        authReqB.setState("st-bob");
        authReqB.setExpectedUserId(202L);

        ResponseEntity<ApiResponse<Map<String, String>>> authResB =
                oAuthController.authorize("Bearer " + tokenB, authReqB);
        assertEquals(200, authResB.getStatusCode().value());
        String codeB = authResB.getBody().getData().get("code");

        OAuthTokenRequest tokenReqB = new OAuthTokenRequest();
        tokenReqB.setGrantType("authorization_code");
        tokenReqB.setCode(codeB);
        tokenReqB.setClientId("cliks-app");
        tokenReqB.setClientSecret("secure-cliks-secret-2026");
        ResponseEntity<ApiResponse<Map<String, Object>>> tokenResB =
                oAuthController.token(tokenReqB, new org.springframework.mock.web.MockHttpServletRequest());
        assertEquals(200, tokenResB.getStatusCode().value());
        String oauthTokenB = String.valueOf(tokenResB.getBody().getData().get("access_token"));

        @SuppressWarnings("unchecked")
        Map<String, Object> tokenUserB = (Map<String, Object>) tokenResB.getBody().getData().get("user");
        assertNotNull(tokenUserB);
        assertEquals("Bob Kapoor", tokenUserB.get("name"));
        assertEquals("Bob Kapoor", tokenUserB.get("fullName"));
        assertEquals("bob@bnxmail.com", tokenUserB.get("email"));
        assertEquals(202L, ((Number) tokenUserB.get("userId")).longValue());
        assertEquals("PUBLIC", tokenUserB.get("accountType"));

        ResponseEntity<ApiResponse<Map<String, Object>>> userinfoResB =
                oAuthController.userInfo("Bearer " + oauthTokenB);
        assertEquals(200, userinfoResB.getStatusCode().value());
        assertEquals("Bob Kapoor", userinfoResB.getBody().getData().get("name"));
        assertEquals("bob@bnxmail.com", userinfoResB.getBody().getData().get("email"));
        assertEquals("PUBLIC", userinfoResB.getBody().getData().get("accountType"));

        // 5. Logout & select Personal Account A again for cliks-app -> succeeds without Business restriction
        OAuthAuthorizeRequest authReqA = new OAuthAuthorizeRequest();
        authReqA.setClientId("cliks-app");
        authReqA.setRedirectUri("https://cliks.beta-softnet.com/");
        authReqA.setState("st-alice-again");
        authReqA.setExpectedUserId(201L);
        ResponseEntity<ApiResponse<Map<String, String>>> authResA =
                oAuthController.authorize("Bearer " + tokenA, authReqA);
        assertEquals(200, authResA.getStatusCode().value());
    }
}
