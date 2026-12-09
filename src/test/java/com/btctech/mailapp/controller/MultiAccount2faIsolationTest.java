package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.LoginRequest;
import com.btctech.mailapp.dto.LoginResponseData;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.RefreshToken;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.SystemSettingRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.service.AuthService;
import com.btctech.mailapp.service.MailboxService;
import com.btctech.mailapp.service.SessionService;
import com.btctech.mailapp.service.TwoFactorService;
import com.btctech.mailapp.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MultiAccount2faIsolationTest {

    private JwtUtil jwtUtil;
    private UserService userService;
    private MailboxService mailboxService;
    private SessionService sessionService;
    private AuthService authService;
    private TwoFactorService twoFactorService;
    private UserRepository userRepository;
    private AuthController authController;

    private User accountA;
    private User accountB;

    @BeforeEach
    void setUp() throws Exception {
        jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "test_multi_account_2fa_isolation_secret_key_123456");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);

        userService = mock(UserService.class);
        mailboxService = mock(MailboxService.class);
        sessionService = mock(SessionService.class);
        authService = mock(AuthService.class);
        twoFactorService = mock(TwoFactorService.class);
        userRepository = mock(UserRepository.class);
        SystemSettingRepository settingRepo = mock(SystemSettingRepository.class);
        when(settingRepo.findById(anyString())).thenReturn(Optional.empty());

        authController = new AuthController(
                userService,
                mailboxService,
                jwtUtil,
                sessionService,
                authService,
                twoFactorService,
                settingRepo,
                mock(BusinessProfileRepository.class),
                userRepository
        );

        accountA = new User();
        accountA.setId(101L);
        accountA.setUsername("alice");
        accountA.setEmail("alice@bnxmail.com");
        accountA.setActive(true);
        accountA.setTwoFactorEnabled(true);
        accountA.setWelcomeEmailSent(true);
        accountA.setAccountType(AccountType.PUBLIC);

        accountB = new User();
        accountB.setId(202L);
        accountB.setUsername("bob");
        accountB.setEmail("bob@bnxmail.com");
        accountB.setActive(true);
        accountB.setTwoFactorEnabled(true);
        accountB.setWelcomeEmailSent(true);
        accountB.setAccountType(AccountType.BUSINESS);

        when(sessionService.encrypt(anyString())).thenAnswer(inv -> "ENC:" + inv.getArgument(0));
        when(sessionService.decrypt(anyString())).thenAnswer(inv -> {
            String raw = inv.getArgument(0);
            return raw != null && raw.startsWith("ENC:") ? raw.substring(4) : raw;
        });
    }

    @Test
    @DisplayName("2FA challenge tempToken binds userId and completes login for Account B without crossing to Account A")
    void test2faTempTokenBindsUserIdStrictly() throws Exception {
        LoginRequest reqB = new LoginRequest();
        reqB.setEmail("bob@bnxmail.com");
        reqB.setPassword("BobPass!1");

        when(userService.authenticate("bob@bnxmail.com", "BobPass!1"))
                .thenReturn(new UserService.LoginResult(accountB, false));

        MockHttpServletRequest httpReq = new MockHttpServletRequest();
        httpReq.setRemoteAddr("127.0.0.1");
        httpReq.addHeader("User-Agent", "Chrome");

        ResponseEntity<?> loginRes = authController.login(reqB, httpReq);
        assertEquals(200, loginRes.getStatusCode().value());

        @SuppressWarnings("unchecked")
        ApiResponse<Map<String, Object>> loginBody = (ApiResponse<Map<String, Object>>) loginRes.getBody();
        assertNotNull(loginBody);
        String tempToken = (String) loginBody.getData().get("tempToken");
        assertNotNull(tempToken);
        assertEquals(202L, jwtUtil.extractUserId(tempToken));
        assertEquals("2fa_challenge", jwtUtil.extractAllClaims(tempToken).get("purpose"));

        MailAccount bobBox = new MailAccount();
        bobBox.setId(2002L);
        bobBox.setEmail("bob@bnxmail.com");
        bobBox.setIsPrimary(true);
        when(userService.resolveUserFromClaims(202L, "bob@bnxmail.com")).thenReturn(accountB);
        when(twoFactorService.verifyCode(accountB, "123456")).thenReturn(true);
        when(mailboxService.getUserEmails(202L)).thenReturn(List.of(bobBox));
        when(authService.createRefreshToken(eq(accountB), any(), any())).thenReturn("refresh-b");
        when(authService.buildLoginResponse(eq(accountB), eq(false), anyString(), eq("refresh-b")))
                .thenAnswer(inv -> LoginResponseData.builder()
                        .userId(202L)
                        .email("bob@bnxmail.com")
                        .username("bob")
                        .accessToken(inv.getArgument(2))
                        .refreshToken("refresh-b")
                        .build());

        ResponseEntity<?> twoFaRes = authController.verifyLogin2fa(
                Map.of("tempToken", tempToken, "code", "123456"), httpReq);
        assertEquals(200, twoFaRes.getStatusCode().value());

        @SuppressWarnings("unchecked")
        ApiResponse<LoginResponseData> twoFaBody = (ApiResponse<LoginResponseData>) twoFaRes.getBody();
        assertNotNull(twoFaBody);
        assertEquals(202L, twoFaBody.getData().getUserId());
        assertEquals("bob@bnxmail.com", twoFaBody.getData().getEmail());
        assertEquals(202L, jwtUtil.extractUserId(twoFaBody.getData().getAccessToken()));

        // A wrong/non-challenge token cannot be substituted into /login/2fa
        String regularTokenForA = jwtUtil.generateTokenForUser(accountA, "alice@bnxmail.com");
        ResponseEntity<?> forgedRes = authController.verifyLogin2fa(
                Map.of("tempToken", regularTokenForA, "code", "123456"), httpReq);
        assertEquals(401, forgedRes.getStatusCode().value());
    }
}
