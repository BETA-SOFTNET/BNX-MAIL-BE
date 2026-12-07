package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtFilter;
import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.OAuthController;
import com.btctech.mailapp.dto.ExternalSessionResponse;
import com.btctech.mailapp.dto.TokenRefreshRequest;
import com.btctech.mailapp.entity.ClientApp;
import com.btctech.mailapp.entity.ExternalAppSession;
import com.btctech.mailapp.entity.RefreshToken;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.*;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExternalSessionRevocationTest {

    private JwtUtil jwtUtil;
    private UserRepository userRepository;
    private UserService userService;
    private ExternalAppSessionRepository externalAppSessionRepository;
    private ClientAppRepository clientAppRepository;
    private RefreshTokenRepository refreshTokenRepository;
    private SimpMessagingTemplate messagingTemplate;
    private OAuthRevocationSseService sseService;
    private OAuthService oAuthService;
    private AuthService authService;
    private JwtFilter jwtFilter;
    private OAuthController oAuthController;

    private User testUser;
    private ClientApp bitToolClient;
    private ClientApp betaWebsiteClient;
    private MailAccountRepository mailAccountRepository;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "test_secret_key_for_oauth_revocation_1234567890");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);

        userRepository = mock(UserRepository.class);
        userService = mock(UserService.class);
        externalAppSessionRepository = mock(ExternalAppSessionRepository.class);
        clientAppRepository = mock(ClientAppRepository.class);
        refreshTokenRepository = mock(RefreshTokenRepository.class);
        messagingTemplate = mock(SimpMessagingTemplate.class);
        sseService = spy(new OAuthRevocationSseService());

        oAuthService = new OAuthService(clientAppRepository, userRepository, externalAppSessionRepository, jwtUtil);
        mailAccountRepository = mock(MailAccountRepository.class);
        oAuthService.setMailAccountRepository(mailAccountRepository);

        authService = new AuthService(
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
                messagingTemplate
        );
        ReflectionTestUtils.setField(authService, "oAuthRevocationSseService", sseService);
        ReflectionTestUtils.setField(authService, "oAuthService", oAuthService);

        jwtFilter = new JwtFilter(
                jwtUtil,
                userService,
                mock(SystemSettingRepository.class),
                refreshTokenRepository,
                externalAppSessionRepository
        );

        oAuthController = new OAuthController(
                oAuthService,
                jwtUtil,
                externalAppSessionRepository,
                authService,
                userService
        );
        ReflectionTestUtils.setField(oAuthController, "oAuthRevocationSseService", sseService);

        testUser = new User();
        testUser.setId(501L);
        testUser.setUsername("edgeuser");
        testUser.setEmail("edgeuser@bnxmail.com");
        testUser.setActive(true);
        testUser.setRole("ROLE_USER");

        bitToolClient = ClientApp.builder()
                .id(1L)
                .clientId("bit-tool")
                .clientSecret("bit-secret")
                .appName("Bit Tool")
                .redirectUri("https://app2.bit-tool.com/auth")
                .build();

        betaWebsiteClient = ClientApp.builder()
                .id(2L)
                .clientId("beta_website")
                .clientSecret("beta-secret")
                .appName("Beta Website")
                .redirectUri("https://beta-softnet.com/auth")
                .build();

        when(userRepository.findById(501L)).thenReturn(Optional.of(testUser));
        when(userRepository.findByEmail("edgeuser@bnxmail.com")).thenReturn(Optional.of(testUser));
        when(userService.resolveUserFromClaims(eq(501L), eq("edgeuser@bnxmail.com"))).thenReturn(testUser);
        when(userService.getUserByEmailOrUsername("edgeuser@bnxmail.com")).thenReturn(testUser);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private String issueOAuthToken(ExternalAppSession session) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", testUser.getId());
        claims.put("app_name", session.getClientApp().getAppName());
        claims.put("client_id", session.getClientApp().getClientId());
        claims.put("session_id", session.getId());
        claims.put("jti", session.getTokenJti());
        claims.put("token_type", "oauth_access_token");
        return jwtUtil.generateTokenWithClaims(claims, testUser.getEmail());
    }

    @Test
    @DisplayName("Revoking Bit Tool invalidates all sibling sessions, broadcasts WebSocket + SSE, and leaves Beta Website active")
    void testRevokeExternalSessionCrossBrowserAndIsolation() {
        ExternalAppSession bitEdge = ExternalAppSession.builder()
                .id(11L).user(testUser).clientApp(bitToolClient).revoked(false).tokenJti("jti-bit-edge").build();
        ExternalAppSession bitChrome = ExternalAppSession.builder()
                .id(12L).user(testUser).clientApp(bitToolClient).revoked(false).tokenJti("jti-bit-chrome").build();
        ExternalAppSession betaSession = ExternalAppSession.builder()
                .id(21L).user(testUser).clientApp(betaWebsiteClient).revoked(false).tokenJti("jti-beta").build();

        when(externalAppSessionRepository.findById(11L)).thenReturn(Optional.of(bitEdge));
        when(externalAppSessionRepository.findById(12L)).thenReturn(Optional.of(bitChrome));
        when(externalAppSessionRepository.findById(21L)).thenReturn(Optional.of(betaSession));
        when(externalAppSessionRepository.findActiveByUserAndClientId(testUser, "bit-tool"))
                .thenReturn(List.of(bitEdge, bitChrome));
        when(externalAppSessionRepository.findActiveByUserOrderByLoggedInAtDesc(testUser))
                .thenAnswer(inv -> {
                    List<ExternalAppSession> list = new ArrayList<>();
                    if (!Boolean.TRUE.equals(bitEdge.getRevoked())) list.add(bitEdge);
                    if (!Boolean.TRUE.equals(bitChrome.getRevoked())) list.add(bitChrome);
                    if (!Boolean.TRUE.equals(betaSession.getRevoked())) list.add(betaSession);
                    return list;
                });

        // Subscribe Bit Tool in Edge + Beta Website in Chrome to SSE
        SseEmitter bitEmitter = sseService.subscribe(testUser.getId(), "bit-tool", 11L, testUser.getEmail());
        SseEmitter betaEmitter = sseService.subscribe(testUser.getId(), "beta_website", 21L, testUser.getEmail());
        assertNotNull(bitEmitter);
        assertNotNull(betaEmitter);
        assertEquals(2, sseService.getActiveSubscriberCount());

        // Seed pending OAuth auth code for Bit Tool and verify it gets purged upon revocation
        when(clientAppRepository.findByClientId("bit-tool")).thenReturn(Optional.of(bitToolClient));
        String pendingCode = oAuthService.generateAuthorizationCode("bit-tool", "https://app2.bit-tool.com/auth", testUser.getEmail());

        authService.revokeExternalSession(11L, testUser);

        assertTrue(Boolean.TRUE.equals(bitEdge.getRevoked()));
        assertTrue(Boolean.TRUE.equals(bitChrome.getRevoked()));
        assertFalse(Boolean.TRUE.equals(betaSession.getRevoked()));

        // Pending auth code invalidated
        assertThrows(RuntimeException.class, () ->
                oAuthService.exchangeCodeForToken(pendingCode, "bit-tool", "bit-secret", "1.2.3.4", "Edge"));

        // Active list now only shows Beta Website
        List<ExternalSessionResponse> activeApps = authService.getExternalSessions(testUser);
        assertEquals(1, activeApps.size());
        assertEquals("beta_website", activeApps.get(0).getClientId());

        // WebSocket broadcast invoked for Bit Tool sessions with exact revocation message
        verify(messagingTemplate, atLeastOnce()).convertAndSend(eq("/topic/client/bit-tool/session-revocation"), any(Map.class));
        verify(messagingTemplate, never()).convertAndSend(eq("/topic/client/beta_website/session-revocation"), any(Map.class));

        // SSE Bit Tool subscriber completed/removed; Beta Website subscriber stays active
        verify(sseService).broadcastRevocation(eq(501L), eq("bit-tool"), eq(11L), eq("Bit Tool"), eq(testUser.getEmail()),
                eq(OAuthService.REVOKED_ACCESS_MESSAGE));
        assertEquals(1, sseService.getActiveSubscriberCount());
    }

    @Test
    @DisplayName("Revoked Bit Tool access token is rejected with 401 by JwtFilter, /check-session, /introspect, /userinfo, and /refresh")
    void testRevokedTokenRejectedAcrossAllEndpoints() throws Exception {
        ExternalAppSession revokedBitSession = ExternalAppSession.builder()
                .id(11L).user(testUser).clientApp(bitToolClient).revoked(true).tokenJti("jti-bit-revoked").build();
        ExternalAppSession activeBetaSession = ExternalAppSession.builder()
                .id(21L).user(testUser).clientApp(betaWebsiteClient).revoked(false).tokenJti("jti-beta-active").build();

        when(externalAppSessionRepository.findById(11L)).thenReturn(Optional.of(revokedBitSession));
        when(externalAppSessionRepository.findById(21L)).thenReturn(Optional.of(activeBetaSession));
        when(externalAppSessionRepository.findByTokenJti("jti-bit-revoked")).thenReturn(Optional.of(revokedBitSession));
        when(externalAppSessionRepository.findByTokenJti("jti-beta-active")).thenReturn(Optional.of(activeBetaSession));

        String revokedBitToken = issueOAuthToken(revokedBitSession);
        String activeBetaToken = issueOAuthToken(activeBetaSession);

        // 1. Protected API request via JwtFilter
        MockHttpServletRequest reqBit = new MockHttpServletRequest("GET", "/api/emails/list");
        reqBit.addHeader("Authorization", "Bearer " + revokedBitToken);
        MockHttpServletResponse resBit = new MockHttpServletResponse();
        FilterChain chainBit = mock(FilterChain.class);
        jwtFilter.doFilter(reqBit, resBit, chainBit);
        assertEquals(401, resBit.getStatus());
        assertTrue(resBit.getContentAsString().contains("SESSION_REVOKED"));
        assertTrue(resBit.getContentAsString().contains(OAuthService.REVOKED_ACCESS_MESSAGE));
        verifyNoInteractions(chainBit);

        // Beta Website remains unaffected
        SecurityContextHolder.clearContext();
        MockHttpServletRequest reqBeta = new MockHttpServletRequest("GET", "/api/emails/list");
        reqBeta.addHeader("Authorization", "Bearer " + activeBetaToken);
        MockHttpServletResponse resBeta = new MockHttpServletResponse();
        FilterChain chainBeta = mock(FilterChain.class);
        jwtFilter.doFilter(reqBeta, resBeta, chainBeta);
        assertEquals(200, resBeta.getStatus());
        verify(chainBeta, times(1)).doFilter(reqBeta, resBeta);

        // 2. /api/oauth/check-session
        ResponseEntity<?> checkRes = oAuthController.checkSession("Bearer " + revokedBitToken);
        assertEquals(401, checkRes.getStatusCode().value());

        // 3. /api/oauth/introspect
        ResponseEntity<Map<String, Object>> introspectRes = oAuthController.introspect(Map.of("token", revokedBitToken), null);
        assertEquals(Boolean.FALSE, introspectRes.getBody().get("active"));
        assertEquals("session_revoked", introspectRes.getBody().get("error"));
        assertEquals(OAuthService.REVOKED_ACCESS_MESSAGE, introspectRes.getBody().get("message"));

        // 4. /api/oauth/userinfo
        ResponseEntity<?> userinfoRes = oAuthController.userInfo("Bearer " + revokedBitToken);
        assertEquals(401, userinfoRes.getStatusCode().value());

        // 5. /api/auth/refresh rejects client-scoped revoked token while leaving normal refresh untouched
        TokenRefreshRequest refreshReq = new TokenRefreshRequest();
        refreshReq.setRefreshToken(revokedBitToken);
        MailException refreshEx = assertThrows(MailException.class, () -> authService.refreshToken(refreshReq));
        assertEquals(OAuthService.REVOKED_ACCESS_MESSAGE, refreshEx.getMessage());

        // Normal user refresh token still works
        String primaryRefresh = jwtUtil.generateRefreshTokenForUser(testUser, testUser.getEmail());
        RefreshToken rtEntity = RefreshToken.builder().id(99L).user(testUser).token(primaryRefresh).revoked(false)
                .expiryDate(Instant.now().plusSeconds(3600)).build();
        when(refreshTokenRepository.findByToken(primaryRefresh)).thenReturn(Optional.of(rtEntity));
        TokenRefreshRequest validRefreshReq = new TokenRefreshRequest();
        validRefreshReq.setRefreshToken(primaryRefresh);
        assertNotNull(authService.refreshToken(validRefreshReq).getAccessToken());
    }

    @Test
    @DisplayName("Fresh beta_website OAuth exchange succeeds on /api/users/me even after prior revocation and supports mailbox alias")
    void testFreshBetaWebsiteSsoSucceedsAfterPriorRevocationAndAlias() throws Exception {
        // Prior revoked Beta Website session in DB
        ExternalAppSession priorRevoked = ExternalAppSession.builder()
                .id(31L).user(testUser).clientApp(betaWebsiteClient).revoked(true).tokenJti("jti-beta-old").build();
        when(externalAppSessionRepository.findById(31L)).thenReturn(Optional.of(priorRevoked));
        when(externalAppSessionRepository.findByTokenJti("jti-beta-old")).thenReturn(Optional.of(priorRevoked));

        // Alias email maps to testUser via MailAccountRepository + UserService
        String aliasEmail = "alice.alias@bnxmail.com";
        com.btctech.mailapp.entity.MailAccount aliasMailbox = new com.btctech.mailapp.entity.MailAccount();
        aliasMailbox.setId(77L);
        aliasMailbox.setEmail(aliasEmail);
        aliasMailbox.setUserId(testUser.getId());
        aliasMailbox.setIsPrimary(false);
        when(userRepository.findByEmail(aliasEmail)).thenReturn(Optional.empty());
        when(userRepository.findByUsername(aliasEmail)).thenReturn(Optional.empty());
        when(mailAccountRepository.findByEmail(aliasEmail)).thenReturn(Optional.of(aliasMailbox));
        when(userRepository.findById(testUser.getId())).thenReturn(Optional.of(testUser));
        when(userService.resolveUserFromClaims(eq(501L), eq(aliasEmail))).thenReturn(testUser);

        // New fresh OAuth session saved on token exchange
        when(externalAppSessionRepository.save(any(ExternalAppSession.class))).thenAnswer(inv -> {
            ExternalAppSession s = inv.getArgument(0);
            s.setId(32L);
            return s;
        });

        when(clientAppRepository.findByClientId("beta_website")).thenReturn(Optional.of(betaWebsiteClient));

        String code = oAuthService.generateAuthorizationCode("beta_website", "https://beta-softnet.com/auth", aliasEmail);
        String freshToken = oAuthService.exchangeCodeForToken(
                code, "beta_website", "beta-secret", "127.0.0.1", "Chrome");

        var freshClaims = jwtUtil.extractAllClaims(freshToken);
        String freshJti = String.valueOf(freshClaims.get("jti"));
        ExternalAppSession freshSession = ExternalAppSession.builder()
                .id(32L).user(testUser).clientApp(betaWebsiteClient).revoked(false).tokenJti(freshJti).build();
        when(externalAppSessionRepository.findById(32L)).thenReturn(Optional.of(freshSession));
        when(externalAppSessionRepository.findByTokenJti(freshJti)).thenReturn(Optional.of(freshSession));

        // Prior revoked Beta Website token still fails with SESSION_REVOKED
        String staleRevokedToken = issueOAuthToken(priorRevoked);
        MockHttpServletRequest staleReq = new MockHttpServletRequest("GET", "/api/users/me");
        staleReq.addHeader("Authorization", "Bearer " + staleRevokedToken);
        MockHttpServletResponse staleRes = new MockHttpServletResponse();
        FilterChain staleChain = mock(FilterChain.class);
        jwtFilter.doFilter(staleReq, staleRes, staleChain);
        assertEquals(401, staleRes.getStatus());
        assertTrue(staleRes.getContentAsString().contains("SESSION_REVOKED"));
        verifyNoInteractions(staleChain);

        // Fresh token passes JwtFilter on GET /api/users/me
        SecurityContextHolder.clearContext();
        MockHttpServletRequest freshReq = new MockHttpServletRequest("GET", "/api/users/me");
        freshReq.addHeader("Authorization", "Bearer " + freshToken);
        MockHttpServletResponse freshRes = new MockHttpServletResponse();
        FilterChain freshChain = mock(FilterChain.class);
        jwtFilter.doFilter(freshReq, freshRes, freshChain);
        assertEquals(200, freshRes.getStatus());
        verify(freshChain, times(1)).doFilter(freshReq, freshRes);
    }
}
