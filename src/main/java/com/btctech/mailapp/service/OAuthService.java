package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.entity.ClientApp;
import com.btctech.mailapp.repository.ClientAppRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class OAuthService {

    private final ClientAppRepository clientAppRepository;
    private final com.btctech.mailapp.repository.UserRepository userRepository;
    private final com.btctech.mailapp.repository.ExternalAppSessionRepository externalAppSessionRepository;
    private final JwtUtil jwtUtil;
    private com.btctech.mailapp.repository.MailAccountRepository mailAccountRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMailAccountRepository(com.btctech.mailapp.repository.MailAccountRepository mailAccountRepository) {
        this.mailAccountRepository = mailAccountRepository;
    }

    public static final String REVOKED_ACCESS_MESSAGE =
            "Your application access has been revoked. Please sign in again to continue.";

    public static class AccountTypeRestrictionException extends RuntimeException {
        private final String requiredAccountType;

        public AccountTypeRestrictionException(String requiredAccountType, String message) {
            super(message);
            this.requiredAccountType = requiredAccountType;
        }

        public String getRequiredAccountType() {
            return requiredAccountType;
        }
    }

    public record OAuthTokenExchangeResult(
            String accessToken,
            long expiresInSeconds,
            Map<String, Object> userProfile
    ) {}

    // In-memory store for authorization codes (code -> data)
    // In production, use Redis or Database with expiration
    private final Map<String, AuthCodeData> codeStore = new ConcurrentHashMap<>();

    public String generateAuthorizationCode(String clientId, String redirectUri, String email) {
        return generateAuthorizationCode(clientId, redirectUri, null, email, null);
    }

    public String generateAuthorizationCode(String clientId, String redirectUri, String email, String state) {
        return generateAuthorizationCode(clientId, redirectUri, null, email, state);
    }

    public String generateAuthorizationCode(
            String clientId,
            String redirectUri,
            Long expectedUserId,
            String email,
            String state) {
        ClientApp client = clientAppRepository.findByClientId(clientId)
                .orElseThrow(() -> new IllegalArgumentException("Invalid client_id"));

        if (state != null && containsControlChars(state)) {
            throw new IllegalArgumentException("Invalid OAuth state parameter");
        }

        String configuredUri = client.getRedirectUri();
        boolean match = isRedirectUriMatch(configuredUri, redirectUri);

        if (!match) {
            log.error("OAuth redirect URI validation failed for client '{}'. Incoming: '{}', Configured: '{}'",
                    clientId, redirectUri, configuredUri);
            throw new IllegalArgumentException("Invalid redirect_uri: " + redirectUri);
        }

        com.btctech.mailapp.entity.User user = resolveUserByIdOrIdentifier(expectedUserId, email);
        if (Boolean.FALSE.equals(user.getActive())) {
            throw new IllegalStateException("Account suspended");
        }
        validateAccountEligibility(client, user);

        String resolvedSubject = resolveTokenSubject(user);
        String canonicalEmail = resolveCanonicalEmail(user);
        String storedIdentifier = !resolvedSubject.isEmpty()
                ? resolvedSubject
                : (!canonicalEmail.isEmpty() ? canonicalEmail : (email != null ? email.trim() : ""));

        String code = UUID.randomUUID().toString();
        codeStore.put(code, new AuthCodeData(
                clientId,
                user.getId(),
                storedIdentifier,
                redirectUri != null ? redirectUri.trim() : "",
                state,
                System.currentTimeMillis() + 300000)); // 5 mins expiry
        return code;
    }

    @org.springframework.transaction.annotation.Transactional
    public String exchangeCodeForToken(String code, String clientId, String clientSecret, String ipAddress, String userAgent) {
        return exchangeCodeForTokenWithProfile(code, clientId, clientSecret, ipAddress, userAgent).accessToken();
    }

    @org.springframework.transaction.annotation.Transactional
    public OAuthTokenExchangeResult exchangeCodeForTokenWithProfile(
            String code,
            String clientId,
            String clientSecret,
            String ipAddress,
            String userAgent) {
        if (code == null || code.trim().isEmpty()) {
            throw new IllegalArgumentException("Invalid or expired authorization code");
        }

        AuthCodeData data = codeStore.remove(code);
        if (data == null) {
            throw new IllegalArgumentException("Invalid or expired authorization code");
        }

        if (System.currentTimeMillis() > data.expiry()) {
            throw new IllegalArgumentException("Authorization code expired");
        }

        ClientApp client = clientAppRepository.findByClientId(clientId)
                .orElseThrow(() -> new IllegalArgumentException("Invalid client_id"));

        if (!client.getClientSecret().equals(clientSecret)) {
            throw new IllegalArgumentException("Invalid client_secret");
        }

        if (!data.clientId().equals(clientId)) {
            throw new IllegalArgumentException("Code was not issued to this client");
        }

        // 1. Resolve authoritative user via userId + identifier (prevents cross-account mixing)
        String cleanIdentifier = data.email() != null ? data.email().trim() : "";
        com.btctech.mailapp.entity.User user = resolveUserByIdOrIdentifier(data.userId(), cleanIdentifier);
        if (Boolean.FALSE.equals(user.getActive())) {
            throw new IllegalStateException("Account suspended");
        }
        validateAccountEligibility(client, user);

        // 2. Record SSO Session immediately without blocking on external GeoIP calls
        String tokenJti = UUID.randomUUID().toString();
        com.btctech.mailapp.entity.ExternalAppSession session = com.btctech.mailapp.entity.ExternalAppSession.builder()
                .user(user)
                .clientApp(client)
                .ipAddress(ipAddress)
                .userAgent(userAgent)
                .location(null)
                .latitude(null)
                .longitude(null)
                .revoked(false)
                .tokenJti(tokenJti)
                .build();
        session = externalAppSessionRepository.save(session);
        final Long createdSessionId = session.getId();

        if (createdSessionId != null && isPublicGeoIp(ipAddress)) {
            final String finalIp = ipAddress.trim();
            java.util.concurrent.CompletableFuture.runAsync(() -> resolveExternalSessionGeoIpAsync(createdSessionId, finalIp));
        }

        // 3. Remove code after single use (already removed atomically above; ensure absent)
        codeStore.remove(code);

        // 4. Generate a token for the client app carrying verified user, profile, client, and session metadata
        Map<String, Object> profile = buildUserProfileData(user);
        String canonicalEmail = profile.get("email") != null ? String.valueOf(profile.get("email")) : "";
        Map<String, Object> claims = new java.util.HashMap<>();
        if (user.getId() != null) {
            claims.put("userId", user.getId());
            boolean primary = Boolean.TRUE.equals(user.getIsPrimary())
                    || (user.getAccountType() == com.btctech.mailapp.entity.AccountType.BUSINESS
                            && "ORG_ADMIN".equalsIgnoreCase(user.getRole()));
            claims.put("isPrimary", primary);
            claims.put("is_primary", primary);
        }
        claims.put("email", canonicalEmail);
        if (profile.get("username") != null) {
            claims.put("username", profile.get("username"));
        }
        if (profile.get("firstName") != null) {
            claims.put("firstName", profile.get("firstName"));
        }
        if (profile.get("lastName") != null) {
            claims.put("lastName", profile.get("lastName"));
        }
        claims.put("name", profile.get("name"));
        claims.put("fullName", profile.get("fullName"));
        if (profile.get("accountType") != null) {
            claims.put("accountType", profile.get("accountType"));
        }
        if (profile.get("role") != null) {
            claims.put("role", profile.get("role"));
        }
        claims.put("app_name", client.getAppName());
        claims.put("client_id", client.getClientId());
        claims.put("session_id", session.getId());
        claims.put("jti", tokenJti);
        claims.put("token_type", "oauth_access_token");
        
        if (Boolean.TRUE.equals(user.getIsSubId()) && user.getParent() != null) {
            claims.put("is_sub_id", true);
            String parentEmail = user.getParent().getEmail();
            if (parentEmail == null || !parentEmail.contains("@")) {
                parentEmail = user.getParent().getUsername() + "@bnxmail.com";
            }
            claims.put("parent_account", parentEmail);
            
            if (user.getPermissions() != null && !user.getPermissions().isEmpty()) {
                claims.put("permissions", user.getPermissions());
            }

            if (user.getBranchId() != null) {
                claims.put("branch_id", user.getBranchId());
                claims.put("branchId", user.getBranchId());
            }
            if (user.getBranchName() != null) {
                claims.put("branch_name", user.getBranchName());
                claims.put("branchName", user.getBranchName());
            }
        }
        
        String resolvedSubject = resolveTokenSubject(user);
        String tokenSubject = !resolvedSubject.isEmpty()
                ? resolvedSubject
                : (!canonicalEmail.isEmpty() ? canonicalEmail : cleanIdentifier);
        String accessToken = jwtUtil.generateTokenWithClaims(claims, tokenSubject);
        long expiresIn = 3600L;
        try {
            Long calc = jwtUtil.getExpirationSeconds(accessToken);
            if (calc != null) {
                expiresIn = calc;
            }
        } catch (Exception ignored) {}

        return new OAuthTokenExchangeResult(accessToken, expiresIn, profile);
    }

    public Map<String, Object> getClientPublicConfig(String clientId) {
        if (clientId == null || clientId.trim().isEmpty()) {
            return null;
        }
        return clientAppRepository.findByClientId(clientId.trim())
                .map(client -> {
                    String requiredType = client.getRequiredAccountType() != null
                            ? client.getRequiredAccountType().trim().toUpperCase(java.util.Locale.ROOT)
                            : null;
                    if (requiredType != null && requiredType.isEmpty()) {
                        requiredType = null;
                    }
                    Map<String, Object> config = new java.util.HashMap<>();
                    config.put("clientId", client.getClientId());
                    config.put("appName", client.getAppName());
                    config.put("requiredAccountType", requiredType);
                    config.put("requiresBusinessAccount", "BUSINESS".equals(requiredType));
                    return config;
                })
                .orElse(null);
    }

    public void validateAccountEligibility(ClientApp client, com.btctech.mailapp.entity.User user) {
        if (client == null || user == null) {
            return;
        }
        String requiredType = client.getRequiredAccountType() != null
                ? client.getRequiredAccountType().trim().toUpperCase(java.util.Locale.ROOT)
                : "";
        if (requiredType.isEmpty()) {
            return;
        }
        String actualType = user.getAccountType() != null
                ? user.getAccountType().name().toUpperCase(java.util.Locale.ROOT)
                : "PUBLIC";
        if ("BUSINESS".equals(requiredType) && !"BUSINESS".equals(actualType)) {
            throw new AccountTypeRestrictionException("BUSINESS", "This application requires a Business account.");
        }
        if ("CHILD".equals(requiredType) && !"CHILD".equals(actualType)) {
            throw new AccountTypeRestrictionException("CHILD", "This application is restricted to Child accounts.");
        }
    }

    public Map<String, Object> buildUserProfileData(com.btctech.mailapp.entity.User user) {
        String canonicalEmail = resolveCanonicalEmail(user);
        String firstName = user.getFirstName() != null ? user.getFirstName().trim() : null;
        String lastName = user.getLastName() != null ? user.getLastName().trim() : null;
        String fullName = ((firstName != null ? firstName : "") + " " + (lastName != null ? lastName : "")).trim();
        if (fullName.isEmpty()) {
            if (user.getDisplayName() != null && !user.getDisplayName().trim().isEmpty()) {
                fullName = user.getDisplayName().trim();
            } else if (user.getUsername() != null && !user.getUsername().trim().isEmpty()) {
                fullName = user.getUsername().trim();
            } else {
                fullName = canonicalEmail;
            }
        }
        String accountType = user.getAccountType() != null ? user.getAccountType().name() : "PUBLIC";

        Map<String, Object> data = new java.util.HashMap<>();
        data.put("id", user.getId());
        data.put("userId", user.getId());
        data.put("sub", canonicalEmail);
        data.put("email", canonicalEmail);
        data.put("username", user.getUsername());
        data.put("firstName", user.getFirstName());
        data.put("lastName", user.getLastName());
        data.put("name", fullName);
        data.put("fullName", fullName);
        data.put("displayName", user.getDisplayName() != null && !user.getDisplayName().trim().isEmpty()
                ? user.getDisplayName().trim()
                : fullName);
        data.put("accountType", accountType);
        data.put("role", user.getRole());
        data.put("profilePictureUrl", user.getProfilePicture() != null && user.getUsername() != null
                ? "/api/users/profile-picture/" + user.getUsername()
                : null);
        return data;
    }

    private String resolveTokenSubject(com.btctech.mailapp.entity.User user) {
        if (user == null) {
            return "";
        }
        if (mailAccountRepository != null && user.getId() != null) {
            try {
                List<com.btctech.mailapp.entity.MailAccount> boxes = mailAccountRepository.findByUserId(user.getId());
                if (boxes != null && !boxes.isEmpty()) {
                    var primary = boxes.stream()
                            .filter(b -> Boolean.TRUE.equals(b.getIsPrimary()) && b.getEmail() != null && !b.getEmail().isBlank())
                            .findFirst()
                            .or(() -> boxes.stream().filter(b -> b.getEmail() != null && !b.getEmail().isBlank()).findFirst());
                    if (primary.isPresent()) {
                        return primary.get().getEmail().trim().toLowerCase(java.util.Locale.ROOT);
                    }
                }
            } catch (Exception ignored) {}
        }
        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            return user.getEmail().trim().toLowerCase(java.util.Locale.ROOT);
        }
        if (user.getUsername() != null && !user.getUsername().isBlank()) {
            return user.getUsername().trim().toLowerCase(java.util.Locale.ROOT);
        }
        return "";
    }

    private String resolveCanonicalEmail(com.btctech.mailapp.entity.User user) {
        String ownedIdentifier = resolveTokenSubject(user);
        if (ownedIdentifier.isEmpty()) {
            return "";
        }
        return ownedIdentifier.contains("@") ? ownedIdentifier : ownedIdentifier + "@bnxmail.com";
    }

    private com.btctech.mailapp.entity.User resolveUserByIdOrIdentifier(Long userId, String identifier) {
        if (userId != null) {
            var byId = userRepository.findById(userId);
            if (byId.isPresent()) {
                return byId.get();
            }
        }
        return resolveUserByIdentifier(identifier);
    }

    private boolean isRedirectUriMatch(String configuredUri, String incomingUri) {
        if (configuredUri == null || incomingUri == null) {
            return false;
        }

        java.net.URI incomingParsed = parseAndValidateIncomingUri(incomingUri);
        if (incomingParsed == null) {
            return false;
        }

        List<String> configuredList = java.util.Arrays.stream(configuredUri.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toList());

        for (String conf : configuredList) {
            if (matchSingleUri(conf, incomingParsed)) {
                return true;
            }
        }
        return false;
    }

    private java.net.URI parseAndValidateIncomingUri(String incomingUri) {
        String candidate = incomingUri != null ? incomingUri.trim() : "";
        if (candidate.isEmpty() || hasUnsafeRedirectCharacters(candidate)) {
            return null;
        }

        if (!candidate.matches("(?i)^https?://.*") && candidate.contains("%")) {
            try {
                String decoded = java.net.URLDecoder.decode(candidate, java.nio.charset.StandardCharsets.UTF_8);
                if (decoded.trim().matches("(?i)^https?://.*")) {
                    candidate = decoded.trim();
                }
            } catch (Exception ex) {
                return null;
            }
        }

        if (hasUnsafeRedirectCharacters(candidate) || !candidate.matches("(?i)^https?://.*")) {
            return null;
        }

        try {
            java.net.URI uri = java.net.URI.create(candidate);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return null;
            }
            if (host == null || host.isBlank() || host.contains("*")) {
                return null;
            }
            if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
                return null;
            }
            String path = uri.getPath();
            if (path != null) {
                for (String segment : path.split("/")) {
                    if ("..".equals(segment) || ".".equals(segment)) {
                        return null;
                    }
                }
            }
            return uri;
        } catch (Exception ex) {
            return null;
        }
    }

    private boolean hasUnsafeRedirectCharacters(String uri) {
        if (uri.contains("*") || uri.contains("\\") || uri.contains("#")) {
            return true;
        }
        for (int i = 0; i < uri.length(); i++) {
            char ch = uri.charAt(i);
            if (Character.isWhitespace(ch) || Character.isISOControl(ch)) {
                return true;
            }
        }
        return false;
    }

    private boolean containsControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private boolean matchSingleUri(String conf, java.net.URI incUri) {
        if (conf == null || conf.isBlank() || incUri == null || conf.contains("*")) {
            return false;
        }

        try {
            String confCandidate = conf.trim();
            java.net.URI confUri = java.net.URI.create(
                    confCandidate.matches("(?i)^https?://.*") ? confCandidate : "https://" + confCandidate);

            String confScheme = confUri.getScheme();
            String incScheme = incUri.getScheme();
            if (confScheme == null || incScheme == null || !confScheme.equalsIgnoreCase(incScheme)) {
                return false;
            }

            if (effectivePort(confUri) != effectivePort(incUri)) {
                return false;
            }

            String confHost = confUri.getHost();
            String incHost = incUri.getHost();
            if (confHost == null || incHost == null) {
                return false;
            }

            String cHostNorm = confHost.replaceFirst("(?i)^www\\.", "");
            String iHostNorm = incHost.replaceFirst("(?i)^www\\.", "");
            if (!cHostNorm.equalsIgnoreCase(iHostNorm)) {
                return false;
            }

            String cPath = confUri.getPath() != null ? stripSlash(confUri.getPath()) : "";
            String iPath = incUri.getPath() != null ? stripSlash(incUri.getPath()) : "";

            if (cPath.isEmpty() || cPath.equalsIgnoreCase(iPath)) {
                return true;
            }
            if (cPath.equalsIgnoreCase("/auth") && (iPath.isEmpty() || iPath.equalsIgnoreCase("/auth") || iPath.startsWith("/auth/"))) {
                return true;
            }
            if (iPath.equalsIgnoreCase("/auth") && (cPath.isEmpty() || cPath.equalsIgnoreCase("/auth") || cPath.startsWith("/auth/"))) {
                return true;
            }
        } catch (Exception ignored) {}

        return false;
    }

    private int effectivePort(java.net.URI uri) {
        int port = uri.getPort();
        if (port != -1) {
            return port;
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private String stripSlash(String uri) {
        if (uri == null) return "";
        return uri.trim().replaceAll("/+$", "");
    }

    public void invalidateAuthCodesForUserAndClient(com.btctech.mailapp.entity.User user, String clientId) {
        if (user == null || clientId == null || clientId.trim().isEmpty()) {
            return;
        }
        String normEmail = user.getEmail() != null ? user.getEmail().trim().toLowerCase() : "";
        String normUsername = user.getUsername() != null ? user.getUsername().trim().toLowerCase() : "";
        codeStore.entrySet().removeIf(entry -> {
            AuthCodeData data = entry.getValue();
            if (data == null || !clientId.equals(data.clientId())) {
                return false;
            }
            String codeIdentity = data.email() != null ? data.email().trim().toLowerCase() : "";
            boolean sameUserId = data.userId() != null && user.getId() != null && user.getId().equals(data.userId());
            return sameUserId
                    || (!normEmail.isEmpty() && normEmail.equals(codeIdentity))
                    || (!normUsername.isEmpty() && normUsername.equals(codeIdentity));
        });
    }

    public boolean doesUserOwnIdentifier(com.btctech.mailapp.entity.User user, String identifier) {
        if (user == null || identifier == null || identifier.trim().isEmpty()) {
            return false;
        }
        String clean = identifier.trim().toLowerCase(java.util.Locale.ROOT);
        if (user.getEmail() != null && user.getEmail().trim().equalsIgnoreCase(clean)) {
            return true;
        }
        if (user.getUsername() != null && user.getUsername().trim().equalsIgnoreCase(clean)) {
            return true;
        }
        if (user.getRecoveryEmail() != null && user.getRecoveryEmail().trim().equalsIgnoreCase(clean)) {
            return true;
        }
        if (mailAccountRepository != null && user.getId() != null) {
            List<com.btctech.mailapp.entity.MailAccount> boxes = mailAccountRepository.findByUserId(user.getId());
            if (boxes != null) {
                for (var box : boxes) {
                    if (box != null && box.getEmail() != null && box.getEmail().trim().equalsIgnoreCase(clean)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public boolean isExternalSessionRevoked(io.jsonwebtoken.Claims claims) {
        if (claims == null || !isExternalTokenClaims(claims)) {
            return false;
        }
        com.btctech.mailapp.entity.User resolvedUser = resolveUserFromClaims(claims);
        return isExternalSessionRevoked(claims, resolvedUser, externalAppSessionRepository);
    }

    private com.btctech.mailapp.entity.User resolveUserByIdentifier(String identifier) {
        if (identifier == null || identifier.trim().isEmpty()) {
            throw new RuntimeException("User not found");
        }
        String clean = identifier.trim();
        return userRepository.findFirstByEmailIgnoreCase(clean)
                .or(() -> userRepository.findByUsernameIgnoreCase(clean))
                .or(() -> userRepository.findByEmail(clean))
                .or(() -> userRepository.findByUsername(clean))
                .or(() -> {
                    if (mailAccountRepository == null) {
                        return java.util.Optional.empty();
                    }
                    return mailAccountRepository.findByEmail(clean)
                            .flatMap(ma -> ma.getUserId() != null
                                    ? userRepository.findById(ma.getUserId())
                                    : java.util.Optional.empty());
                })
                .orElseThrow(() -> new RuntimeException("User not found"));
    }

    private com.btctech.mailapp.entity.User resolveUserFromClaims(io.jsonwebtoken.Claims claims) {
        Object uidObj = claims.get("userId");
        if (uidObj instanceof Number) {
            var byId = userRepository.findById(((Number) uidObj).longValue());
            if (byId.isPresent()) {
                return byId.get();
            }
        }
        String subject = claims.getSubject();
        if (subject != null && !subject.trim().isEmpty()) {
            String clean = subject.trim();
            return userRepository.findFirstByEmailIgnoreCase(clean)
                    .or(() -> userRepository.findByUsernameIgnoreCase(clean))
                    .or(() -> userRepository.findByEmail(clean))
                    .or(() -> userRepository.findByUsername(clean))
                    .or(() -> mailAccountRepository != null
                            ? mailAccountRepository.findByEmail(clean)
                                    .flatMap(ma -> ma.getUserId() != null
                                            ? userRepository.findById(ma.getUserId())
                                            : java.util.Optional.empty())
                            : java.util.Optional.empty())
                    .orElse(null);
        }
        return null;
    }

    public static boolean isExternalTokenClaims(io.jsonwebtoken.Claims claims) {
        if (claims == null) {
            return false;
        }
        return claims.get("session_id") != null
                || claims.get("client_id") != null
                || "oauth_access_token".equals(claims.get("token_type"));
    }

    public static boolean isExternalSessionRevoked(
            io.jsonwebtoken.Claims claims,
            com.btctech.mailapp.entity.User resolvedUser,
            com.btctech.mailapp.repository.ExternalAppSessionRepository sessionRepo) {
        if (claims == null || !isExternalTokenClaims(claims)) {
            return false;
        }
        if (sessionRepo == null) {
            return true;
        }

        Object uidObj = claims.get("userId");
        Long tokenUserId = uidObj instanceof Number ? ((Number) uidObj).longValue() : null;
        Object clientObj = claims.get("client_id");
        String tokenClientId = clientObj != null ? clientObj.toString().trim() : null;
        Object sessionIdObj = claims.get("session_id");

        if (sessionIdObj != null) {
            try {
                Long extSessionId = Long.valueOf(sessionIdObj.toString());
                var extSessionOpt = sessionRepo.findById(extSessionId);
                if (extSessionOpt.isEmpty() || Boolean.TRUE.equals(extSessionOpt.get().getRevoked())) {
                    return true;
                }
                var extSession = extSessionOpt.get();
                if (tokenUserId != null && extSession.getUser() != null
                        && !tokenUserId.equals(extSession.getUser().getId())) {
                    return true;
                }
                if (resolvedUser != null && resolvedUser.getId() != null && extSession.getUser() != null
                        && !resolvedUser.getId().equals(extSession.getUser().getId())) {
                    return true;
                }
                if (tokenClientId != null && !tokenClientId.isEmpty() && extSession.getClientApp() != null
                        && extSession.getClientApp().getClientId() != null
                        && !tokenClientId.equals(extSession.getClientApp().getClientId())) {
                    return true;
                }
            } catch (Exception ex) {
                log.warn("Failed to verify external session {}: {}", sessionIdObj, ex.getMessage());
                return true;
            }
        }

        Object jtiObj = claims.get("jti");
        if (jtiObj != null) {
            var byJti = sessionRepo.findByTokenJti(jtiObj.toString());
            if (byJti.isPresent() && Boolean.TRUE.equals(byJti.get().getRevoked())) {
                return true;
            }
        }

        if (sessionIdObj == null && tokenClientId != null && !tokenClientId.isEmpty()) {
            if (resolvedUser == null) {
                return true;
            }
            var activeForClient = sessionRepo.findActiveByUserAndClientId(resolvedUser, tokenClientId);
            return activeForClient == null || activeForClient.isEmpty();
        }

        return false;
    }

    private boolean isPublicGeoIp(String ipAddress) {
        if (ipAddress == null) {
            return false;
        }
        String ip = ipAddress.trim();
        return !ip.isEmpty()
                && !ip.equals("127.0.0.1")
                && !ip.equals("0:0:0:0:0:0:0:1")
                && !ip.equals("::1")
                && !ip.startsWith("192.168.")
                && !ip.startsWith("10.");
    }

    private void resolveExternalSessionGeoIpAsync(Long sessionId, String ipAddress) {
        try {
            java.net.URL url = new java.net.URL("http://ip-api.com/line/" + ipAddress);
            java.net.HttpURLConnection con = (java.net.HttpURLConnection) url.openConnection();
            con.setRequestMethod("GET");
            con.setConnectTimeout(2000);
            con.setReadTimeout(2000);

            java.util.List<String> lines = new java.util.ArrayList<>();
            try (java.io.BufferedReader in = new java.io.BufferedReader(
                    new java.io.InputStreamReader(con.getInputStream()))) {
                String line;
                while ((line = in.readLine()) != null) {
                    lines.add(line);
                }
            }

            if (lines.size() >= 14 && "success".equals(lines.get(0))) {
                String loc = lines.get(5) + ", " + lines.get(4) + ", " + lines.get(2);
                String resolvedLat = lines.get(7);
                String resolvedLon = lines.get(8);
                externalAppSessionRepository.findById(sessionId).ifPresent(existing -> {
                    existing.setLocation(loc);
                    existing.setLatitude(resolvedLat);
                    existing.setLongitude(resolvedLon);
                    externalAppSessionRepository.save(existing);
                });
            }
        } catch (Exception e) {
            log.debug("Failed to fetch location asynchronously for IP {}: {}", ipAddress, e.getMessage());
        }
    }

    private static record AuthCodeData(String clientId, Long userId, String email, String redirectUri, String state, long expiry) {}
}
