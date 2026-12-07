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

    // In-memory store for authorization codes (code -> data)
    // In production, use Redis or Database with expiration
    private final Map<String, AuthCodeData> codeStore = new ConcurrentHashMap<>();

    public String generateAuthorizationCode(String clientId, String redirectUri, String email) {
        ClientApp client = clientAppRepository.findByClientId(clientId)
                .orElseThrow(() -> new RuntimeException("Invalid client_id"));

        String configuredUri = client.getRedirectUri();
        boolean match = isRedirectUriMatch(configuredUri, redirectUri);

        if (!match) {
            log.error("OAuth redirect URI validation failed for client '{}'. Incoming: '{}', Configured: '{}'",
                    clientId, redirectUri, configuredUri);
            throw new RuntimeException("Invalid redirect_uri: " + redirectUri);
        }

        String code = UUID.randomUUID().toString();
        codeStore.put(code, new AuthCodeData(clientId, email, System.currentTimeMillis() + 300000)); // 5 mins expiry
        return code;
    }

    @org.springframework.transaction.annotation.Transactional
    public String exchangeCodeForToken(String code, String clientId, String clientSecret, String ipAddress, String userAgent) {
        AuthCodeData data = codeStore.get(code);
        if (data == null) {
            throw new RuntimeException("Invalid or expired authorization code");
        }

        if (System.currentTimeMillis() > data.expiry) {
            codeStore.remove(code);
            throw new RuntimeException("Authorization code expired");
        }

        ClientApp client = clientAppRepository.findByClientId(clientId)
                .orElseThrow(() -> new RuntimeException("Invalid client_id"));

        if (!client.getClientSecret().equals(clientSecret)) {
            throw new RuntimeException("Invalid client_secret");
        }

        if (!data.clientId.equals(clientId)) {
            throw new RuntimeException("Code was not issued to this client");
        }

        // 1. Get User (supports primary email, username, and secondary mailbox aliases)
        String cleanIdentifier = data.email != null ? data.email.trim() : "";
        com.btctech.mailapp.entity.User user = resolveUserByIdentifier(cleanIdentifier);

        // 2. Record SSO Session
        String location = null;
        String lat = null;
        String lon = null;
        try {
            if (ipAddress != null && !ipAddress.equals("127.0.0.1") && !ipAddress.equals("0:0:0:0:0:0:0:1") && !ipAddress.startsWith("192.168.")) {
                java.net.URL url = new java.net.URL("http://ip-api.com/line/" + ipAddress);
                java.net.HttpURLConnection con = (java.net.HttpURLConnection) url.openConnection();
                con.setRequestMethod("GET");
                con.setConnectTimeout(2000);
                con.setReadTimeout(2000);

                java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(con.getInputStream()));
                java.util.List<String> lines = new java.util.ArrayList<>();
                String line;
                while ((line = in.readLine()) != null) {
                    lines.add(line);
                }
                in.close();

                if (lines.size() >= 14 && "success".equals(lines.get(0))) {
                    location = lines.get(5) + ", " + lines.get(4) + ", " + lines.get(2);
                    lat = lines.get(7);
                    lon = lines.get(8);
                }
            }
        } catch (Exception e) {
            System.err.println("Failed to fetch location for IP: " + ipAddress);
        }

        String tokenJti = UUID.randomUUID().toString();
        com.btctech.mailapp.entity.ExternalAppSession session = com.btctech.mailapp.entity.ExternalAppSession.builder()
                .user(user)
                .clientApp(client)
                .ipAddress(ipAddress)
                .userAgent(userAgent)
                .location(location)
                .latitude(lat)
                .longitude(lon)
                .revoked(false)
                .tokenJti(tokenJti)
                .build();
        session = externalAppSessionRepository.save(session);

        // 3. Remove code after single use
        codeStore.remove(code);

        // 4. Generate a token for the client app carrying user, client, session, and JTI metadata
        Map<String, Object> claims = new java.util.HashMap<>();
        if (user.getId() != null) {
            claims.put("userId", user.getId());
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
        
        return jwtUtil.generateTokenWithClaims(claims, data.email);
    }

    private boolean isRedirectUriMatch(String configuredUri, String incomingUri) {
        if (configuredUri == null || incomingUri == null) {
            return false;
        }

        // 1. URL-decode if incoming contains percent-encoded characters
        String cleanIncoming = incomingUri.trim();
        try {
            if (cleanIncoming.contains("%3A") || cleanIncoming.contains("%3a") ||
                cleanIncoming.contains("%2F") || cleanIncoming.contains("%2f")) {
                cleanIncoming = java.net.URLDecoder.decode(cleanIncoming, java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {}

        List<String> configuredList = java.util.Arrays.stream(configuredUri.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toList());

        for (String conf : configuredList) {
            if (matchSingleUri(conf, cleanIncoming) || matchSingleUri(conf, incomingUri.trim())) {
                return true;
            }
        }
        return false;
    }

    private boolean matchSingleUri(String conf, String incoming) {
        if (conf == null || incoming == null) return false;

        // Exact match
        if (conf.equalsIgnoreCase(incoming)) return true;

        // Trailing slash stripped match
        String confNoSlash = stripSlash(conf);
        String incNoSlash = stripSlash(incoming);
        if (confNoSlash.equalsIgnoreCase(incNoSlash)) return true;

        // Query params and hash fragment stripped match
        String confNoQuery = stripQueryAndFragment(confNoSlash);
        String incNoQuery = stripQueryAndFragment(incNoSlash);
        if (confNoQuery.equalsIgnoreCase(incNoQuery)) return true;

        // Protocol-agnostic match (http vs https)
        String confNoProto = confNoQuery.replaceFirst("(?i)^https?://", "");
        String incNoProto = incNoQuery.replaceFirst("(?i)^https?://", "");
        if (confNoProto.equalsIgnoreCase(incNoProto)) return true;

        // www-agnostic match
        String confNoWww = confNoProto.replaceFirst("(?i)^www\\.", "");
        String incNoWww = incNoProto.replaceFirst("(?i)^www\\.", "");
        if (confNoWww.equalsIgnoreCase(incNoWww)) return true;

        // Origin / Host match with flexible path
        try {
            java.net.URI confUri = java.net.URI.create(conf.matches("(?i)^https?://.*") ? conf : "http://" + conf);
            java.net.URI incUri = java.net.URI.create(incoming.matches("(?i)^https?://.*") ? incoming : "http://" + incoming);

            String confHost = confUri.getHost();
            String incHost = incUri.getHost();
            if (confHost != null && incHost != null) {
                String cHostNorm = confHost.replaceFirst("(?i)^www\\.", "");
                String iHostNorm = incHost.replaceFirst("(?i)^www\\.", "");
                if (cHostNorm.equalsIgnoreCase(iHostNorm)) {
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
                }
            }
        } catch (Exception ignored) {}

        return false;
    }

    private String stripSlash(String uri) {
        if (uri == null) return "";
        return uri.trim().replaceAll("/+$", "");
    }

    private String stripQueryAndFragment(String uri) {
        if (uri == null) return "";
        int q = uri.indexOf('?');
        if (q != -1) uri = uri.substring(0, q);
        int h = uri.indexOf('#');
        if (h != -1) uri = uri.substring(0, h);
        return uri.trim();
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
            return (!normEmail.isEmpty() && normEmail.equals(codeIdentity))
                    || (!normUsername.isEmpty() && normUsername.equals(codeIdentity));
        });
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
        return userRepository.findByEmail(clean)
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
            return userRepository.findByEmail(clean)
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

    private static record AuthCodeData(String clientId, String email, long expiry) {}
}
