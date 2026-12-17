package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.mastersindia.MastersIndiaAuthRequest;
import com.btctech.mailapp.dto.mastersindia.MastersIndiaAuthResponse;
import com.btctech.mailapp.dto.mastersindia.MastersIndiaGstResponse;
import com.btctech.mailapp.exception.GstVerificationException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;

@Slf4j
@Service
public class MastersIndiaGstService {

    public static final String MSG_INVALID_GSTIN = "Please enter a valid GSTIN.";
    public static final String MSG_SERVICE_UNAVAILABLE =
            "GSTIN verification is temporarily unavailable. Please try again later.";

    private static final Pattern GSTIN_PATTERN =
            Pattern.compile("^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]$");
    private static final long EXPIRY_REFRESH_BUFFER_SECONDS = 60L;
    private static final int TIMEOUT_MS = 10000;

    private static final ObjectMapper GST_OBJECT_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Value("${mastersindia.client-id:}")
    private String clientId;

    @Value("${mastersindia.client-secret:}")
    private String clientSecret;

    @Value("${mastersindia.username:}")
    private String username;

    @Value("${mastersindia.password:}")
    private String password;

    @Value("${mastersindia.api-base-url:https://commonapi.mastersindia.co}")
    private String apiBaseUrl;

    private final RestTemplate restTemplate;

    private String cachedAccessToken;
    private Instant tokenExpiryTime;

    @Autowired
    public MastersIndiaGstService() {
        this.restTemplate = createDefaultRestTemplate();
    }

    public MastersIndiaGstService(
            RestTemplate restTemplate,
            String apiBaseUrl,
            String clientId,
            String clientSecret,
            String username,
            String password) {
        this.restTemplate = restTemplate != null ? restTemplate : createDefaultRestTemplate();
        this.apiBaseUrl = apiBaseUrl;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.username = username;
        this.password = password;
    }

    private static RestTemplate createDefaultRestTemplate() {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(TIMEOUT_MS);
        requestFactory.setReadTimeout(TIMEOUT_MS);

        RestTemplate template = new RestTemplate(requestFactory);
        MappingJackson2HttpMessageConverter converter = new MappingJackson2HttpMessageConverter();
        converter.setSupportedMediaTypes(Arrays.asList(
                MediaType.APPLICATION_JSON,
                MediaType.valueOf("application/html"),
                MediaType.TEXT_HTML
        ));
        template.getMessageConverters().add(0, converter);
        return template;
    }

    public synchronized void invalidateTokenCache() {
        this.cachedAccessToken = null;
        this.tokenExpiryTime = null;
    }

    private synchronized boolean isCachedTokenValid() {
        return cachedAccessToken != null
                && !cachedAccessToken.isBlank()
                && tokenExpiryTime != null
                && Instant.now().isBefore(tokenExpiryTime.minusSeconds(EXPIRY_REFRESH_BUFFER_SECONDS));
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public static String normalizeAndValidateGstin(String gstin) {
        String clean = gstin != null ? gstin.trim().toUpperCase(Locale.ROOT) : "";
        if (clean.isEmpty() || !GSTIN_PATTERN.matcher(clean).matches()) {
            throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_GSTIN", MSG_INVALID_GSTIN);
        }
        return clean;
    }

    private synchronized String getAccessToken() {
        if (isCachedTokenValid()) {
            return cachedAccessToken;
        }

        invalidateTokenCache();

        if (isBlank(apiBaseUrl) || isBlank(clientId) || isBlank(clientSecret)
                || isBlank(username) || isBlank(password)) {
            log.warn("Masters India authentication skipped: external verification credentials or base URL not configured");
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNCONFIGURED", MSG_SERVICE_UNAVAILABLE);
        }

        String normalizedBase = apiBaseUrl.trim().replaceAll("/+$", "");
        String url = normalizedBase + "/oauth/access_token";

        MastersIndiaAuthRequest authRequest = MastersIndiaAuthRequest.builder()
                .username(username.trim())
                .password(password)
                .clientId(clientId.trim())
                .clientSecret(clientSecret)
                .grantType("password")
                .build();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        HttpEntity<MastersIndiaAuthRequest> request = new HttpEntity<>(authRequest, headers);

        log.info("Requesting Masters India OAuth access token from {}", url);

        try {
            ResponseEntity<MastersIndiaAuthResponse> response =
                    restTemplate.postForEntity(url, request, MastersIndiaAuthResponse.class);

            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                log.error("Masters India auth failed with HTTP status {} and presentBody={}",
                        response.getStatusCode(), response.getBody() != null);
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_FAILED", MSG_SERVICE_UNAVAILABLE);
            }

            MastersIndiaAuthResponse authBody = response.getBody();
            if (authBody.hasError()) {
                log.error("Masters India auth endpoint returned failure response: {}",
                        authBody.resolveErrorSummary() != null ? authBody.resolveErrorSummary() : "unspecified");
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_FAILED", MSG_SERVICE_UNAVAILABLE);
            }

            String accessToken = authBody.resolveAccessToken();
            if (accessToken == null || accessToken.isBlank()) {
                log.error("Masters India auth response missing non-blank access_token");
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_INVALID_RESPONSE", MSG_SERVICE_UNAVAILABLE);
            }

            Long expiresIn = authBody.resolveExpiresIn();
            if (expiresIn == null || expiresIn.longValue() <= 0L) {
                log.error("Masters India auth response has invalid or missing expires_in: {}", expiresIn);
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_INVALID_RESPONSE", MSG_SERVICE_UNAVAILABLE);
            }

            long ttlSeconds = expiresIn.longValue();
            this.cachedAccessToken = accessToken;
            this.tokenExpiryTime = Instant.now().plusSeconds(ttlSeconds);
            log.info("Acquired Masters India access token (expires_in={}s)", ttlSeconds);
            return this.cachedAccessToken;
        } catch (GstVerificationException ex) {
            invalidateTokenCache();
            throw ex;
        } catch (HttpStatusCodeException ex) {
            invalidateTokenCache();
            log.error("Masters India auth HTTP error: status={}", ex.getStatusCode());
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_FAILED", MSG_SERVICE_UNAVAILABLE);
        } catch (RestClientException ex) {
            invalidateTokenCache();
            log.error("Masters India auth communication failure: {}", ex.getClass().getSimpleName());
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
        } catch (Exception ex) {
            invalidateTokenCache();
            log.error("Unexpected Masters India auth failure: {}", ex.getClass().getSimpleName());
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
        }
    }

    public MastersIndiaGstResponse verifyGstin(String gstin) {
        String cleanGstin = normalizeAndValidateGstin(gstin);
        String token = getAccessToken();

        try {
            return executeSearchGstin(cleanGstin, token);
        } catch (TokenUnauthorizedException authExpiredEx) {
            log.warn("Masters India rejected cached token; invalidating cache and retrying authentication once");
            invalidateTokenCache();
            String refreshedToken = getAccessToken();
            try {
                return executeSearchGstin(cleanGstin, refreshedToken);
            } catch (TokenUnauthorizedException retryAuthEx) {
                invalidateTokenCache();
                log.error("Masters India rejected refreshed token on retry (status={})", retryAuthEx.statusCode);
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_FAILED", MSG_SERVICE_UNAVAILABLE);
            }
        }
    }

    private MastersIndiaGstResponse executeSearchGstin(String cleanGstin, String token) throws TokenUnauthorizedException {
        String normalizedBase = apiBaseUrl.trim().replaceAll("/+$", "");
        String url = UriComponentsBuilder.fromHttpUrl(normalizedBase + "/commonapis/searchgstin")
                .queryParam("gstin", cleanGstin)
                .toUriString();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        if (!isBlank(clientId)) {
            headers.set("client_id", clientId.trim());
        }

        HttpEntity<Void> request = new HttpEntity<>(headers);
        log.info("Calling Masters India GSTIN lookup for {}", cleanGstin);

        try {
            ResponseEntity<JsonNode> rawResponse =
                    restTemplate.exchange(url, HttpMethod.GET, request, JsonNode.class);

            if (!rawResponse.getStatusCode().is2xxSuccessful() || rawResponse.getBody() == null) {
                log.error("Masters India searchgstin returned status={} with emptyBody={}",
                        rawResponse.getStatusCode(), rawResponse.getBody() == null);
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
            }

            JsonNode rootNode = rawResponse.getBody();
            if (rootNode.has("error") && rootNode.get("error").asBoolean(false)) {
                String upstreamDetail = extractUpstreamErrorDetail(rootNode);
                if (isTokenRejectionDetail(upstreamDetail)) {
                    throw new TokenUnauthorizedException(HttpStatus.UNAUTHORIZED.value());
                }
                if (isInvalidGstinDetail(upstreamDetail)) {
                    log.warn("Masters India reported invalid/inactive GSTIN for {}: {}", cleanGstin, upstreamDetail);
                    throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_GSTIN", MSG_INVALID_GSTIN);
                }
                log.error("Masters India searchgstin returned error response for {}: {}", cleanGstin, upstreamDetail);
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
            }

            return GST_OBJECT_MAPPER.treeToValue(rootNode, MastersIndiaGstResponse.class);
        } catch (TokenUnauthorizedException ex) {
            throw ex;
        } catch (GstVerificationException ex) {
            throw ex;
        } catch (HttpStatusCodeException ex) {
            int rawStatus = ex.getStatusCode().value();
            if (rawStatus == HttpStatus.UNAUTHORIZED.value() || rawStatus == HttpStatus.FORBIDDEN.value()) {
                throw new TokenUnauthorizedException(rawStatus);
            }
            if (rawStatus == HttpStatus.BAD_REQUEST.value() || rawStatus == HttpStatus.NOT_FOUND.value()) {
                log.warn("Masters India searchgstin rejected GSTIN {} with status={}", cleanGstin, rawStatus);
                throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_GSTIN", MSG_INVALID_GSTIN);
            }
            log.error("Masters India searchgstin HTTP failure: status={}", rawStatus);
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
        } catch (RestClientException ex) {
            log.error("Masters India searchgstin communication failure: {}", ex.getClass().getSimpleName());
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
        } catch (Exception ex) {
            log.error("Failed to parse Masters India searchgstin response: {}", ex.getClass().getSimpleName());
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
        }
    }

    private static String extractUpstreamErrorDetail(JsonNode rootNode) {
        if (rootNode == null) return "";
        if (rootNode.has("data") && rootNode.get("data").isTextual()) {
            return rootNode.get("data").asText();
        }
        if (rootNode.has("message") && rootNode.get("message").isTextual()) {
            return rootNode.get("message").asText();
        }
        if (rootNode.has("error_description") && rootNode.get("error_description").isTextual()) {
            return rootNode.get("error_description").asText();
        }
        return "";
    }

    private static boolean isTokenRejectionDetail(String detail) {
        if (detail == null || detail.isBlank()) return false;
        String lower = detail.toLowerCase(Locale.ROOT);
        return lower.contains("token") && (lower.contains("expired") || lower.contains("invalid") || lower.contains("unauthoriz"));
    }

    private static boolean isInvalidGstinDetail(String detail) {
        if (detail == null || detail.isBlank()) return false;
        String lower = detail.toLowerCase(Locale.ROOT);
        return lower.contains("gstin")
                || lower.contains("invalid")
                || lower.contains("not found")
                || lower.contains("no record")
                || lower.contains("inactive")
                || lower.contains("cancelled");
    }

    private static final class TokenUnauthorizedException extends Exception {
        private final int statusCode;

        private TokenUnauthorizedException(int statusCode) {
            this.statusCode = statusCode;
        }
    }
}
