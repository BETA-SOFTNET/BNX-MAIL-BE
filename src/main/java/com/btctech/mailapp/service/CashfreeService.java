package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.cashfree.CashfreeCreateUrlRequest;
import com.btctech.mailapp.dto.cashfree.CashfreeCreateUrlResponse;
import com.btctech.mailapp.dto.cashfree.CashfreePanToGstinResponse;
import com.btctech.mailapp.dto.cashfree.CashfreeStatusResponse;
import com.btctech.mailapp.dto.cashfree.CashfreePanRequest;
import com.btctech.mailapp.dto.cashfree.CashfreePanResponse;
import com.btctech.mailapp.exception.GstVerificationException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.Collections;
import java.util.Locale;
import java.util.regex.Pattern;

@Slf4j
@Service
public class CashfreeService {

    public static final String MSG_INVALID_PAN = "Please enter a valid 10-character PAN number.";
    public static final String MSG_PAN_GST_UNAVAILABLE =
            "GST verification service is temporarily unavailable. Please try again later.";
    public static final String MSG_PAN_GST_RATE_LIMIT =
            "Too many verification requests. Please wait a moment and try again.";

    private static final String DEFAULT_API_VERSION = "2023-12-18";
    private static final int TIMEOUT_MS = 10000;
    private static final Pattern PAN_PATTERN = Pattern.compile("^[A-Z]{5}[0-9]{4}[A-Z]$");
    private static final ObjectMapper CASHFREE_OBJECT_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Value("${cashfree.client-id:}")
    private String clientId;

    @Value("${cashfree.client-secret:}")
    private String clientSecret;

    @Value("${cashfree.api-base-url:https://sandbox.cashfree.com/verification}")
    private String apiBaseUrl;

    @Value("${cashfree.environment:}")
    private String configuredEnvironment;

    private final RestTemplate restTemplate;

    @Autowired
    public CashfreeService() {
        this.restTemplate = createDefaultRestTemplate();
    }

    public CashfreeService(
            RestTemplate restTemplate,
            String apiBaseUrl,
            String clientId,
            String clientSecret,
            String apiVersion) {
        this(restTemplate, apiBaseUrl, clientId, clientSecret, apiVersion, "");
    }

    public CashfreeService(
            RestTemplate restTemplate,
            String apiBaseUrl,
            String clientId,
            String clientSecret,
            String apiVersion,
            String configuredEnvironment) {
        this.restTemplate = restTemplate != null ? restTemplate : createDefaultRestTemplate();
        this.apiBaseUrl = apiBaseUrl;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.apiVersion = (apiVersion != null && !apiVersion.isBlank()) ? apiVersion : DEFAULT_API_VERSION;
        this.configuredEnvironment = configuredEnvironment != null ? configuredEnvironment : "";
    }

    private static RestTemplate createDefaultRestTemplate() {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(TIMEOUT_MS);
        requestFactory.setReadTimeout(TIMEOUT_MS);
        return new RestTemplate(requestFactory);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public static String normalizeAndValidatePan(String pan) {
        String clean = pan != null ? pan.trim().toUpperCase(Locale.ROOT) : "";
        if (clean.isEmpty() || !PAN_PATTERN.matcher(clean).matches()) {
            throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_PAN", MSG_INVALID_PAN);
        }
        return clean;
    }

    public String getEnvironmentName() {
        String urlEnv = detectEnvironmentFromUrl(apiBaseUrl);
        if (!"CUSTOM".equals(urlEnv)) {
            return urlEnv;
        }
        if (!isBlank(configuredEnvironment)) {
            String normalized = configuredEnvironment.trim().toUpperCase(Locale.ROOT);
            if ("TEST".equals(normalized) || "SANDBOX".equals(normalized)) {
                return "SANDBOX";
            }
            if ("PROD".equals(normalized) || "PRODUCTION".equals(normalized) || "LIVE".equals(normalized)) {
                return "PRODUCTION";
            }
        }
        return "CUSTOM";
    }

    private static String detectEnvironmentFromUrl(String baseUrl) {
        if (isBlank(baseUrl)) {
            return "UNCONFIGURED";
        }
        String lower = baseUrl.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("sandbox.cashfree.com")) {
            return "SANDBOX";
        }
        if (lower.contains("api.cashfree.com")) {
            return "PRODUCTION";
        }
        return "CUSTOM";
    }

    private String resolvePanGstinBaseUrl() {
        if (isBlank(clientId) || isBlank(clientSecret) || isBlank(apiBaseUrl)) {
            log.warn("Cashfree PAN-to-GSTIN lookup skipped: credentials or base URL not configured (env={})",
                    detectEnvironmentFromUrl(apiBaseUrl));
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "CASHFREE_UNCONFIGURED",
                    MSG_PAN_GST_UNAVAILABLE);
        }

        String trimmedUrl = apiBaseUrl.trim().replaceAll("/+$", "");
        URI parsedUri;
        try {
            parsedUri = URI.create(trimmedUrl);
        } catch (IllegalArgumentException ex) {
            log.error("Invalid Cashfree base URL configuration: {}", ex.getMessage());
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "CASHFREE_UNCONFIGURED",
                    MSG_PAN_GST_UNAVAILABLE);
        }

        String host = parsedUri.getHost() != null ? parsedUri.getHost().toLowerCase(Locale.ROOT) : "";
        String urlEnv = detectEnvironmentFromUrl(trimmedUrl);
        if (!isBlank(configuredEnvironment)) {
            String normalizedCfg = configuredEnvironment.trim().toUpperCase(Locale.ROOT);
            boolean cfgSandbox = "TEST".equals(normalizedCfg) || "SANDBOX".equals(normalizedCfg);
            boolean cfgProd = "PROD".equals(normalizedCfg) || "PRODUCTION".equals(normalizedCfg) || "LIVE".equals(normalizedCfg);
            if ((cfgSandbox && "PRODUCTION".equals(urlEnv)) || (cfgProd && "SANDBOX".equals(urlEnv))) {
                log.error("Cashfree configuration mismatch: cashfree.environment={} does not match apiBaseUrl={}",
                        normalizedCfg, urlEnv);
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "CASHFREE_ENVIRONMENT_MISMATCH",
                        MSG_PAN_GST_UNAVAILABLE);
            }
        }

        if (("sandbox.cashfree.com".equals(host) || "api.cashfree.com".equals(host))
                && (parsedUri.getPath() == null || parsedUri.getPath().isEmpty() || "/".equals(parsedUri.getPath()))) {
            return trimmedUrl + "/verification";
        }
        return trimmedUrl;
    }

    private static String maskPan(String cleanPan) {
        if (cleanPan == null || cleanPan.length() < 4) {
            return "***";
        }
        return cleanPan.substring(0, 2) + "******" + cleanPan.substring(cleanPan.length() - 2);
    }

    public CashfreeCreateUrlResponse createDigiLockerUrl(String referenceId, String redirectUrl) {
        String url = apiBaseUrl + "/digilocker";

        CashfreeCreateUrlRequest request = CashfreeCreateUrlRequest.builder()
                .verificationId(referenceId)
                .redirectUrl(redirectUrl)
                .documentRequested(Collections.singletonList("AADHAAR"))
                .userFlow("signup")
                .build();

        HttpHeaders headers = createHeadersV2();
        HttpEntity<CashfreeCreateUrlRequest> entity = new HttpEntity<>(request, headers);

        log.info("Calling Cashfree Create URL for reference: {}", referenceId);
        try {
            ResponseEntity<CashfreeCreateUrlResponse> response = restTemplate.postForEntity(url, entity, CashfreeCreateUrlResponse.class);
            if (response.getStatusCode() == HttpStatus.OK) {
                return response.getBody();
            } else {
                throw new RuntimeException("Failed to create DigiLocker URL: " + response.getStatusCode());
            }
        } catch (Exception e) {
            log.error("Error calling Cashfree: {}", e.getMessage());
            throw new RuntimeException("Cashfree API Error: " + e.getMessage());
        }
    }

    public CashfreeStatusResponse getVerificationStatus(String verificationId) {
        String url = apiBaseUrl + "/digilocker?verification_id=" + verificationId;

        HttpHeaders headers = createHeadersV2();
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        try {
            ResponseEntity<CashfreeStatusResponse> response = restTemplate.exchange(url, HttpMethod.GET, entity, CashfreeStatusResponse.class);
            return response.getBody();
        } catch (Exception e) {
            log.error("Error checking Cashfree status: {}", e.getMessage());
            throw new RuntimeException("Failed to check status: " + e.getMessage());
        }
    }

    public com.btctech.mailapp.dto.cashfree.CashfreeDigilockerDocumentResponse getDigilockerDocument(String verificationId) {
        String url = apiBaseUrl + "/digilocker/document/AADHAAR?verification_id=" + verificationId;

        HttpHeaders headers = createHeadersV2();
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        log.info("Fetching DigiLocker document for verificationId: {}", verificationId);
        try {
            ResponseEntity<com.btctech.mailapp.dto.cashfree.CashfreeDigilockerDocumentResponse> response = restTemplate.exchange(url, HttpMethod.GET, entity, com.btctech.mailapp.dto.cashfree.CashfreeDigilockerDocumentResponse.class);
            return response.getBody();
        } catch (Exception e) {
            log.error("Error fetching DigiLocker document: {}", e.getMessage());
            throw new RuntimeException("Failed to fetch DigiLocker document: " + e.getMessage());
        }
    }

    public CashfreePanResponse verifyPan(String pan, String name) {
        String url = apiBaseUrl + "/pan";

        CashfreePanRequest request = CashfreePanRequest.builder()
                .pan(pan)
                .name(name)
                .build();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-client-id", clientId);
        headers.set("x-client-secret", clientSecret);
        headers.set("x-api-version", "2023-12-18"); // Version required for PAN Verification

        HttpEntity<CashfreePanRequest> entity = new HttpEntity<>(request, headers);

        log.info("Calling Cashfree PAN Verification for PAN: {}", pan);
        try {
            ResponseEntity<CashfreePanResponse> response = restTemplate.postForEntity(url, entity, CashfreePanResponse.class);
            return response.getBody();
        } catch (Exception e) {
            log.error("Error calling Cashfree PAN API: {}", e.getMessage());
            throw new RuntimeException("Cashfree API Error: " + e.getMessage());
        }
    }

    public com.btctech.mailapp.dto.cashfree.CashfreePanAdvanceResponse verifyPanAdvance(String pan, String verificationId, String name) {
        String url = apiBaseUrl + "/pan/advance";

        com.btctech.mailapp.dto.cashfree.CashfreePanAdvanceRequest request = com.btctech.mailapp.dto.cashfree.CashfreePanAdvanceRequest.builder()
                .pan(pan)
                .verificationId(verificationId)
                .name(name)
                .build();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-client-id", clientId);
        headers.set("x-client-secret", clientSecret);
        headers.set("x-api-version", "2023-12-18"); 

        HttpEntity<com.btctech.mailapp.dto.cashfree.CashfreePanAdvanceRequest> entity = new HttpEntity<>(request, headers);

        log.info("Calling Cashfree PAN Advance for PAN: {}", pan);
        try {
            ResponseEntity<com.btctech.mailapp.dto.cashfree.CashfreePanAdvanceResponse> response = restTemplate.postForEntity(url, entity, com.btctech.mailapp.dto.cashfree.CashfreePanAdvanceResponse.class);
            return response.getBody();
        } catch (Exception e) {
            log.error("Error calling Cashfree PAN Advance API: {}", e.getMessage());
            throw new RuntimeException("Cashfree API Error: " + e.getMessage());
        }
    }

    public CashfreePanToGstinResponse getGstinByPan(String pan, String verificationId) {
        String cleanPan = normalizeAndValidatePan(pan);
        String baseUrl = resolvePanGstinBaseUrl();
        String environment = getEnvironmentName();
        String url = baseUrl + "/pan-gstin";

        String cleanVerificationId = isBlank(verificationId)
                ? "pan_gstin_" + System.currentTimeMillis()
                : verificationId.trim();
        if (cleanVerificationId.length() > 50) {
            cleanVerificationId = cleanVerificationId.substring(0, 50);
        }

        com.btctech.mailapp.dto.cashfree.CashfreePanToGstinRequest request =
                com.btctech.mailapp.dto.cashfree.CashfreePanToGstinRequest.builder()
                        .pan(cleanPan)
                        .verificationId(cleanVerificationId)
                        .build();

        HttpHeaders headers = createHeadersV2();
        HttpEntity<com.btctech.mailapp.dto.cashfree.CashfreePanToGstinRequest> entity =
                new HttpEntity<>(request, headers);

        log.info("Calling Cashfree PAN-to-GSTIN lookup (env={}, pan={})", environment, maskPan(cleanPan));
        try {
            ResponseEntity<CashfreePanToGstinResponse> response = restTemplate.postForEntity(
                    url, entity, CashfreePanToGstinResponse.class);
            CashfreePanToGstinResponse body = response.getBody();
            if (body == null) {
                log.error("Cashfree PAN-to-GSTIN returned empty response body (env={}, status={})",
                        environment, response.getStatusCode().value());
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "VERIFICATION_SERVICE_UNAVAILABLE",
                        MSG_PAN_GST_UNAVAILABLE);
            }

            validatePanGstinPayload(body, environment);
            return body;
        } catch (GstVerificationException ex) {
            throw ex;
        } catch (HttpStatusCodeException ex) {
            throw mapPanGstinHttpException(ex, environment);
        } catch (RestClientException ex) {
            log.error("Network or client error calling Cashfree PAN-to-GSTIN (env={}): {}",
                    environment, ex.getClass().getSimpleName());
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "VERIFICATION_SERVICE_UNAVAILABLE",
                    MSG_PAN_GST_UNAVAILABLE);
        }
    }

    private void validatePanGstinPayload(CashfreePanToGstinResponse body, String environment) {
        String status = body.getStatus() != null ? body.getStatus().trim().toUpperCase(Locale.ROOT) : "";
        String code = body.getCode() != null ? body.getCode().trim() : "";
        String type = body.getType() != null ? body.getType().trim() : "";
        String message = body.getMessage() != null ? body.getMessage().trim() : "";

        if ("SUCCESS".equals(status) || "VALID".equals(status)) {
            return;
        }
        if ("GSTIN_NOT_FOUND".equals(status) || "NO_RECORD_FOUND".equals(status)) {
            return;
        }

        if ("ERROR".equals(status) || "FAILED".equals(status) || "INTERNAL_ERROR".equals(status)
                || "verification_failed".equalsIgnoreCase(code) || "internal_error".equalsIgnoreCase(type)) {
            throw mapCashfreeErrorDetails(HttpStatus.SERVICE_UNAVAILABLE, type, code, message, environment);
        }
    }

    private GstVerificationException mapPanGstinHttpException(HttpStatusCodeException ex, String environment) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        if (status == null) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
        }

        String rawBody = ex.getResponseBodyAsString();
        String type = "";
        String code = "";
        String message = "";
        if (!isBlank(rawBody)) {
            try {
                JsonNode root = CASHFREE_OBJECT_MAPPER.readTree(rawBody);
                type = root.path("type").asText("");
                code = root.path("code").asText("");
                message = root.path("message").asText("");
            } catch (Exception ignored) {
                log.warn("Unparseable error payload from Cashfree PAN-to-GSTIN (env={}, status={})",
                        environment, status.value());
            }
        }

        return mapCashfreeErrorDetails(status, type, code, message, environment);
    }

    private GstVerificationException mapCashfreeErrorDetails(
            HttpStatus upstreamStatus,
            String cfType,
            String cfCode,
            String cfMessage,
            String environment) {
        String lowerMsg = cfMessage != null ? cfMessage.toLowerCase(Locale.ROOT) : "";
        String lowerCode = cfCode != null ? cfCode.toLowerCase(Locale.ROOT) : "";
        String lowerType = cfType != null ? cfType.toLowerCase(Locale.ROOT) : "";

        log.error("Cashfree PAN-to-GSTIN rejected request (env={}, upstreamStatus={}, type={}, code={}, message={})",
                environment, upstreamStatus.value(), cfType, cfCode, cfMessage);

        if (lowerMsg.contains("test data") || lowerMsg.contains("test environment")) {
            return new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "CASHFREE_SANDBOX_TEST_DATA_REQUIRED",
                    MSG_PAN_GST_UNAVAILABLE);
        }

        if (upstreamStatus == HttpStatus.UNAUTHORIZED || upstreamStatus == HttpStatus.FORBIDDEN
                || "authentication_error".equals(lowerType) || lowerCode.contains("auth")) {
            return new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "CASHFREE_AUTH_ERROR",
                    MSG_PAN_GST_UNAVAILABLE);
        }

        if (upstreamStatus == HttpStatus.TOO_MANY_REQUESTS || lowerCode.contains("rate_limit")) {
            return new GstVerificationException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    MSG_PAN_GST_RATE_LIMIT);
        }

        if ("verification_failed".equals(lowerCode) || "internal_error".equals(lowerType)
                || upstreamStatus.is5xxServerError()) {
            return new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "VERIFICATION_FAILED",
                    MSG_PAN_GST_UNAVAILABLE);
        }

        if (lowerCode.contains("invalid_pan") || lowerCode.contains("pan_invalid")
                || lowerCode.contains("pan_not_found")
                || lowerMsg.contains("invalid pan") || lowerMsg.contains("pan is invalid")
                || lowerMsg.contains("pan not found") || lowerMsg.contains("valid pan")) {
            return new GstVerificationException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PAN",
                    MSG_INVALID_PAN);
        }

        if (upstreamStatus == HttpStatus.NOT_FOUND
                || lowerCode.contains("gstin_not_found")
                || lowerCode.contains("not_found")
                || lowerMsg.contains("no gstin")
                || lowerMsg.contains("gstin not found")) {
            return new GstVerificationException(
                    HttpStatus.NOT_FOUND,
                    "GSTIN_NOT_FOUND",
                    "No active GSTINs found for this PAN.");
        }

        return new GstVerificationException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "VERIFICATION_SERVICE_UNAVAILABLE",
                MSG_PAN_GST_UNAVAILABLE);
    }

    public com.btctech.mailapp.dto.cashfree.CashfreeCinResponse verifyCin(String cin, String verificationId) {
        String url = apiBaseUrl + "/cin";

        com.btctech.mailapp.dto.cashfree.CashfreeCinRequest request = com.btctech.mailapp.dto.cashfree.CashfreeCinRequest.builder()
                .cin(cin)
                .verificationId(verificationId)
                .build();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-client-id", clientId);
        headers.set("x-client-secret", clientSecret);
        headers.set("x-api-version", "2023-12-18");

        HttpEntity<com.btctech.mailapp.dto.cashfree.CashfreeCinRequest> entity = new HttpEntity<>(request, headers);

        log.info("Calling Cashfree CIN Verification for CIN: {}", cin);
        try {
            ResponseEntity<com.btctech.mailapp.dto.cashfree.CashfreeCinResponse> response = restTemplate.postForEntity(url, entity, com.btctech.mailapp.dto.cashfree.CashfreeCinResponse.class);
            return response.getBody();
        } catch (Exception e) {
            log.error("Error calling Cashfree CIN Verification API: {}", e.getMessage());
            throw new RuntimeException("Cashfree API Error: " + e.getMessage());
        }
    }

    @Value("${cashfree.api-version:2023-12-18}")
    private String apiVersion;

    private HttpHeaders createHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-client-id", clientId);
        headers.set("x-client-secret", clientSecret);
        return headers;
    }

    private HttpHeaders createHeadersV2() {
        HttpHeaders headers = createHeaders();
        String effectiveVersion = !isBlank(apiVersion) ? apiVersion.trim() : DEFAULT_API_VERSION;
        headers.set("x-api-version", effectiveVersion);
        return headers;
    }

    public com.btctech.mailapp.dto.cashfree.CashfreeGstinResponse verifyGstin(String gstin, String verificationId) {
        String url = apiBaseUrl + "/gstin";

        com.btctech.mailapp.dto.cashfree.CashfreeGstinRequest request = com.btctech.mailapp.dto.cashfree.CashfreeGstinRequest.builder()
                .gstin(gstin)
                .build();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-client-id", clientId);
        headers.set("x-client-secret", clientSecret);
        headers.set("x-api-version", "2023-12-18"); 

        HttpEntity<com.btctech.mailapp.dto.cashfree.CashfreeGstinRequest> entity = new HttpEntity<>(request, headers);

        log.info("Calling Cashfree GSTIN for GSTIN: {}", gstin);
        try {
            ResponseEntity<com.btctech.mailapp.dto.cashfree.CashfreeGstinResponse> response = restTemplate.postForEntity(url, entity, com.btctech.mailapp.dto.cashfree.CashfreeGstinResponse.class);
            return response.getBody();
        } catch (Exception e) {
            log.error("Error calling Cashfree GSTIN API: {}", e.getMessage());
            throw new RuntimeException("Cashfree API Error: " + e.getMessage());
        }
    }
}
