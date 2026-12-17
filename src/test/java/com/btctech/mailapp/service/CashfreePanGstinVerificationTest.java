package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.VerificationController;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.cashfree.CashfreePanRequest;
import com.btctech.mailapp.dto.cashfree.GstinData;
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

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class CashfreePanGstinVerificationTest {

    private static final String SANDBOX_BASE_URL = "https://sandbox.cashfree.com/verification";
    private static final String PROD_BASE_URL = "https://api.cashfree.com/verification";

    private RestTemplate restTemplate;
    private MockRestServiceServer mockServer;
    private CashfreeService cashfreeService;
    private VerificationSessionRepository sessionRepository;
    private MailboxService mailboxService;
    private MastersIndiaGstService mastersIndiaGstService;
    private UserRepository userRepository;
    private BusinessProfileRepository businessProfileRepository;
    private VerificationService verificationService;
    private UserService userService;
    private JwtUtil jwtUtil;
    private VerificationController verificationController;

    @BeforeEach
    void setUp() {
        restTemplate = new RestTemplate();
        mockServer = MockRestServiceServer.createServer(restTemplate);
        cashfreeService = new CashfreeService(
                restTemplate,
                SANDBOX_BASE_URL,
                "sandbox-client-id",
                "sandbox-client-secret",
                "2023-12-18"
        );

        sessionRepository = mock(VerificationSessionRepository.class);
        mailboxService = mock(MailboxService.class);
        mastersIndiaGstService = mock(MastersIndiaGstService.class);
        userRepository = mock(UserRepository.class);
        businessProfileRepository = mock(BusinessProfileRepository.class);
        verificationService = new VerificationService(
                cashfreeService,
                sessionRepository,
                mailboxService,
                mastersIndiaGstService,
                userRepository,
                businessProfileRepository
        );

        userService = mock(UserService.class);
        jwtUtil = mock(JwtUtil.class);
        verificationController = new VerificationController(verificationService, userService, jwtUtil);
    }

    @Test
    @DisplayName("Cashfree 500 verification_failed sandbox test-data error returns 503 with safe message and never upgrades account")
    void sandboxTestDataFailureReturns503AndDoesNotLeakOrUpgrade() {
        User businessUser = new User();
        businessUser.setId(42L);
        businessUser.setEmail("owner@bnxmail.com");
        businessUser.setAccountType(AccountType.BUSINESS);

        when(jwtUtil.extractEmail("valid-jwt")).thenReturn("owner@bnxmail.com");
        when(jwtUtil.extractUserId("valid-jwt")).thenReturn(42L);
        when(userService.resolveUserFromClaims(42L, "owner@bnxmail.com")).thenReturn(businessUser);
        when(userRepository.findById(42L)).thenReturn(Optional.of(businessUser));
        when(userRepository.findByPanNumber("ABCDE1234F")).thenReturn(Optional.empty());
        when(userRepository.findByGstin("27ABCDE1234F1Z5")).thenReturn(Optional.empty());

        mockServer.expect(once(), requestTo(SANDBOX_BASE_URL + "/pan-gstin"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-client-id", "sandbox-client-id"))
                .andExpect(header("x-client-secret", "sandbox-client-secret"))
                .andExpect(header("x-api-version", "2023-12-18"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"type\":\"internal_error\",\"code\":\"verification_failed\",\"message\":\"Please use test data in the test environment.\"}"));

        ResponseEntity<ApiResponse<List<GstinData>>> fetchResp =
                verificationController.fetchGstins("  abcde1234f ", "Bearer valid-jwt");

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, fetchResp.getStatusCode());
        assertNotNull(fetchResp.getBody());
        assertFalse(fetchResp.getBody().isSuccess());
        assertEquals(CashfreeService.MSG_PAN_GST_UNAVAILABLE, fetchResp.getBody().getMessage());
        assertEquals("CASHFREE_SANDBOX_TEST_DATA_REQUIRED", fetchResp.getBody().getErrorCode());
        assertFalse(fetchResp.getBody().getMessage().contains("Please use test data"));
        assertFalse(fetchResp.getBody().getMessage().contains("Cashfree"));
        assertFalse(fetchResp.getBody().getMessage().toLowerCase().contains("invalid pan"));
        mockServer.verify();
        mockServer.reset();

        mockServer.expect(once(), requestTo(SANDBOX_BASE_URL + "/pan-gstin"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"type\":\"internal_error\",\"code\":\"verification_failed\",\"message\":\"Upstream failure\"}"));

        CashfreePanRequest verifyReq = CashfreePanRequest.builder()
                .pan("ABCDE1234F")
                .gstin("27ABCDE1234F1Z5")
                .build();
        ResponseEntity<ApiResponse<String>> promoteResp =
                verificationController.verifyPanAndPromote(605L, verifyReq, "Bearer valid-jwt");

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, promoteResp.getStatusCode());
        assertNotNull(promoteResp.getBody());
        assertFalse(promoteResp.getBody().isSuccess());
        assertEquals("VERIFICATION_FAILED", promoteResp.getBody().getErrorCode());
        assertNull(businessUser.getGstin());
        assertNull(businessUser.getPanNumber());
        verify(businessProfileRepository, never()).save(any());
        verify(mailboxService, never()).setPrimaryEmail(any(), any());
        mockServer.verify();
    }

    @Test
    @DisplayName("Production base URL sends clean /pan-gstin request and promotes business account on active GSTIN match")
    void productionPanToGstinVerificationSucceedsAndPromotes() {
        CashfreeService prodCashfree = new CashfreeService(
                restTemplate,
                PROD_BASE_URL + "/",
                "prod-client-id",
                "prod-client-secret",
                "2023-12-18",
                "production"
        );
        VerificationService prodVerificationService = new VerificationService(
                prodCashfree,
                sessionRepository,
                mailboxService,
                mastersIndiaGstService,
                userRepository,
                businessProfileRepository
        );
        VerificationController prodController =
                new VerificationController(prodVerificationService, userService, jwtUtil);

        assertEquals("PRODUCTION", prodCashfree.getEnvironmentName());

        User businessUser = new User();
        businessUser.setId(55L);
        businessUser.setEmail("corp@bnxmail.com");
        businessUser.setAccountType(AccountType.BUSINESS);

        when(jwtUtil.extractEmail("prod-jwt")).thenReturn("corp@bnxmail.com");
        when(jwtUtil.extractUserId("prod-jwt")).thenReturn(55L);
        when(userService.resolveUserFromClaims(55L, "corp@bnxmail.com")).thenReturn(businessUser);
        when(userRepository.findById(55L)).thenReturn(Optional.of(businessUser));
        when(userRepository.findByPanNumber("ABCDE1234F")).thenReturn(Optional.empty());
        when(userRepository.findByGstin("27ABCDE1234F1Z5")).thenReturn(Optional.empty());
        when(businessProfileRepository.findByUserId(55L)).thenReturn(Optional.of(new BusinessProfile()));

        mockServer.expect(once(), requestTo(PROD_BASE_URL + "/pan-gstin"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-client-id", "prod-client-id"))
                .andExpect(header("x-client-secret", "prod-client-secret"))
                .andExpect(header("x-api-version", "2023-12-18"))
                .andRespond(withSuccess(
                        "{\"status\":\"SUCCESS\",\"pan\":\"ABCDE1234F\",\"gstin_list\":["
                                + "{\"gstin\":\"27ABCDE1234F1Z5\",\"status\":\"ACTIVE\",\"legal_name\":\"Acme Pvt Ltd\",\"constitution_of_business\":\"Private Limited\"}"
                                + "]}",
                        MediaType.APPLICATION_JSON));

        CashfreePanRequest verifyReq = CashfreePanRequest.builder()
                .pan("  abcde1234f ")
                .gstin(" 27abcde1234f1z5 ")
                .build();
        ResponseEntity<ApiResponse<String>> resp =
                prodController.verifyPanAndPromote(700L, verifyReq, "Bearer prod-jwt");

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().isSuccess());
        assertEquals("ABCDE1234F", businessUser.getPanNumber());
        assertEquals("27ABCDE1234F1Z5", businessUser.getGstin());
        verify(businessProfileRepository).save(any(BusinessProfile.class));
        verify(userRepository).save(businessUser);
        verify(mailboxService).setPrimaryEmail(55L, 700L);
        mockServer.verify();
    }

    @Test
    @DisplayName("Missing credentials, mismatched environment config, auth failures, rate limits, and network outages fail safely")
    void configurationMismatchAndUpstreamFailuresAreHandledCleanly() {
        CashfreeService unconfigured = new CashfreeService(restTemplate, SANDBOX_BASE_URL, "", "", "2023-12-18");
        GstVerificationException uncfgEx = assertThrows(
                GstVerificationException.class,
                () -> unconfigured.getGstinByPan("ABCDE1234F", "ver_1")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, uncfgEx.getStatus());
        assertEquals("CASHFREE_UNCONFIGURED", uncfgEx.getErrorCode());

        CashfreeService mismatch = new CashfreeService(
                restTemplate,
                SANDBOX_BASE_URL,
                "cid",
                "csec",
                "2023-12-18",
                "production"
        );
        GstVerificationException mismatchEx = assertThrows(
                GstVerificationException.class,
                () -> mismatch.getGstinByPan("ABCDE1234F", "ver_2")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, mismatchEx.getStatus());
        assertEquals("CASHFREE_ENVIRONMENT_MISMATCH", mismatchEx.getErrorCode());

        // Upstream 401 must map to 503 (never forward 401 or leak credentials)
        mockServer.expect(once(), requestTo(SANDBOX_BASE_URL + "/pan-gstin"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"type\":\"authentication_error\",\"code\":\"authentication_failed\",\"message\":\"Invalid sandbox-client-secret\"}"));
        GstVerificationException authEx = assertThrows(
                GstVerificationException.class,
                () -> cashfreeService.getGstinByPan("ABCDE1234F", "ver_3")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, authEx.getStatus());
        assertEquals("CASHFREE_AUTH_ERROR", authEx.getErrorCode());
        assertFalse(authEx.getMessage().contains("sandbox-client-secret"));
        mockServer.verify();
        mockServer.reset();

        // Upstream 429 maps to 429
        mockServer.expect(once(), requestTo(SANDBOX_BASE_URL + "/pan-gstin"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"type\":\"rate_limit_error\",\"code\":\"rate_limit\",\"message\":\"Too many requests\"}"));
        GstVerificationException rateEx = assertThrows(
                GstVerificationException.class,
                () -> cashfreeService.getGstinByPan("ABCDE1234F", "ver_4")
        );
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, rateEx.getStatus());
        assertEquals("RATE_LIMIT_EXCEEDED", rateEx.getErrorCode());
        mockServer.verify();
        mockServer.reset();

        // Network timeout maps safely to 503
        RestTemplate failingTemplate = mock(RestTemplate.class);
        when(failingTemplate.postForEntity(anyString(), any(), eq(com.btctech.mailapp.dto.cashfree.CashfreePanToGstinResponse.class)))
                .thenThrow(new ResourceAccessException("Read timed out"));
        CashfreeService timeoutService = new CashfreeService(
                failingTemplate, SANDBOX_BASE_URL, "cid", "csec", "2023-12-18");
        GstVerificationException timeoutEx = assertThrows(
                GstVerificationException.class,
                () -> timeoutService.getGstinByPan("ABCDE1234F", "ver_5")
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, timeoutEx.getStatus());
        assertEquals(CashfreeService.MSG_PAN_GST_UNAVAILABLE, timeoutEx.getMessage());

        // Invalid PAN rejects client/service side with 400 INVALID_PAN before HTTP call
        GstVerificationException badPan = assertThrows(
                GstVerificationException.class,
                () -> cashfreeService.getGstinByPan("BADPAN", "ver_6")
        );
        assertEquals(HttpStatus.BAD_REQUEST, badPan.getStatus());
        assertEquals("INVALID_PAN", badPan.getErrorCode());
    }
}
