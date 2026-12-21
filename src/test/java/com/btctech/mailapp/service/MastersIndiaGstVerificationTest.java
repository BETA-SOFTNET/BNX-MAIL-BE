package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.VerificationController;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.mastersindia.MastersIndiaGstResponse;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.BusinessProfile;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.GstVerificationException;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.VerificationSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class MastersIndiaGstVerificationTest {

    private RestTemplate restTemplate;
    private MockRestServiceServer mockServer;
    private MastersIndiaGstService gstService;

    private CashfreeService cashfreeService;
    private VerificationSessionRepository sessionRepository;
    private MailboxService mailboxService;
    private UserRepository userRepository;
    private BusinessProfileRepository businessProfileRepository;
    private VerificationService verificationService;

    private UserService userService;
    private JwtUtil jwtUtil;
    private VerificationController verificationController;

    private static final String BASE_URL = "https://mock.mastersindia.local";

    @BeforeEach
    void setUp() {
        restTemplate = new RestTemplate();
        mockServer = MockRestServiceServer.createServer(restTemplate);
        gstService = new MastersIndiaGstService(
                restTemplate,
                BASE_URL,
                "test-client-id",
                "test-client-secret",
                "test-user",
                "test-pass"
        );

        cashfreeService = mock(CashfreeService.class);
        sessionRepository = mock(VerificationSessionRepository.class);
        mailboxService = mock(MailboxService.class);
        userRepository = mock(UserRepository.class);
        businessProfileRepository = mock(BusinessProfileRepository.class);
        verificationService = new VerificationService(
                cashfreeService,
                sessionRepository,
                mailboxService,
                gstService,
                userRepository,
                businessProfileRepository
        );

        userService = mock(UserService.class);
        jwtUtil = mock(JwtUtil.class);
        verificationController = new VerificationController(verificationService, userService, jwtUtil);
    }

    @Test
    @DisplayName("Successful Masters India authentication caches token and verifies active GSTIN")
    void successfulAuthAndVerificationCachesToken() {
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(
                        "{\"access_token\":\"mi-tok-1\",\"expires_in\":14400,\"token_type\":\"Bearer\"}",
                        MediaType.APPLICATION_JSON));

        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=22AAAAA0000A1Z5"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer mi-tok-1"))
                .andExpect(header("client_id", "test-client-id"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"22AAAAA0000A1Z5\",\"lgnm\":\"Acme Corp\",\"dty\":\"Regular\",\"sts\":\"Active\",\"pradr\":{\"addr\":{\"city\":\"Bengaluru\",\"stcd\":\"Karnataka\",\"pncd\":\"560001\"}}}}",
                        MediaType.APPLICATION_JSON));

        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=27BBBBB0000B1Z6"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer mi-tok-1"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"27BBBBB0000B1Z6\",\"lgnm\":\"Beta LLP\",\"sts\":\"Active\"}}",
                        MediaType.APPLICATION_JSON));

        MastersIndiaGstResponse first = gstService.verifyGstin("  22aaaaa0000a1z5 ");
        MastersIndiaGstResponse second = gstService.verifyGstin("27BBBBB0000B1Z6");

        assertNotNull(first.getData());
        assertEquals("Active", first.getData().getSts());
        assertEquals("Acme Corp", first.getData().getLgnm());
        assertEquals("Active", second.getData().getSts());
        mockServer.verify();
    }

    @Test
    @DisplayName("Null or missing expires_in / access_token in auth DTO fails safely without NullPointerException")
    void nullOrMissingAuthFieldsFailSafelyWithoutNpe() {
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withSuccess(
                        "{\"access_token\":null,\"expires_in\":null,\"token_type\":\"Bearer\"}",
                        MediaType.APPLICATION_JSON));

        GstVerificationException missingBoth = assertThrows(
                GstVerificationException.class,
                () -> gstService.verifyGstin("22AAAAA0000A1Z5")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, missingBoth.getStatus());
        assertFalse(missingBoth.getMessage().contains("longValue"));
        assertFalse(missingBoth.getMessage().contains("NullPointerException"));

        mockServer.verify();
        mockServer.reset();

        // Non-null access_token with null expires_in must NOT invent an arbitrary TTL
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withSuccess(
                        "{\"access_token\":\"mi-partial-tok\",\"expires_in\":null}",
                        MediaType.APPLICATION_JSON));

        GstVerificationException nullExpiry = assertThrows(
                GstVerificationException.class,
                () -> gstService.verifyGstin("22AAAAA0000A1Z5")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, nullExpiry.getStatus());
        assertFalse(nullExpiry.getMessage().contains("mi-partial-tok"));
        mockServer.verify();
    }

    @Test
    @DisplayName("Authentication failure (401 or error payload) returns 503 without leaking credentials or Java exceptions")
    void authenticationFailureReturnsSafeServiceError() {
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .body("{\"error\":\"invalid_client\",\"error_description\":\"Bad secret test-client-secret\"}")
                        .contentType(MediaType.APPLICATION_JSON));

        GstVerificationException ex = assertThrows(
                GstVerificationException.class,
                () -> gstService.verifyGstin("22AAAAA0000A1Z5")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatus());
        assertEquals(MastersIndiaGstService.MSG_SERVICE_UNAVAILABLE, ex.getMessage());
        assertFalse(ex.getMessage().contains("test-client-secret"));
        mockServer.verify();
    }

    @Test
    @DisplayName("Expired cached Masters India token triggers single re-authentication and retries GSTIN search")
    void expiredCachedTokenRefreshesOnceAndSucceeds() {
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withSuccess(
                        "{\"access_token\":\"stale-mi-tok\",\"expires_in\":14400}",
                        MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=22AAAAA0000A1Z5"))
                .andExpect(header("Authorization", "Bearer stale-mi-tok"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withSuccess(
                        "{\"access_token\":\"fresh-mi-tok\",\"expires_in\":14400}",
                        MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=22AAAAA0000A1Z5"))
                .andExpect(header("Authorization", "Bearer fresh-mi-tok"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"22AAAAA0000A1Z5\",\"lgnm\":\"Acme Corp\",\"sts\":\"Active\"}}",
                        MediaType.APPLICATION_JSON));

        MastersIndiaGstResponse response = gstService.verifyGstin("22AAAAA0000A1Z5");
        assertEquals("Active", response.getData().getSts());
        mockServer.verify();
    }

    @Test
    @DisplayName("Invalid GSTIN format rejects immediately and external service outage returns 503 safely")
    void invalidGstinAndServiceOutageBehavior() {
        GstVerificationException invalidFormat = assertThrows(
                GstVerificationException.class,
                () -> gstService.verifyGstin("INVALID123")
        );
        assertEquals(HttpStatus.BAD_REQUEST, invalidFormat.getStatus());
        assertEquals(MastersIndiaGstService.MSG_INVALID_GSTIN, invalidFormat.getMessage());

        // Network outage during auth call
        RestTemplate failingTemplate = mock(RestTemplate.class);
        when(failingTemplate.postForEntity(anyString(), any(), eq(String.class)))
                .thenThrow(new ResourceAccessException("Connection timed out"));
        MastersIndiaGstService outageService = new MastersIndiaGstService(
                failingTemplate, BASE_URL, "cid", "csec", "usr", "pwd");

        GstVerificationException outageEx = assertThrows(
                GstVerificationException.class,
                () -> outageService.verifyGstin("22AAAAA0000A1Z5")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, outageEx.getStatus());
        assertEquals(MastersIndiaGstService.MSG_SERVICE_UNAVAILABLE, outageEx.getMessage());
        assertFalse(outageEx.getMessage().contains("ResourceAccessException"));

        // Missing configuration check
        MastersIndiaGstService unconfigured = new MastersIndiaGstService(restTemplate, BASE_URL, "", "", "", "");
        GstVerificationException uncfgEx = assertThrows(
                GstVerificationException.class,
                () -> unconfigured.verifyGstin("22AAAAA0000A1Z5")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, uncfgEx.getStatus());
        mockServer.verify();
    }

    @Test
    @DisplayName("Controller promotes business account on active GSTIN and preserves account state on failure")
    void controllerPromotesBusinessAccountOnSuccessAndLeavesUnchangedOnFailure() {
        User businessUser = new User();
        businessUser.setId(42L);
        businessUser.setUsername("bizowner");
        businessUser.setEmail("biz@bnxmail.com");
        businessUser.setAccountType(AccountType.BUSINESS);

        when(jwtUtil.extractEmail("valid-jwt")).thenReturn("biz@bnxmail.com");
        when(jwtUtil.extractUserId("valid-jwt")).thenReturn(42L);
        when(userService.resolveUserFromClaims(42L, "biz@bnxmail.com")).thenReturn(businessUser);
        when(userRepository.findById(42L)).thenReturn(Optional.of(businessUser));
        when(userRepository.findByGstin("22AAAAA0000A1Z5")).thenReturn(Optional.empty());
        when(businessProfileRepository.findByUserId(42L)).thenReturn(Optional.of(new BusinessProfile()));

        // Failed auth call first: returns 503 with safe error and does NOT upgrade or save user/profile
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withSuccess("{\"error\":true,\"message\":\"Invalid credentials\"}", MediaType.APPLICATION_JSON));

        ResponseEntity<ApiResponse<String>> failResp = verificationController.verifyGstAndPromote(
                605L,
                Map.of("gstin", "22aaaaa0000a1z5"),
                "Bearer valid-jwt"
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failResp.getStatusCode());
        assertNotNull(failResp.getBody());
        assertFalse(failResp.getBody().isSuccess());
        assertEquals(MastersIndiaGstService.MSG_SERVICE_UNAVAILABLE, failResp.getBody().getMessage());
        assertNull(businessUser.getGstin());
        verify(businessProfileRepository, never()).save(any());
        verify(mailboxService, never()).setPrimaryEmail(any(), any());
        mockServer.verify();
        mockServer.reset();

        // Successful auth + Active GSTIN -> HTTP 200 and upgrades business profile + primary email
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withSuccess(
                        "{\"access_token\":\"mi-ok\",\"expires_in\":14400}",
                        MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=22AAAAA0000A1Z5"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"22AAAAA0000A1Z5\",\"lgnm\":\"Acme Corp\",\"dty\":\"Regular\",\"sts\":\"Active\"}}",
                        MediaType.APPLICATION_JSON));

        ResponseEntity<ApiResponse<String>> okResp = verificationController.verifyGstAndPromote(
                605L,
                Map.of("gstin", "  22aaaaa0000a1z5 "),
                "Bearer valid-jwt"
        );
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        assertNotNull(okResp.getBody());
        assertTrue(okResp.getBody().isSuccess());
        assertEquals("22AAAAA0000A1Z5", businessUser.getGstin());
        verify(businessProfileRepository).save(any(BusinessProfile.class));
        verify(userRepository).save(businessUser);
        verify(mailboxService).setPrimaryEmail(42L, 605L);
        mockServer.verify();
    }

    @Test
    @DisplayName("Failed non-business or cancelled GSTIN never promotes or modifies user/account type")
    void failedVerificationDoesNotModifyAccountTypeOrGstin() {
        User personalUser = new User();
        personalUser.setId(99L);
        personalUser.setEmail("person@bnxmail.com");
        personalUser.setAccountType(AccountType.PUBLIC);

        when(jwtUtil.extractEmail("pers-jwt")).thenReturn("person@bnxmail.com");
        when(jwtUtil.extractUserId("pers-jwt")).thenReturn(99L);
        when(userService.resolveUserFromClaims(99L, "person@bnxmail.com")).thenReturn(personalUser);
        when(userRepository.findById(99L)).thenReturn(Optional.of(personalUser));
        when(userRepository.findByGstin("22AAAAA0000A1Z5")).thenReturn(Optional.empty());

        ResponseEntity<ApiResponse<String>> resp = verificationController.verifyGstAndPromote(
                701L,
                Map.of("gstin", "22AAAAA0000A1Z5"),
                "Bearer pers-jwt"
        );
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals(AccountType.PUBLIC, personalUser.getAccountType());
        assertNull(personalUser.getGstin());
        verify(userRepository, never()).save(any());
        verify(mailboxService, never()).setPrimaryEmail(any(), any());
    }

    @Test
    @DisplayName("Cancelled/Inactive GSTIN and non-boolean error or text/plain responses reject as 400 without upgrading account")
    void cancelledInactiveAndNonBooleanErrorResponsesHandledCleanly() {
        User businessUser = new User();
        businessUser.setId(53L);
        businessUser.setEmail("owner@acme.com");
        businessUser.setAccountType(AccountType.BUSINESS);

        when(jwtUtil.extractEmail("biz-jwt")).thenReturn("owner@acme.com");
        when(jwtUtil.extractUserId("biz-jwt")).thenReturn(53L);
        when(userService.resolveUserFromClaims(53L, "owner@acme.com")).thenReturn(businessUser);
        when(userRepository.findById(53L)).thenReturn(Optional.of(businessUser));
        when(userRepository.findByGstin(anyString())).thenReturn(Optional.empty());

        // 1. Auth succeeds, searchgstin returns Cancelled status -> HTTP 400 without upgrading
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withSuccess("{\"access_token\":\"mi-tok\",\"expires_in\":14400}", MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=22AAAAA0000A1Z5"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"22AAAAA0000A1Z5\",\"lgnm\":\"Old Co\",\"sts\":\"Cancelled\"}}",
                        MediaType.APPLICATION_JSON));

        ResponseEntity<ApiResponse<String>> cancelledResp = verificationController.verifyGstAndPromote(
                53L, Map.of("gstin", "22AAAAA0000A1Z5"), "Bearer biz-jwt");
        assertEquals(HttpStatus.BAD_REQUEST, cancelledResp.getStatusCode());
        assertNull(businessUser.getGstin());
        verify(businessProfileRepository, never()).save(any());
        verify(mailboxService, never()).setPrimaryEmail(any(), any());
        mockServer.verify();
        mockServer.reset();

        // 2. Cached token reused, searchgstin returns text/plain with string "error" and empty data -> HTTP 400 INVALID_GSTIN (not 503 parse crash)
        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=27BBBBB0000B1Z6"))
                .andRespond(withSuccess(
                        "{\"error\":\"GSTIN not found\",\"data\":[]}",
                        MediaType.TEXT_PLAIN));

        ResponseEntity<ApiResponse<String>> notFoundResp = verificationController.verifyGstAndPromote(
                53L, Map.of("gstin", "27BBBBB0000B1Z6"), "Bearer biz-jwt");
        assertEquals(HttpStatus.BAD_REQUEST, notFoundResp.getStatusCode());
        assertEquals("INVALID_GSTIN", notFoundResp.getBody().getErrorCode());
        assertEquals(MastersIndiaGstService.MSG_INVALID_GSTIN, notFoundResp.getBody().getMessage());
        mockServer.verify();
    }

    @Test
    @DisplayName("Log sanitizer redacts tokens and secrets from raw provider responses")
    void sanitizerRedactsSensitiveFields() {
        String raw = "{\"access_token\":\"secret-tok-123\",\"client_secret\":\"top-secret\",\"error\":\"Authorization Bearer abc.def.ghi\"}";
        String sanitized = MastersIndiaGstService.sanitizeResponseBodyForLog(raw);
        assertFalse(sanitized.contains("secret-tok-123"));
        assertFalse(sanitized.contains("top-secret"));
        assertFalse(sanitized.contains("abc.def.ghi"));
        assertTrue(sanitized.contains("[REDACTED]"));
    }

    @Test
    @DisplayName("AuthController.verifyBusiness preserves 503 provider errorCode cleanly and verifies GSTIN & LARGE_BUSINESS registration flows")
    void verifyBusinessPreserves503AndHandlesValidInvalidAndInactiveGstins() {
        com.btctech.mailapp.repository.SystemSettingRepository sysSettings =
                mock(com.btctech.mailapp.repository.SystemSettingRepository.class);
        com.btctech.mailapp.controller.AuthController authController =
                new com.btctech.mailapp.controller.AuthController(
                        userService,
                        mailboxService,
                        jwtUtil,
                        mock(SessionService.class),
                        mock(AuthService.class),
                        mock(TwoFactorService.class),
                        sysSettings,
                        businessProfileRepository,
                        userRepository
                );
        org.springframework.test.util.ReflectionTestUtils.setField(authController, "mastersIndiaGstService", gstService);

        when(businessProfileRepository.existsByGstin(anyString())).thenReturn(false);
        when(userRepository.findByGstin(anyString())).thenReturn(Optional.empty());

        // 1. Provider auth failure during registration -> MUST return HTTP 503 with safe errorCode (not 400 "Verification failed: ...")
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .body("{\"error\":\"invalid_client\",\"error_description\":\"Bad secret\"}")
                        .contentType(MediaType.APPLICATION_JSON));

        com.btctech.mailapp.dto.VerifyBusinessRequest smallReq = new com.btctech.mailapp.dto.VerifyBusinessRequest();
        smallReq.setType("GSTIN");
        smallReq.setGstin("22AAAAA0000A1Z5");

        ResponseEntity<ApiResponse<?>> providerFailResp = authController.verifyBusiness(smallReq);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, providerFailResp.getStatusCode());
        assertNotNull(providerFailResp.getBody());
        assertFalse(providerFailResp.getBody().isSuccess());
        assertEquals("GST_AUTH_FAILED", providerFailResp.getBody().getErrorCode());
        assertEquals(MastersIndiaGstService.MSG_SERVICE_UNAVAILABLE, providerFailResp.getBody().getMessage());
        mockServer.verify();
        mockServer.reset();

        // 2. Active GSTIN succeeds for both GSTIN (small) and LARGE_BUSINESS flows (normalizing whitespace/lowercase)
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andRespond(withSuccess("{\"access_token\":\"mi-reg-tok\",\"expires_in\":14400}", MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=22AAAAA0000A1Z5"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"22AAAAA0000A1Z5\",\"lgnm\":\"Acme Corp\",\"sts\":\"Active\"}}",
                        MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=27BBBBB0000B1Z6"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"27BBBBB0000B1Z6\",\"lgnm\":\"Enterprise Ltd\",\"sts\":\"Active\"}}",
                        MediaType.APPLICATION_JSON));

        smallReq.setGstin("  22aaaaa0000a1z5 ");
        ResponseEntity<ApiResponse<?>> smallOkResp = authController.verifyBusiness(smallReq);
        assertEquals(HttpStatus.OK, smallOkResp.getStatusCode());
        assertTrue(smallOkResp.getBody().isSuccess());

        com.btctech.mailapp.dto.VerifyBusinessRequest largeReq = new com.btctech.mailapp.dto.VerifyBusinessRequest();
        largeReq.setType("LARGE_BUSINESS");
        largeReq.setPan("BBBBB0000B");
        largeReq.setGstin("27BBBBB0000B1Z6");
        ResponseEntity<ApiResponse<?>> largeOkResp = authController.verifyBusiness(largeReq);
        assertEquals(HttpStatus.OK, largeOkResp.getStatusCode());
        assertTrue(largeOkResp.getBody().isSuccess());
        mockServer.verify();
        mockServer.reset();

        // 3. Inactive/Cancelled GSTIN returns HTTP 400 INVALID_GSTIN
        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=29CCCCC0000C1Z7"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"29CCCCC0000C1Z7\",\"lgnm\":\"Closed Co\",\"sts\":\"Cancelled\"}}",
                        MediaType.APPLICATION_JSON));

        com.btctech.mailapp.dto.VerifyBusinessRequest cancelledReq = new com.btctech.mailapp.dto.VerifyBusinessRequest();
        cancelledReq.setType("GSTIN");
        cancelledReq.setGstin("29CCCCC0000C1Z7");
        ResponseEntity<ApiResponse<?>> cancelledResp = authController.verifyBusiness(cancelledReq);
        assertEquals(HttpStatus.BAD_REQUEST, cancelledResp.getStatusCode());
        assertEquals("INVALID_GSTIN", cancelledResp.getBody().getErrorCode());

        // 4. Malformed GSTIN and duplicate registered GSTIN return HTTP 400 without calling provider
        com.btctech.mailapp.dto.VerifyBusinessRequest badFormatReq = new com.btctech.mailapp.dto.VerifyBusinessRequest();
        badFormatReq.setType("GSTIN");
        badFormatReq.setGstin("BAD_FORMAT");
        ResponseEntity<ApiResponse<?>> badFormatResp = authController.verifyBusiness(badFormatReq);
        assertEquals(HttpStatus.BAD_REQUEST, badFormatResp.getStatusCode());
        assertEquals("INVALID_GSTIN", badFormatResp.getBody().getErrorCode());

        when(userRepository.findByGstin("22AAAAA0000A1Z5")).thenReturn(Optional.of(new User()));
        com.btctech.mailapp.dto.VerifyBusinessRequest dupReq = new com.btctech.mailapp.dto.VerifyBusinessRequest();
        dupReq.setType("GSTIN");
        dupReq.setGstin("  22aaaaa0000a1z5 ");
        ResponseEntity<ApiResponse<?>> dupResp = authController.verifyBusiness(dupReq);
        assertEquals(HttpStatus.BAD_REQUEST, dupResp.getStatusCode());
        assertEquals("GSTIN_ALREADY_REGISTERED", dupResp.getBody().getErrorCode());

        mockServer.verify();
    }

    @Test
    @DisplayName("Masters India AutoTax API contract: auth JSON body, headers, query param, tradeNam parsing, and no upgrade/promotion before Active check")
    void apiContractRegressionTestMatchesDocumentedSpecExactly() {
        mockServer.expect(once(), requestTo(BASE_URL + "/oauth/access_token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andExpect(jsonPath("$.username").value("test-user"))
                .andExpect(jsonPath("$.password").value("test-pass"))
                .andExpect(jsonPath("$.client_id").value("test-client-id"))
                .andExpect(jsonPath("$.client_secret").value("test-client-secret"))
                .andExpect(jsonPath("$.grant_type").value("password"))
                .andRespond(withSuccess(
                        "{\"access_token\":\"contract-tok-1\",\"expires_in\":14400,\"token_type\":\"bearer\"}",
                        MediaType.APPLICATION_JSON));

        mockServer.expect(once(), requestTo(BASE_URL + "/commonapis/searchgstin?gstin=24AAAAA0000A1Z8"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andExpect(header("Authorization", "Bearer contract-tok-1"))
                .andExpect(header("client_id", "test-client-id"))
                .andRespond(withSuccess(
                        "{\"error\":false,\"data\":{\"gstin\":\"24AAAAA0000A1Z8\",\"lgnm\":\"Sample Legal Name\",\"tradeNam\":\"Sample Trade Name\",\"sts\":\"Active\"}}",
                        MediaType.APPLICATION_JSON));

        MastersIndiaGstResponse parsed = gstService.verifyGstin("24aaaaa0000a1z8");
        assertEquals(Boolean.FALSE, parsed.getError());
        assertNotNull(parsed.getData());
        assertEquals("24AAAAA0000A1Z8", parsed.getData().getGstin());
        assertEquals("Sample Legal Name", parsed.getData().getLgnm());
        assertEquals("Sample Trade Name", parsed.getData().getTradeNam());
        assertEquals("Active", parsed.getData().getSts());

        mockServer.verify();
    }
}
