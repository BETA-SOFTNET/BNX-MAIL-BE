package com.btctech.mailapp.service;

import com.btctech.mailapp.config.DatabaseTableInitializer;
import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.AuthController;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.LoginRequest;
import com.btctech.mailapp.dto.LoginResponseData;
import com.btctech.mailapp.dto.TokenRefreshRequest;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.RefreshToken;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.entity.UserSession;
import com.btctech.mailapp.exception.GlobalExceptionHandler;
import com.btctech.mailapp.repository.AppealRepository;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.ExternalAppSessionRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.PasswordResetTokenRepository;
import com.btctech.mailapp.repository.RefreshTokenRepository;
import com.btctech.mailapp.repository.SystemSettingRepository;
import com.btctech.mailapp.repository.UserRepository;
import jakarta.persistence.Column;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionSystemException;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TokenStorageSchemaAndLoginTest {

    private JwtUtil createJwtUtil() {
        JwtUtil jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "bnxmailSuperSecretKey2026ForTestingJwtGenerationWithHS256Algorithm");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);
        return jwtUtil;
    }

    @Test
    @DisplayName("Generated access and refresh JWT lengths exceed legacy VARCHAR(255) and fit safely within VARCHAR(768)")
    void testGeneratedTokenLengthsAgainstColumnCapacity() throws Exception {
        JwtUtil jwtUtil = createJwtUtil();

        Field refreshTokenColField = RefreshToken.class.getDeclaredField("token");
        Column refreshCol = refreshTokenColField.getAnnotation(Column.class);
        assertNotNull(refreshCol);
        assertEquals(768, refreshCol.length(), "RefreshToken.token length must be 768");
        assertFalse(refreshCol.nullable());
        assertTrue(refreshCol.unique());

        Field userSessionColField = UserSession.class.getDeclaredField("jwtToken");
        Column sessionCol = userSessionColField.getAnnotation(Column.class);
        assertNotNull(sessionCol);
        assertEquals(768, sessionCol.length(), "UserSession.jwtToken length must be 768");
        assertFalse(sessionCol.nullable());
        assertTrue(sessionCol.unique());

        User standardUser = new User();
        standardUser.setId(42L);
        standardUser.setUsername("standarduser");
        standardUser.setEmail("standarduser@bnxmail.com");

        User longEmailUser = new User();
        longEmailUser.setId(999999L);
        longEmailUser.setUsername("very.long.newly.registered.account.name.1234567890");
        longEmailUser.setEmail("very.long.newly.registered.account.name.1234567890@bnxmail.com");

        User parent = new User();
        parent.setId(10L);
        parent.setUsername("enterprise.parent.company.account");

        User subBranchUser = new User();
        subBranchUser.setId(88888L);
        subBranchUser.setUsername("sub.branch.member.sales");
        subBranchUser.setEmail("sub.branch.member.sales@bnxmail.com");
        subBranchUser.setIsSubId(true);
        subBranchUser.setParent(parent);
        subBranchUser.setBranchId(5001L);
        subBranchUser.setBranchName("APAC Enterprise Operations Division");

        int stdAccessLen = jwtUtil.generateTokenForUser(standardUser, standardUser.getEmail()).length();
        int stdRefreshLen = jwtUtil.generateRefreshTokenForUser(standardUser, standardUser.getEmail()).length();
        int longRefreshLen = jwtUtil.generateRefreshTokenForUser(longEmailUser, longEmailUser.getEmail()).length();
        int branchAccessLen = jwtUtil.generateTokenForUser(subBranchUser, subBranchUser.getEmail()).length();

        System.out.printf("Token length measurements (chars): stdAccess=%d, stdRefresh=%d, longRefresh=%d, branchAccess=%d%n",
                stdAccessLen, stdRefreshLen, longRefreshLen, branchAccessLen);

        assertTrue(stdRefreshLen > 255, "Standard refresh JWT exceeds legacy VARCHAR(255) limit");
        assertTrue(stdRefreshLen <= refreshCol.length(), "Standard refresh JWT must fit in RefreshToken.token");
        assertTrue(longRefreshLen <= refreshCol.length(), "Long-email refresh JWT must fit in RefreshToken.token");
        assertTrue(stdAccessLen <= sessionCol.length(), "Standard access JWT must fit in UserSession.jwtToken");
        assertTrue(branchAccessLen <= sessionCol.length(), "Branch sub-account JWT must fit in UserSession.jwtToken");
    }

    @Test
    @DisplayName("DatabaseTableInitializer non-destructively widens legacy VARCHAR(<768) columns without touching >=768 or TEXT")
    void testNonDestructiveSchemaMigration() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        DatabaseTableInitializer initializer = new DatabaseTableInitializer(jdbcTemplate);
        Method ensureMethod = DatabaseTableInitializer.class.getDeclaredMethod(
                "ensureVarcharColumnMinLength", String.class, String.class, int.class);
        ensureMethod.setAccessible(true);

        // Case 1: Legacy VARCHAR(255) -> triggers safe ALTER TABLE MODIFY COLUMN VARCHAR(768) NOT NULL
        when(jdbcTemplate.queryForList(anyString(), eq("refresh_tokens"), eq("token")))
                .thenReturn(List.of(Map.of("DATA_TYPE", "varchar", "CHARACTER_MAXIMUM_LENGTH", 255L)));
        ensureMethod.invoke(initializer, "refresh_tokens", "token", 768);
        verify(jdbcTemplate).execute("ALTER TABLE refresh_tokens MODIFY COLUMN token VARCHAR(768) NOT NULL");

        // Case 2: Already VARCHAR(768) -> no ALTER executed
        when(jdbcTemplate.queryForList(anyString(), eq("user_sessions"), eq("jwt_token")))
                .thenReturn(List.of(Map.of("DATA_TYPE", "varchar", "CHARACTER_MAXIMUM_LENGTH", 768L)));
        ensureMethod.invoke(initializer, "user_sessions", "jwt_token", 768);
        verify(jdbcTemplate, never()).execute(contains("user_sessions"));

        // Case 3: TEXT column -> untouched
        when(jdbcTemplate.queryForList(anyString(), eq("custom_table"), eq("token")))
                .thenReturn(List.of(Map.of("DATA_TYPE", "text", "CHARACTER_MAXIMUM_LENGTH", 65535L)));
        ensureMethod.invoke(initializer, "custom_table", "token", 768);
        verify(jdbcTemplate, never()).execute(contains("custom_table"));
    }

    @Test
    @DisplayName("GlobalExceptionHandler returns sanitized errors without leaking database truncation details")
    void testGlobalExceptionHandlerSanitizesDatabaseErrors() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();

        DataIntegrityViolationException truncationEx = new DataIntegrityViolationException(
                "could not execute statement",
                new RuntimeException("Data truncation: Data too long for column 'token' at row 1")
        );
        ResponseEntity<ApiResponse<Object>> dbRes = handler.handleDataAccessException(truncationEx);
        assertEquals(500, dbRes.getStatusCode().value());
        assertNotNull(dbRes.getBody());
        assertFalse(dbRes.getBody().isSuccess());
        assertFalse(dbRes.getBody().getMessage().contains("Data truncation"));
        assertFalse(dbRes.getBody().getMessage().contains("column 'token'"));

        TransactionSystemException txEx = new TransactionSystemException(
                "Commit failed",
                new RuntimeException("SQL Error: Data too long for column 'token'")
        );
        ResponseEntity<ApiResponse<Object>> txRes = handler.handleTransactionException(txEx);
        assertEquals(500, txRes.getStatusCode().value());
        assertNotNull(txRes.getBody());
        assertFalse(txRes.getBody().getMessage().contains("SQL Error"));
        assertFalse(txRes.getBody().getMessage().contains("column 'token'"));

        ResponseEntity<ApiResponse<Object>> genericRes = handler.handleGenericException(
                new RuntimeException("Internal JDBC URL jdbc:mysql://localhost:3306/mail_app_db"));
        assertEquals(500, genericRes.getStatusCode().value());
        assertNotNull(genericRes.getBody());
        assertFalse(genericRes.getBody().getMessage().contains("jdbc:mysql"));

        ResponseEntity<ApiResponse<Object>> badJsonRes = handler.handleUnreadableMessage(
                new org.springframework.http.converter.HttpMessageNotReadableException(
                        "JSON parse error", new org.springframework.mock.http.MockHttpInputMessage(new byte[0])));
        assertEquals(400, badJsonRes.getStatusCode().value());
        assertNotNull(badJsonRes.getBody());
        assertEquals("Invalid request body format", badJsonRes.getBody().getMessage());
    }

    @Test
    @DisplayName("LoginRequest accepts bare username and untrimmed email while rejecting blanks")
    void testLoginRequestValidationAllowsUsernameAndUntrimmedEmail() {
        jakarta.validation.Validator validator = jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator();

        LoginRequest usernameReq = new LoginRequest();
        usernameReq.setEmail("johndoe123");
        usernameReq.setPassword("Secret123!");
        assertTrue(validator.validate(usernameReq).isEmpty());

        LoginRequest spacedEmailReq = new LoginRequest();
        spacedEmailReq.setEmail("  johndoe123@bnxmail.com  ");
        spacedEmailReq.setPassword("Secret123!");
        assertTrue(validator.validate(spacedEmailReq).isEmpty());

        LoginRequest blankReq = new LoginRequest();
        blankReq.setEmail("   ");
        blankReq.setPassword("");
        assertEquals(2, validator.validate(blankReq).size());
    }

    @Test
    @DisplayName("Login and token refresh succeed for existing and newly registered accounts with strict isolation")
    void testLoginAndTokenRefreshIsolationWithColumnLengthCheck() {
        JwtUtil jwtUtil = createJwtUtil();
        Map<String, RefreshToken> tokenStore = new ConcurrentHashMap<>();
        AtomicLong tokenIdSeq = new AtomicLong(1L);

        RefreshTokenRepository refreshTokenRepo = mock(RefreshTokenRepository.class);
        when(refreshTokenRepo.save(any(RefreshToken.class))).thenAnswer(inv -> {
            RefreshToken rt = inv.getArgument(0);
            // Enforce database VARCHAR(768) constraint in test double
            assertNotNull(rt.getToken());
            assertTrue(rt.getToken().length() <= 768, "Token exceeds 768 char schema limit");
            if (rt.getId() == null) {
                rt.setId(tokenIdSeq.getAndIncrement());
            }
            tokenStore.put(rt.getToken(), rt);
            return rt;
        });
        when(refreshTokenRepo.findByToken(anyString())).thenAnswer(inv ->
                Optional.ofNullable(tokenStore.get((String) inv.getArgument(0))));

        MailboxService mailboxService = mock(MailboxService.class);
        SessionService sessionService = mock(SessionService.class);
        UserService userService = mock(UserService.class);
        UserRepository userRepo = mock(UserRepository.class);
        MailAccountRepository mailAccountRepo = mock(MailAccountRepository.class);
        PasswordResetTokenRepository passwordResetRepo = mock(PasswordResetTokenRepository.class);
        JavaMailSender mailSender = mock(JavaMailSender.class);
        BusinessProfileRepository businessProfileRepo = mock(BusinessProfileRepository.class);
        AppealRepository appealRepo = mock(AppealRepository.class);
        ExternalAppSessionRepository extSessionRepo = mock(ExternalAppSessionRepository.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        SystemSettingRepository settingRepo = mock(SystemSettingRepository.class);
        TwoFactorService twoFactorService = mock(TwoFactorService.class);

        AuthService authService = new AuthService(
                refreshTokenRepo, appealRepo, jwtUtil, mailboxService, sessionService,
                userService, userRepo, mailAccountRepo, passwordResetRepo, mailSender,
                businessProfileRepo, extSessionRepo, messagingTemplate);

        AuthController controller = new AuthController(
                userService, mailboxService, jwtUtil, sessionService, authService,
                twoFactorService, settingRepo, businessProfileRepo, userRepo);

        User existingUser = createUser(101L, "existing.user", "existing.user@bnxmail.com");
        MailAccount existingBox = createMailbox(1001L, existingUser, "existing.user@bnxmail.com");

        User newUser = createUser(202L, "newly.registered.long.account.name", "newly.registered.long.account.name@bnxmail.com");
        MailAccount newBox = createMailbox(2002L, newUser, "newly.registered.long.account.name@bnxmail.com");

        when(settingRepo.findById("maintenance_mode")).thenReturn(Optional.empty());
        when(userService.authenticate("existing.user@bnxmail.com", "SecretA!"))
                .thenReturn(new UserService.LoginResult(existingUser, false));
        when(userService.authenticate("newly.registered.long.account.name@bnxmail.com", "SecretB!"))
                .thenReturn(new UserService.LoginResult(newUser, false));
        when(mailboxService.getUserEmails(101L)).thenReturn(List.of(existingBox));
        when(mailboxService.getUserEmails(202L)).thenReturn(List.of(newBox));
        when(sessionService.getPasswordByUserId(101L)).thenReturn("SecretA!");
        when(sessionService.getPasswordByUserId(202L)).thenReturn("SecretB!");

        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Forwarded-For")).thenReturn(null);
        when(req.getRemoteAddr()).thenReturn("127.0.0.1");
        when(req.getHeader("User-Agent")).thenReturn("JUnit/Test");

        // Login existing user
        LoginRequest loginReqA = new LoginRequest();
        loginReqA.setEmail("existing.user@bnxmail.com");
        loginReqA.setPassword("SecretA!");
        ResponseEntity<?> resA = controller.login(loginReqA, req);
        assertEquals(200, resA.getStatusCode().value());
        @SuppressWarnings("unchecked")
        ApiResponse<LoginResponseData> bodyA = (ApiResponse<LoginResponseData>) resA.getBody();
        assertNotNull(bodyA);
        LoginResponseData dataA = bodyA.getData();
        assertEquals(101L, dataA.getUserId());
        assertEquals("existing.user@bnxmail.com", dataA.getEmail());
        assertEquals(101L, jwtUtil.extractUserId(dataA.getRefreshToken()));
        assertTrue(dataA.getRefreshToken().length() <= 768);

        // Login newly registered user
        LoginRequest loginReqB = new LoginRequest();
        loginReqB.setEmail("newly.registered.long.account.name@bnxmail.com");
        loginReqB.setPassword("SecretB!");
        ResponseEntity<?> resB = controller.login(loginReqB, req);
        assertEquals(200, resB.getStatusCode().value());
        @SuppressWarnings("unchecked")
        ApiResponse<LoginResponseData> bodyB = (ApiResponse<LoginResponseData>) resB.getBody();
        assertNotNull(bodyB);
        LoginResponseData dataB = bodyB.getData();
        assertEquals(202L, dataB.getUserId());
        assertEquals("newly.registered.long.account.name@bnxmail.com", dataB.getEmail());
        assertEquals(202L, jwtUtil.extractUserId(dataB.getRefreshToken()));
        assertTrue(dataB.getRefreshToken().length() <= 768);
        assertNotEquals(dataA.getRefreshToken(), dataB.getRefreshToken());

        // Refresh token for newly registered user preserves exact user & mailbox
        TokenRefreshRequest refreshReq = new TokenRefreshRequest();
        refreshReq.setRefreshToken(dataB.getRefreshToken());
        LoginResponseData refreshedB = authService.refreshToken(refreshReq);
        assertEquals(202L, refreshedB.getUserId());
        assertEquals("newly.registered.long.account.name@bnxmail.com", refreshedB.getEmail());
        assertEquals(202L, jwtUtil.extractUserId(refreshedB.getAccessToken()));
        assertEquals("newly.registered.long.account.name@bnxmail.com", jwtUtil.extractEmail(refreshedB.getAccessToken()));
    }

    private User createUser(Long id, String username, String email) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setEmail(email);
        u.setAccountType(AccountType.PUBLIC);
        u.setActive(true);
        u.setTwoFactorEnabled(false);
        u.setWelcomeEmailSent(true);
        return u;
    }

    private MailAccount createMailbox(Long id, User owner, String email) {
        MailAccount box = new MailAccount();
        box.setId(id);
        box.setUserId(owner.getId());
        box.setEmail(email);
        box.setIsPrimary(true);
        box.setEncryptedPassword("encrypted");
        return box;
    }
}
