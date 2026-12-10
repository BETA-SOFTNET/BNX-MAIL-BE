package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.OAuthAuthorizeRequest;
import com.btctech.mailapp.dto.OAuthTokenRequest;
import com.btctech.mailapp.service.OAuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/oauth")
@RequiredArgsConstructor
public class OAuthController {

    private final OAuthService oAuthService;
    private final JwtUtil jwtUtil;
    private final com.btctech.mailapp.repository.ExternalAppSessionRepository externalAppSessionRepository;
    private final com.btctech.mailapp.service.AuthService authService;
    private final com.btctech.mailapp.service.UserService userService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.btctech.mailapp.service.OAuthRevocationSseService oAuthRevocationSseService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.btctech.mailapp.repository.RefreshTokenRepository refreshTokenRepository;

    @GetMapping("/client/{clientId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getClientConfig(@PathVariable String clientId) {
        Map<String, Object> config = oAuthService.getClientPublicConfig(clientId);
        if (config == null) {
            return ResponseEntity.status(404).body(ApiResponse.error("Unknown OAuth client"));
        }
        return ResponseEntity.ok(ApiResponse.success(config, "OAuth client configuration retrieved"));
    }

    /**
     * Authenticated endpoint called by Auth UI after user logs in.
     * Validates the user's active session/token and issues a single-use authorization code.
     */
    @PostMapping("/authorize")
    public ResponseEntity<ApiResponse<Map<String, String>>> authorize(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @Valid @RequestBody OAuthAuthorizeRequest request) {

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return ResponseEntity.status(401).body(ApiResponse.error("Missing or invalid authorization token"));
        }

        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            return ResponseEntity.status(401).body(ApiResponse.error("Missing or invalid authorization token"));
        }

        String email;
        io.jsonwebtoken.Claims claims;
        try {
            claims = jwtUtil.extractAllClaims(token);
            email = jwtUtil.extractEmail(token);
            if (email == null || email.isBlank() || email.trim().toLowerCase().startsWith("temp_")
                    || !Boolean.TRUE.equals(jwtUtil.validateToken(token, email))) {
                return ResponseEntity.status(401).body(ApiResponse.error("Session token is invalid or expired"));
            }
        } catch (io.jsonwebtoken.ExpiredJwtException ex) {
            return ResponseEntity.status(401).body(ApiResponse.error("Session token is invalid or expired"));
        } catch (Exception ex) {
            return ResponseEntity.status(401).body(ApiResponse.error("Session token is invalid or expired"));
        }

        if (oAuthService.isExternalSessionRevoked(claims)) {
            log.warn("Rejected /api/oauth/authorize for revoked external session {} (client={})",
                    claims.get("session_id"), claims.get("client_id"));
            return ResponseEntity.status(401).body(ApiResponse.error(
                    OAuthService.REVOKED_ACCESS_MESSAGE, "SESSION_REVOKED"));
        }

        Long tokenUserId = jwtUtil.extractUserId(token);
        com.btctech.mailapp.entity.User user;
        try {
            user = resolveVerifiedUser(tokenUserId, email);
        } catch (Exception ex) {
            log.warn("Rejected /api/oauth/authorize: token identity verification failed ({})", ex.getMessage());
            return ResponseEntity.status(401).body(ApiResponse.error("Session token identity mismatch"));
        }
        if (user == null) {
            return ResponseEntity.status(401).body(ApiResponse.error("User account not found"));
        }
        if (Boolean.FALSE.equals(user.getActive())) {
            return ResponseEntity.status(403).body(ApiResponse.error("Account suspended"));
        }

        if (request.getExpectedUserId() != null && user.getId() != null
                && !request.getExpectedUserId().equals(user.getId())) {
            log.warn("Rejected /api/oauth/authorize: token userId {} does not match expectedUserId {}",
                    user.getId(), request.getExpectedUserId());
            return ResponseEntity.status(409).body(ApiResponse.error(
                    "Selected account does not match the active session. Please select the account again.",
                    "ACCOUNT_MISMATCH"));
        }

        if (request.getExpectedEmail() != null && !request.getExpectedEmail().trim().isEmpty()
                && !oAuthService.doesUserOwnIdentifier(user, request.getExpectedEmail())) {
            log.warn("Rejected /api/oauth/authorize: token userId {} does not own expectedEmail {}",
                    user.getId(), request.getExpectedEmail().trim());
            return ResponseEntity.status(409).body(ApiResponse.error(
                    "Selected account does not match the active session. Please select the account again.",
                    "ACCOUNT_MISMATCH"));
        }

        if (refreshTokenRepository != null && !OAuthService.isExternalTokenClaims(claims)) {
            var activeSessions = refreshTokenRepository.findAllByUserAndRevokedFalse(user);
            if (activeSessions == null || activeSessions.isEmpty()) {
                return ResponseEntity.status(401).body(ApiResponse.error(
                        "Session invalidated. Please login again.", "SESSION_INVALIDATED"));
            }
        }

        log.info("Generating auth code for client: {} and user: {}, redirectUri: {}",
                request.getClientId(), email, request.getRedirectUri());

        try {
            String code = oAuthService.generateAuthorizationCode(
                    request.getClientId(),
                    request.getRedirectUri(),
                    user.getId(),
                    email.trim(),
                    request.getState()
            );

            Map<String, String> data = new HashMap<>();
            data.put("code", code);
            data.put("state", request.getState());

            return ResponseEntity.ok(ApiResponse.success(data, "Authorization code generated"));
        } catch (OAuthService.AccountTypeRestrictionException ex) {
            log.warn("OAuth authorization restricted for client {}: {}", request.getClientId(), ex.getMessage());
            return ResponseEntity.status(403).body(ApiResponse.error(ex.getMessage(), "ACCOUNT_TYPE_REQUIRED"));
        } catch (IllegalArgumentException | IllegalStateException ex) {
            log.warn("OAuth authorization failed for client {}: {}", request.getClientId(), ex.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error(ex.getMessage()));
        } catch (RuntimeException ex) {
            log.error("OAuth authorization error for client {}: {}", request.getClientId(), ex.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error(ex.getMessage()));
        }
    }

    /**
     * Public endpoint called by Client App backend to exchange code for token.
     */
    @PostMapping("/token")
    public ResponseEntity<ApiResponse<Map<String, Object>>> token(
            @Valid @RequestBody OAuthTokenRequest request,
            jakarta.servlet.http.HttpServletRequest httpRequest) {

        log.info("Token exchange request for client: {}", request.getClientId());

        if (!"authorization_code".equals(request.getGrantType())) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Unsupported grant type"));
        }

        // Extract metadata
        String ipAddress = httpRequest.getHeader("X-Forwarded-For");
        if (ipAddress == null || ipAddress.isEmpty()) {
            ipAddress = httpRequest.getRemoteAddr();
        } else {
            ipAddress = ipAddress.split(",")[0].trim();
        }

        String userAgent = httpRequest.getHeader("User-Agent");

        try {
            OAuthService.OAuthTokenExchangeResult result = oAuthService.exchangeCodeForTokenWithProfile(
                    request.getCode(),
                    request.getClientId(),
                    request.getClientSecret(),
                    ipAddress,
                    userAgent
            );

            Map<String, Object> data = new HashMap<>();
            data.put("access_token", result.accessToken());
            data.put("token_type", "Bearer");
            data.put("expires_in", result.expiresInSeconds());
            data.put("user", result.userProfile());

            return ResponseEntity.ok(ApiResponse.success(data, "Token generated successfully"));
        } catch (OAuthService.AccountTypeRestrictionException ex) {
            log.warn("Token exchange rejected for client {}: {}", request.getClientId(), ex.getMessage());
            return ResponseEntity.status(403).body(ApiResponse.error(ex.getMessage(), "ACCOUNT_TYPE_REQUIRED"));
        } catch (IllegalArgumentException | IllegalStateException ex) {
            log.warn("Token exchange failed for client {}: {}", request.getClientId(), ex.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.error(ex.getMessage()));
        }
    }

    /**
     * Check if an OAuth session / token is still active or revoked.
     * Used by client apps (Beta Website, Beta Storage, etc.) for session heartbeats and active check.
     */
    @GetMapping("/check-session")
    public ResponseEntity<ApiResponse<Map<String, Object>>> checkSession(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return ResponseEntity.status(401).body(ApiResponse.error("Missing or invalid authorization token"));
        }

        String token = authHeader.substring(7);
        try {
            var claims = jwtUtil.extractAllClaims(token);
            String email = jwtUtil.extractEmail(token);
            if (!Boolean.TRUE.equals(jwtUtil.validateToken(token, email))) {
                return ResponseEntity.status(401).body(ApiResponse.error("Session token is invalid or expired"));
            }

            if (oAuthService.isExternalSessionRevoked(claims)) {
                log.warn("OAuth session {} is marked revoked or removed (client={})",
                        claims.get("session_id"), claims.get("client_id"));
                return ResponseEntity.status(401).body(ApiResponse.error(
                        OAuthService.REVOKED_ACCESS_MESSAGE, "SESSION_REVOKED"));
            }

            Map<String, Object> data = new HashMap<>();
            data.put("active", true);
            data.put("email", email);
            data.put("sessionId", claims.get("session_id"));
            data.put("clientId", claims.get("client_id"));
            data.put("appName", claims.get("app_name"));
            return ResponseEntity.ok(ApiResponse.success(data, "Session is active"));
        } catch (Exception e) {
            log.warn("Token check failed: {}", e.getMessage());
            return ResponseEntity.status(401).body(ApiResponse.error("Session token is invalid or expired"));
        }
    }

    /**
     * Real-time Server-Sent Events (SSE) stream for external OAuth session revocation.
     */
    @GetMapping(value = "/events", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.SseEmitter> streamSessionEvents(
            @RequestParam(value = "token", required = false) String tokenParam,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        String token = null;
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            token = authHeader.substring(7).trim();
        } else if (tokenParam != null && !tokenParam.trim().isEmpty()) {
            token = tokenParam.trim();
        }

        if (token == null || token.isEmpty()) {
            return ResponseEntity.status(401).build();
        }

        try {
            var claims = jwtUtil.extractAllClaims(token);
            String email = jwtUtil.extractEmail(token);
            if (email == null || !Boolean.TRUE.equals(jwtUtil.validateToken(token, email))) {
                return ResponseEntity.status(401).build();
            }

            Object uidObj = claims.get("userId");
            Long userId = uidObj instanceof Number ? ((Number) uidObj).longValue() : null;
            if (userId == null) {
                var u = userService.getUserByEmailOrUsername(email);
                if (u != null) {
                    userId = u.getId();
                }
            }
            String clientId = claims.get("client_id") != null ? claims.get("client_id").toString() : null;
            String appName = claims.get("app_name") != null ? claims.get("app_name").toString() : null;
            Long sessionId = null;
            if (claims.get("session_id") != null) {
                try {
                    sessionId = Long.valueOf(claims.get("session_id").toString());
                } catch (NumberFormatException ignored) {}
            }

            if (oAuthRevocationSseService == null) {
                return ResponseEntity.status(503).build();
            }

            if (oAuthService.isExternalSessionRevoked(claims)) {
                return ResponseEntity.ok(oAuthRevocationSseService.immediateRevokedEmitter(
                        userId, clientId, sessionId, appName, email, OAuthService.REVOKED_ACCESS_MESSAGE));
            }

            return ResponseEntity.ok(oAuthRevocationSseService.subscribe(userId, clientId, sessionId, email));
        } catch (Exception e) {
            return ResponseEntity.status(401).build();
        }
    }

    /**
     * RFC 7662 OAuth 2.0 Token Introspection.
     */
    @PostMapping("/introspect")
    public ResponseEntity<Map<String, Object>> introspect(
            @RequestBody(required = false) Map<String, String> body,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        String token = body != null ? body.get("token") : null;
        if ((token == null || token.isEmpty()) && authHeader != null && authHeader.startsWith("Bearer ")) {
            token = authHeader.substring(7);
        }

        Map<String, Object> result = new HashMap<>();
        if (token == null || token.isEmpty()) {
            result.put("active", false);
            return ResponseEntity.ok(result);
        }

        try {
            var claims = jwtUtil.extractAllClaims(token);
            String email = jwtUtil.extractEmail(token);
            if (!Boolean.TRUE.equals(jwtUtil.validateToken(token, email))) {
                result.put("active", false);
                return ResponseEntity.ok(result);
            }

            if (oAuthService.isExternalSessionRevoked(claims)) {
                result.put("active", false);
                result.put("revoked", true);
                result.put("error", "session_revoked");
                result.put("message", OAuthService.REVOKED_ACCESS_MESSAGE);
                return ResponseEntity.ok(result);
            }

            result.put("active", true);
            result.put("sub", email);
            result.put("client_id", claims.get("client_id"));
            result.put("app_name", claims.get("app_name"));
            result.put("session_id", claims.get("session_id"));
            result.put("exp", claims.getExpiration() != null ? claims.getExpiration().getTime() / 1000 : null);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            result.put("active", false);
            return ResponseEntity.ok(result);
        }
    }

    /**
     * RFC 7009 OAuth 2.0 Token Revocation.
     */
    @PostMapping("/revoke")
    public ResponseEntity<ApiResponse<Void>> revokeToken(
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        String token = body != null && body.containsKey("token") ? (String) body.get("token") : null;
        Object sessionIdObj = body != null ? body.get("sessionId") : null;

        if (token == null && authHeader != null && authHeader.startsWith("Bearer ")) {
            token = authHeader.substring(7);
        }

        Long sessionId = null;
        if (sessionIdObj != null) {
            sessionId = Long.valueOf(sessionIdObj.toString());
        } else if (token != null && !token.isEmpty()) {
            try {
                var claims = jwtUtil.extractAllClaims(token);
                if (claims.get("session_id") != null) {
                    sessionId = Long.valueOf(claims.get("session_id").toString());
                }
            } catch (Exception ignored) {}
        }

        if (sessionId != null) {
            var sessionOpt = externalAppSessionRepository.findById(sessionId);
            if (sessionOpt.isPresent()) {
                var s = sessionOpt.get();
                authService.revokeExternalSession(s.getId(), s.getUser());
                log.info("✓ Revoked token/session {} via /api/oauth/revoke", sessionId);
            }
        }

        return ResponseEntity.ok(ApiResponse.success(null, "Token revoked successfully"));
    }

    /**
     * Standard UserInfo endpoint for connected apps.
     */
    @GetMapping("/userinfo")
    public ResponseEntity<ApiResponse<Map<String, Object>>> userInfo(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return ResponseEntity.status(401).body(ApiResponse.error("Missing or invalid authorization token"));
        }

        String token = authHeader.substring(7).trim();
        try {
            var claims = jwtUtil.extractAllClaims(token);
            String email = jwtUtil.extractEmail(token);
            if (email == null || !Boolean.TRUE.equals(jwtUtil.validateToken(token, email))) {
                return ResponseEntity.status(401).body(ApiResponse.error("Invalid or expired token"));
            }

            if (oAuthService.isExternalSessionRevoked(claims)) {
                log.warn("OAuth session {} is marked revoked or removed on /userinfo", claims.get("session_id"));
                return ResponseEntity.status(401).body(ApiResponse.error(
                        OAuthService.REVOKED_ACCESS_MESSAGE, "SESSION_REVOKED"));
            }

            Long tokenUserId = jwtUtil.extractUserId(token);
            com.btctech.mailapp.entity.User user = resolveVerifiedUser(tokenUserId, email);
            if (user == null || Boolean.FALSE.equals(user.getActive())) {
                return ResponseEntity.status(401).body(ApiResponse.error("User not found"));
            }

            Map<String, Object> data = oAuthService.buildUserProfileData(user);
            return ResponseEntity.ok(ApiResponse.success(data, "User info retrieved"));
        } catch (Exception e) {
            return ResponseEntity.status(401).body(ApiResponse.error("Invalid or expired token"));
        }
    }

    private com.btctech.mailapp.entity.User resolveVerifiedUser(Long tokenUserId, String subject) {
        String cleanSubject = subject != null ? subject.trim() : "";
        if (tokenUserId != null) {
            return userService.resolveUserFromClaims(tokenUserId, cleanSubject);
        }
        if (cleanSubject.isEmpty()) {
            return null;
        }
        return userService.getUserByEmailOrUsername(cleanSubject);
    }
}
