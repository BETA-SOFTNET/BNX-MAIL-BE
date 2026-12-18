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
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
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

    @Value("${mastersindia.client-id:${MASTERS_INDIA_CLIENT_ID:}}")
    private String clientId;

    @Value("${mastersindia.client-secret:${MASTERS_INDIA_CLIENT_SECRET:}}")
    private String clientSecret;

    @Value("${mastersindia.username:${MASTERS_INDIA_USERNAME:}}")
    private String username;

    @Value("${mastersindia.password:${MASTERS_INDIA_PASSWORD:}}")
    private String password;

    @Value("${mastersindia.api-base-url:${MASTERS_INDIA_API_BASE_URL:https://commonapi.mastersindia.co}}")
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
        template.getMessageConverters().add(0, new StringHttpMessageConverter(StandardCharsets.UTF_8));
        template.getMessageConverters().add(1, converter);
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
        headers.setAccept(Collections.singletonList(MediaType.APPLICATION_JSON));

        HttpEntity<MastersIndiaAuthRequest> request = new HttpEntity<>(authRequest, headers);

        log.info("Requesting Masters India OAuth access token from {}", url);

        try {
            ResponseEntity<String> response =
                    restTemplate.postForEntity(url, request, String.class);

            String rawBody = response != null ? response.getBody() : null;
            if (response == null || !response.getStatusCode().is2xxSuccessful() || isBlank(rawBody)) {
                log.error("Masters India auth failed with HTTP status={}, contentType={}, body={}",
                        response != null ? response.getStatusCode() : "null",
                        response != null ? response.getHeaders().getContentType() : "null",
                        sanitizeResponseBodyForLog(rawBody));
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_FAILED", MSG_SERVICE_UNAVAILABLE);
            }

            JsonNode rootNode;
            try {
                rootNode = GST_OBJECT_MAPPER.readTree(rawBody);
            } catch (Exception parseEx) {
                log.error("Masters India auth returned non-JSON payload (status={}, contentType={}): body={}",
                        response.getStatusCode(),
                        response.getHeaders().getContentType(),
                        sanitizeResponseBodyForLog(rawBody));
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_INVALID_RESPONSE", MSG_SERVICE_UNAVAILABLE);
            }

            MastersIndiaAuthResponse authBody = GST_OBJECT_MAPPER.treeToValue(rootNode, MastersIndiaAuthResponse.class);
            if (authBody == null || authBody.hasError()) {
                String summary = authBody != null ? authBody.resolveErrorSummary() : null;
                log.error("Masters India auth endpoint returned error payload (status={}): summary={}, body={}",
                        response.getStatusCode(),
                        sanitizeTextForLog(summary != null ? summary : "unspecified"),
                        redactConfiguredSecrets(sanitizeResponseBodyForLog(rawBody)));
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_FAILED", MSG_SERVICE_UNAVAILABLE);
            }

            String accessToken = authBody.resolveAccessToken();
            if (accessToken == null || accessToken.isBlank()) {
                log.error("Masters India auth response missing non-blank access_token (status={}): body={}",
                        response.getStatusCode(), redactConfiguredSecrets(sanitizeResponseBodyForLog(rawBody)));
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_INVALID_RESPONSE", MSG_SERVICE_UNAVAILABLE);
            }

            Long expiresIn = resolveExpiresInFlexible(authBody, rootNode);
            if (expiresIn == null || expiresIn.longValue() <= 0L) {
                log.error("Masters India auth response has invalid or missing expires_in (status={}, expires_in={}): body={}",
                        response.getStatusCode(), expiresIn, redactConfiguredSecrets(sanitizeResponseBodyForLog(rawBody)));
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
            log.error("Masters India auth HTTP error: status={}, body={}",
                    ex.getStatusCode(), redactConfiguredSecrets(sanitizeResponseBodyForLog(ex.getResponseBodyAsString())));
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_AUTH_FAILED", MSG_SERVICE_UNAVAILABLE);
        } catch (RestClientException ex) {
            invalidateTokenCache();
            log.error("Masters India auth communication failure: {} - {}",
                    ex.getClass().getSimpleName(), redactConfiguredSecrets(sanitizeTextForLog(ex.getMessage())));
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
        headers.setAccept(Collections.singletonList(MediaType.APPLICATION_JSON));
        headers.setBearerAuth(token);
        if (!isBlank(clientId)) {
            headers.set("client_id", clientId.trim());
        }

        HttpEntity<Void> request = new HttpEntity<>(headers);
        log.info("Calling Masters India GSTIN lookup for {}", cleanGstin);

        try {
            ResponseEntity<String> rawResponse =
                    restTemplate.exchange(url, HttpMethod.GET, request, String.class);

            String rawBody = rawResponse != null ? rawResponse.getBody() : null;
            if (rawResponse == null || !rawResponse.getStatusCode().is2xxSuccessful() || isBlank(rawBody)) {
                log.error("Masters India searchgstin returned status={}, contentType={}, body={}",
                        rawResponse != null ? rawResponse.getStatusCode() : "null",
                        rawResponse != null ? rawResponse.getHeaders().getContentType() : "null",
                        sanitizeResponseBodyForLog(rawBody));
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
            }

            JsonNode rootNode = GST_OBJECT_MAPPER.readTree(rawBody);
            if (isUpstreamErrorFlagSet(rootNode)) {
                String upstreamDetail = extractUpstreamErrorDetail(rootNode);
                if (isTokenRejectionDetail(upstreamDetail)) {
                    throw new TokenUnauthorizedException(HttpStatus.UNAUTHORIZED.value());
                }
                if (isInvalidGstinDetail(upstreamDetail)) {
                    log.warn("Masters India reported invalid/inactive GSTIN for {}: {}",
                            cleanGstin, sanitizeTextForLog(upstreamDetail));
                    throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_GSTIN", MSG_INVALID_GSTIN);
                }
                log.error("Masters India searchgstin returned error response for {} (status={}): detail={}, body={}",
                        cleanGstin, rawResponse.getStatusCode(),
                        sanitizeTextForLog(upstreamDetail), sanitizeResponseBodyForLog(rawBody));
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
            }

            JsonNode dataNode = rootNode.get("data");
            if (dataNode == null || dataNode.isNull()) {
                String upstreamDetail = extractUpstreamErrorDetail(rootNode);
                if (isInvalidGstinDetail(upstreamDetail)) {
                    throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_GSTIN", MSG_INVALID_GSTIN);
                }
                log.warn("Masters India searchgstin returned empty data for {}: body={}",
                        cleanGstin, sanitizeResponseBodyForLog(rawBody));
                throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_GSTIN", MSG_INVALID_GSTIN);
            }
            if (!dataNode.isObject()) {
                String nonObjectData = dataNode.isTextual() ? dataNode.asText() : dataNode.toString();
                if (isTokenRejectionDetail(nonObjectData)) {
                    throw new TokenUnauthorizedException(HttpStatus.UNAUTHORIZED.value());
                }
                if (dataNode.isArray() && dataNode.isEmpty() || isInvalidGstinDetail(nonObjectData)) {
                    log.warn("Masters India searchgstin returned non-matching GSTIN data for {}: {}",
                            cleanGstin, sanitizeTextForLog(nonObjectData));
                    throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_GSTIN", MSG_INVALID_GSTIN);
                }
                log.error("Masters India searchgstin returned unexpected non-object data for {}: body={}",
                        cleanGstin, sanitizeResponseBodyForLog(rawBody));
                throw new GstVerificationException(
                        HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
            }

            MastersIndiaGstResponse.GstData gstData =
                    GST_OBJECT_MAPPER.treeToValue(dataNode, MastersIndiaGstResponse.GstData.class);
            return MastersIndiaGstResponse.builder()
                    .error(false)
                    .data(gstData)
                    .build();
        } catch (TokenUnauthorizedException ex) {
            throw ex;
        } catch (GstVerificationException ex) {
            throw ex;
        } catch (HttpStatusCodeException ex) {
            int rawStatus = ex.getStatusCode().value();
            String errBody = ex.getResponseBodyAsString();
            String errDetail = extractErrorDetailFromString(errBody);
            if (rawStatus == HttpStatus.UNAUTHORIZED.value()
                    || rawStatus == HttpStatus.FORBIDDEN.value()
                    || isTokenRejectionDetail(errDetail)) {
                throw new TokenUnauthorizedException(rawStatus);
            }
            if (rawStatus == HttpStatus.BAD_REQUEST.value() || rawStatus == HttpStatus.NOT_FOUND.value()) {
                log.warn("Masters India searchgstin rejected GSTIN {} with status={}, detail={}",
                        cleanGstin, rawStatus, sanitizeTextForLog(errDetail));
                throw new GstVerificationException(HttpStatus.BAD_REQUEST, "INVALID_GSTIN", MSG_INVALID_GSTIN);
            }
            log.error("Masters India searchgstin HTTP failure: status={}, body={}",
                    rawStatus, sanitizeResponseBodyForLog(errBody));
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
        } catch (RestClientException ex) {
            log.error("Masters India searchgstin communication failure: {} - {}",
                    ex.getClass().getSimpleName(), sanitizeTextForLog(ex.getMessage()));
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
        } catch (Exception ex) {
            log.error("Failed to parse Masters India searchgstin response: {}", ex.getClass().getSimpleName());
            throw new GstVerificationException(
                    HttpStatus.SERVICE_UNAVAILABLE, "GST_SERVICE_UNAVAILABLE", MSG_SERVICE_UNAVAILABLE);
        }
    }

    private static Long resolveExpiresInFlexible(MastersIndiaAuthResponse authBody, JsonNode rootNode) {
        Long direct = authBody.resolveExpiresIn();
        if (direct != null) {
            return direct;
        }
        if (rootNode == null) {
            return null;
        }
        JsonNode candidate = rootNode.get("expiresIn");
        if (candidate == null || candidate.isNull()) {
            JsonNode dataNode = rootNode.get("data");
            if (dataNode != null && dataNode.isObject()) {
                candidate = dataNode.get("expiresIn");
            }
        }
        if (candidate != null && !candidate.isNull()) {
            if (candidate.isNumber()) {
                return candidate.asLong();
            }
            if (candidate.isTextual()) {
                try {
                    return Long.parseLong(candidate.asText().trim());
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static boolean isUpstreamErrorFlagSet(JsonNode rootNode) {
        if (rootNode == null || !rootNode.has("error") || rootNode.get("error").isNull()) {
            return false;
        }
        JsonNode errNode = rootNode.get("error");
        if (errNode.isBoolean()) {
            return errNode.asBoolean();
        }
        if (errNode.isNumber()) {
            return errNode.asLong() != 0L;
        }
        if (errNode.isTextual()) {
            String text = errNode.asText().trim();
            return !text.isEmpty() && !"false".equalsIgnoreCase(text) && !"0".equals(text);
        }
        return true;
    }

    private static String extractErrorDetailFromString(String rawBody) {
        if (isBlank(rawBody)) return "";
        try {
            JsonNode node = GST_OBJECT_MAPPER.readTree(rawBody);
            return extractUpstreamErrorDetail(node);
        } catch (Exception ignored) {
            return rawBody.trim();
        }
    }

    private static String extractUpstreamErrorDetail(JsonNode rootNode) {
        if (rootNode == null) return "";
        if (rootNode.has("error") && rootNode.get("error").isTextual()
                && !"true".equalsIgnoreCase(rootNode.get("error").asText().trim())
                && !"false".equalsIgnoreCase(rootNode.get("error").asText().trim())) {
            return rootNode.get("error").asText();
        }
        if (rootNode.has("data") && rootNode.get("data").isTextual()) {
            return rootNode.get("data").asText();
        }
        if (rootNode.has("message") && rootNode.get("message").isTextual()) {
            return rootNode.get("message").asText();
        }
        if (rootNode.has("error_description") && rootNode.get("error_description").isTextual()) {
            return rootNode.get("error_description").asText();
        }
        if (rootNode.has("errors") && rootNode.get("errors").isTextual()) {
            return rootNode.get("errors").asText();
        }
        if (rootNode.has("data") && rootNode.get("data").isObject() && rootNode.get("data").has("message")) {
            return rootNode.get("data").get("message").asText("");
        }
        return "";
    }

    private String redactConfiguredSecrets(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        if (!isBlank(clientSecret)) {
            result = result.replace(clientSecret, "[REDACTED]");
        }
        if (!isBlank(password)) {
            result = result.replace(password, "[REDACTED]");
        }
        if (!isBlank(cachedAccessToken)) {
            result = result.replace(cachedAccessToken, "[REDACTED]");
        }
        return result;
    }

    static String sanitizeResponseBodyForLog(String rawBody) {
        if (isBlank(rawBody)) {
            return "<empty>";
        }
        String sanitized = rawBody
                .replaceAll("(?i)\"(access_token|refresh_token|client_secret|password|token)\"\\s*:\\s*\"[^\"]*\"",
                        "\"$1\":\"[REDACTED]\"")
                .replaceAll("(?i)Bearer\\s+[A-Za-z0-9._-]+", "Bearer [REDACTED]");
        return sanitizeTextForLog(sanitized);
    }

    private static String sanitizeTextForLog(String value) {
        if (value == null) return "";
        String cleaned = value.replaceAll("[\\r\\n]+", " ").trim();
        return cleaned.length() > 400 ? cleaned.substring(0, 400) + "...(truncated)" : cleaned;
    }

    private static boolean isTokenRejectionDetail(String detail) {
        if (detail == null || detail.isBlank()) return false;
        String lower = detail.toLowerCase(Locale.ROOT);
        return (lower.contains("token") || lower.contains("client_id") || lower.contains("auth"))
                && (lower.contains("expired") || lower.contains("invalid") || lower.contains("unauthoriz"));
    }

    private static boolean isInvalidGstinDetail(String detail) {
        if (detail == null || detail.isBlank()) return false;
        String lower = detail.toLowerCase(Locale.ROOT);
        return lower.contains("gstin")
                || lower.contains("invalid")
                || lower.contains("not found")
                || lower.contains("no record")
                || lower.contains("inactive")
                || lower.contains("cancelled")
                || lower.contains("suspended")
                || lower.contains("does not exist");
    }

    private static final class TokenUnauthorizedException extends Exception {
        private final int statusCode;

        private TokenUnauthorizedException(int statusCode) {
            this.statusCode = statusCode;
        }
    }
}
