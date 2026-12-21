package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtFilter;
import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.LoginResponseData;
import com.btctech.mailapp.dto.TokenRefreshRequest;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.ExternalAppSessionRepository;
import com.btctech.mailapp.repository.RefreshTokenRepository;
import com.btctech.mailapp.repository.SystemSettingRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.service.AuthService;
import com.btctech.mailapp.service.MailReceiveService;
import com.btctech.mailapp.service.MailboxService;
import com.btctech.mailapp.service.RecipientSuggestionService;
import com.btctech.mailapp.service.SessionService;
import com.btctech.mailapp.service.TwoFactorService;
import com.btctech.mailapp.service.UserService;
import jakarta.mail.AuthenticationFailedException;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AuthRefreshAndMailboxErrorIsolationTest {

    private JwtUtil jwtUtil;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "bnxmailSuperSecretKey2026ForTestingJwtGenerationWithHS256Algorithm");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);
    }

    @Test
    @DisplayName("Concurrent access token generations in the same second produce unique JTIs")
    void testUniqueAccessTokenJtiWithinSameSecond() {
        User user = new User();
        user.setId(55L);
        user.setUsername("alice12345");
        user.setEmail("alice12345@bnxmail.com");

        String t1 = jwtUtil.generateTokenForUser(user, "alice12345@bnxmail.com");
        String t2 = jwtUtil.generateTokenForUser(user, "alice12345@bnxmail.com");

        assertNotEquals(t1, t2, "Access tokens issued in the same second must have distinct JTIs");
        assertTrue(t1.length() <= 768 && t2.length() <= 768);
        assertTrue(Boolean.TRUE.equals(jwtUtil.validateToken(t1, "ALICE12345@bnxmail.com")));
    }

    @Test
    @DisplayName("AuthController.refresh distinguishes invalid refresh token (401) from transient server errors (500)")
    void testRefreshErrorCodeSeparation() {
        AuthService authService = mock(AuthService.class);
        AuthController controller = new AuthController(
                mock(UserService.class),
                mock(MailboxService.class),
                jwtUtil,
                mock(SessionService.class),
                authService,
                mock(TwoFactorService.class),
                mock(SystemSettingRepository.class),
                mock(BusinessProfileRepository.class),
                mock(UserRepository.class)
        );

        TokenRefreshRequest req = new TokenRefreshRequest();
        req.setRefreshToken("dummy-refresh-token");

        when(authService.refreshToken(any()))
                .thenThrow(new MailException("Refresh token was expired or revoked. Please log in again."));
        var invalidRes = controller.refresh(req);
        assertEquals(401, invalidRes.getStatusCode().value());
        assertEquals("REFRESH_TOKEN_INVALID", invalidRes.getBody().getErrorCode());

        reset(authService);
        when(authService.refreshToken(any()))
                .thenThrow(new RuntimeException("Transient DB connection pool timeout"));
        var transientRes = controller.refresh(req);
        assertEquals(500, transientRes.getStatusCode().value());
        assertEquals("REFRESH_TEMPORARY_ERROR", transientRes.getBody().getErrorCode());

        reset(authService);
        LoginResponseData okData = LoginResponseData.builder()
                .username("alice12345")
                .email("alice12345@bnxmail.com")
                .accessToken("new-access")
                .refreshToken("new-refresh")
                .build();
        when(authService.refreshToken(any())).thenReturn(okData);
        var okRes = controller.refresh(req);
        assertEquals(200, okRes.getStatusCode().value());
        assertTrue(okRes.getBody().isSuccess());
        assertEquals("new-access", okRes.getBody().getData().getAccessToken());
    }

    @Test
    @DisplayName("JwtFilter writes explicit TOKEN_EXPIRED and SESSION_INVALIDATED errorCodes with CORS headers")
    void testJwtFilterExplicitErrorCodes() throws Exception {
        UserService userService = mock(UserService.class);
        RefreshTokenRepository refreshRepo = mock(RefreshTokenRepository.class);
        JwtFilter filter = new JwtFilter(
                jwtUtil,
                userService,
                mock(SystemSettingRepository.class),
                refreshRepo,
                mock(ExternalAppSessionRepository.class)
        );

        // 1. Expired token
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", -10000L);
        User user = new User();
        user.setId(77L);
        user.setUsername("bob1234567");
        user.setEmail("bob1234567@bnxmail.com");
        user.setActive(true);
        user.setRole("ROLE_USER");
        String expiredJwt = jwtUtil.generateTokenForUser(user, user.getEmail());
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);

        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/mail/inbox");
        req1.addHeader("Origin", "http://localhost:5173");
        req1.addHeader("Authorization", "Bearer " + expiredJwt);
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        FilterChain chain1 = mock(FilterChain.class);

        filter.doFilter(req1, res1, chain1);
        assertEquals(401, res1.getStatus());
        assertEquals("http://localhost:5173", res1.getHeader("Access-Control-Allow-Origin"));
        assertTrue(res1.getContentAsString().contains("TOKEN_EXPIRED"));
        verifyNoInteractions(chain1);

        // 2. Valid JWT but 0 active refresh tokens in DB -> SESSION_INVALIDATED
        String validJwt = jwtUtil.generateTokenForUser(user, user.getEmail());
        when(userService.resolveUserFromClaims(77L, user.getEmail())).thenReturn(user);
        when(refreshRepo.findAllByUserAndRevokedFalse(user)).thenReturn(Collections.emptyList());

        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/mail/sent");
        req2.addHeader("Origin", "http://localhost:5173");
        req2.addHeader("Authorization", "Bearer " + validJwt);
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        FilterChain chain2 = mock(FilterChain.class);

        filter.doFilter(req2, res2, chain2);
        assertEquals(401, res2.getStatus());
        assertTrue(res2.getContentAsString().contains("SESSION_INVALIDATED"));
        verifyNoInteractions(chain2);
    }

    @Test
    @DisplayName("MailReceiveController distinguishes Dovecot IMAP auth failure and missing mailbox session from app session expiry")
    void testMailReceiveControllerDistinguishesMailboxErrors() throws Exception {
        MailReceiveService receiveService = mock(MailReceiveService.class);
        SessionService sessionService = mock(SessionService.class);
        MailboxService mailboxService = mock(MailboxService.class);
        MailReceiveController controller = new MailReceiveController(
                receiveService,
                sessionService,
                mock(RecipientSuggestionService.class),
                mailboxService
        );

        Authentication auth = new UsernamePasswordAuthenticationToken("alice@bnxmail.com", null, Collections.emptyList());
        when(mailboxService.resolveMailboxEmail("alice@bnxmail.com")).thenReturn("alice@bnxmail.com");

        // 1. Missing session password -> MAILBOX_SESSION_MISSING
        when(sessionService.getPasswordFromSession("jwt-1")).thenReturn(null);
        var missingInbox = controller.getInbox(1, 20, null, "Bearer jwt-1", auth);
        assertEquals(401, missingInbox.getStatusCode().value());
        assertEquals("MAILBOX_SESSION_MISSING", missingInbox.getBody().getErrorCode());

        // 2. Dovecot IMAP AuthenticationFailedException -> MAILBOX_AUTH_FAILED
        when(sessionService.getPasswordFromSession("jwt-2")).thenReturn("mailbox-pass");
        when(receiveService.getSent("alice@bnxmail.com", "mailbox-pass", 1, 20))
                .thenThrow(new RuntimeException("IMAP connect error", new AuthenticationFailedException("[AUTHENTICATIONFAILED] Authentication failed.")));
        var imapFailSent = controller.getSent(1, 20, "Bearer jwt-2", auth);
        assertEquals(401, imapFailSent.getStatusCode().value());
        assertEquals("MAILBOX_AUTH_FAILED", imapFailSent.getBody().getErrorCode());
        assertFalse(imapFailSent.getBody().getMessage().toLowerCase().contains("session expired"));
    }

    @Test
    @DisplayName("AuthService.refreshToken handles null expiryDate, missing User entity, duplicate BusinessProfile, and non-refresh token without 500")
    void testRefreshTokenEdgeCasesDoNotCause500() {
        RefreshTokenRepository refreshRepo = mock(RefreshTokenRepository.class);
        UserService userService = mock(UserService.class);
        UserRepository userRepository = mock(UserRepository.class);
        MailboxService mailboxService = mock(MailboxService.class);
        SessionService sessionService = mock(SessionService.class);
        BusinessProfileRepository businessProfileRepository = mock(BusinessProfileRepository.class);
        ExternalAppSessionRepository externalAppSessionRepository = mock(ExternalAppSessionRepository.class);

        AuthService realAuthService = new AuthService(
                refreshRepo,
                mock(com.btctech.mailapp.repository.AppealRepository.class),
                jwtUtil,
                mailboxService,
                sessionService,
                userService,
                userRepository,
                mock(com.btctech.mailapp.repository.MailAccountRepository.class),
                mock(com.btctech.mailapp.repository.PasswordResetTokenRepository.class),
                mock(org.springframework.mail.javamail.JavaMailSender.class),
                businessProfileRepository,
                externalAppSessionRepository,
                mock(org.springframework.messaging.simp.SimpMessagingTemplate.class)
        );

        User businessUser = new User();
        businessUser.setId(88L);
        businessUser.setUsername("biz88");
        businessUser.setEmail("biz88@company.com");
        businessUser.setActive(true);
        businessUser.setAccountType(com.btctech.mailapp.entity.AccountType.BUSINESS);

        String refreshJwt = jwtUtil.generateRefreshTokenForUser(businessUser, businessUser.getEmail());

        // 1. Null expiryDate on DB entity -> treated as expired (MailException -> 401), never NullPointerException (500)
        com.btctech.mailapp.entity.RefreshToken nullExpiryRt = com.btctech.mailapp.entity.RefreshToken.builder()
                .id(1L).user(businessUser).token(refreshJwt).revoked(false).expiryDate(null).build();
        when(refreshRepo.findByToken(refreshJwt)).thenReturn(java.util.Optional.of(nullExpiryRt));
        TokenRefreshRequest req = new TokenRefreshRequest();
        req.setRefreshToken(refreshJwt);
        assertThrows(MailException.class, () -> realAuthService.refreshToken(req));
        verify(refreshRepo, never()).delete(any());

        // 2. Active recent refresh token + duplicate BusinessProfile rows + missing MailAccount save -> succeeds cleanly without 500
        com.btctech.mailapp.entity.RefreshToken validRt = com.btctech.mailapp.entity.RefreshToken.builder()
                .id(2L).user(businessUser).token(refreshJwt).revoked(false)
                .expiryDate(java.time.Instant.now().plusMillis(2592000000L)).build();
        when(refreshRepo.findByToken(refreshJwt)).thenReturn(java.util.Optional.of(validRt));
        when(mailboxService.getUserEmails(88L)).thenReturn(Collections.emptyList());
        when(businessProfileRepository.findByUserId(88L))
                .thenThrow(new org.springframework.dao.IncorrectResultSizeDataAccessException(1, 2));

        LoginResponseData refreshed = realAuthService.refreshToken(req);
        assertNotNull(refreshed.getAccessToken());
        assertEquals(refreshJwt, refreshed.getRefreshToken());
        // Fresh 30-day token should NOT trigger needless UPDATE lock on refresh_tokens
        verify(refreshRepo, never()).save(any());

        // 3. OAuth access token cannot be used as a refresh token -> MailException (401), not 500
        java.util.Map<String, Object> oauthClaims = new java.util.HashMap<>();
        oauthClaims.put("userId", 88L);
        oauthClaims.put("client_id", "cliks-business");
        oauthClaims.put("session_id", 9L);
        oauthClaims.put("token_type", "oauth_access_token");
        String oauthJwt = jwtUtil.generateTokenWithClaims(oauthClaims, "biz88@company.com");
        TokenRefreshRequest oauthReq = new TokenRefreshRequest();
        oauthReq.setRefreshToken(oauthJwt);
        assertThrows(MailException.class, () -> realAuthService.refreshToken(oauthReq));

        // 4. EntityNotFoundException on AuthController.refresh maps to 401 REFRESH_TOKEN_INVALID, not 500
        AuthService throwingService = mock(AuthService.class);
        when(throwingService.refreshToken(any())).thenThrow(new jakarta.persistence.EntityNotFoundException("User gone"));
        AuthController controller = new AuthController(
                userService, mailboxService, jwtUtil, sessionService, throwingService,
                mock(TwoFactorService.class), mock(SystemSettingRepository.class), businessProfileRepository, userRepository
        );
        var entityMissingRes = controller.refresh(req);
        assertEquals(401, entityMissingRes.getStatusCode().value());
        assertEquals("REFRESH_TOKEN_INVALID", entityMissingRes.getBody().getErrorCode());
    }

    @Test
    @DisplayName("AuthController.login avoids outer @Transactional deadlock and redundant mailbox queries for healthy users")
    void testLoginAvoidsOuterTransactionAndDuplicateMailboxQueries() throws Exception {
        java.lang.reflect.Method loginMethod = AuthController.class.getMethod(
                "login",
                com.btctech.mailapp.dto.LoginRequest.class,
                jakarta.servlet.http.HttpServletRequest.class
        );
        assertNull(
                loginMethod.getAnnotation(org.springframework.transaction.annotation.Transactional.class),
                "AuthController.login must not wrap REQUIRES_NEW session creation in an outer @Transactional block"
        );

        UserService userService = mock(UserService.class);
        MailboxService mailboxService = mock(MailboxService.class);
        SessionService sessionService = mock(SessionService.class);
        AuthService authService = mock(AuthService.class);
        SystemSettingRepository sysSettings = mock(SystemSettingRepository.class);
        BusinessProfileRepository bpRepo = mock(BusinessProfileRepository.class);
        UserRepository userRepo = mock(UserRepository.class);

        AuthController controller = new AuthController(
                userService, mailboxService, jwtUtil, sessionService, authService,
                mock(TwoFactorService.class), sysSettings, bpRepo, userRepo
        );

        User healthyUser = new User();
        healthyUser.setId(404L);
        healthyUser.setUsername("fastuser");
        healthyUser.setEmail("fastuser@bnxmail.com");
        healthyUser.setActive(true);
        healthyUser.setWelcomeEmailSent(true);
        healthyUser.setTwoFactorEnabled(false);

        com.btctech.mailapp.entity.MailAccount healthyBox = new com.btctech.mailapp.entity.MailAccount();
        healthyBox.setId(909L);
        healthyBox.setUserId(404L);
        healthyBox.setEmail("fastuser@bnxmail.com");
        healthyBox.setActive(true);
        healthyBox.setIsPrimary(true);
        healthyBox.setDomainId(2L);
        healthyBox.setMaildirPath("/var/mail/vmail/bnxmail.com/fastuser");
        healthyBox.setEncryptedPassword("ENC_PW");

        when(sysSettings.findById("maintenance_mode")).thenReturn(java.util.Optional.empty());
        when(userService.authenticate("fastuser@bnxmail.com", "Secret!123"))
                .thenReturn(new UserService.LoginResult(healthyUser, false, null));
        when(mailboxService.getUserEmails(404L)).thenReturn(java.util.List.of(healthyBox));
        when(authService.createRefreshToken(eq(healthyUser), any(), any())).thenReturn("refresh-fast");
        when(authService.buildLoginResponse(eq(healthyUser), eq(false), anyString(), eq("refresh-fast"), eq(java.util.List.of(healthyBox))))
                .thenReturn(LoginResponseData.builder()
                        .userId(404L)
                        .email("fastuser@bnxmail.com")
                        .accessToken("access-fast")
                        .refreshToken("refresh-fast")
                        .build());

        com.btctech.mailapp.dto.LoginRequest req = new com.btctech.mailapp.dto.LoginRequest();
        req.setEmail("fastuser@bnxmail.com");
        req.setPassword("Secret!123");

        MockHttpServletRequest httpReq = new MockHttpServletRequest();
        httpReq.setRemoteAddr("127.0.0.1");

        var res = controller.login(req, httpReq);
        assertEquals(200, res.getStatusCode().value());

        verify(mailboxService, times(1)).getUserEmails(404L);
        verify(mailboxService, never()).provisionPrimaryMailboxForUser(any(), any(), any(), anyBoolean());
        verify(authService, times(1)).buildLoginResponse(
                eq(healthyUser), eq(false), anyString(), eq("refresh-fast"), eq(java.util.List.of(healthyBox))
        );
    }
}
