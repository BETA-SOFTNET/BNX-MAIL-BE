package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.UserSession;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.UserSessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.time.LocalDateTime;
import java.util.Base64;

@Slf4j
@Service
@RequiredArgsConstructor
public class SessionService {
    
    private final UserSessionRepository sessionRepository;
    private final com.btctech.mailapp.config.JwtUtil jwtUtil;
    private final com.btctech.mailapp.repository.UserRepository userRepository;
    private final com.btctech.mailapp.repository.MailAccountRepository mailAccountRepository;
    
    @Value("${encryption.key:1234567890123456}")
    private String encryptionKey;
    
    /**
     * Create session with encrypted password
     * Each user gets their own session. Runs in REQUIRES_NEW so session persistence failures
     * never abort or mark the outer transaction rollback-only.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public UserSession createSession(Long userId, Long mailAccountId, 
                                     String password, String jwtToken) {
        if (userId == null || mailAccountId == null || password == null || jwtToken == null) {
            log.warn("[SESSION] Skipping session creation due to null argument(s) - userId: {}, mailAccountId: {}", userId, mailAccountId);
            return null;
        }
        try {
            // Strip any Bearer prefix if present
            if (jwtToken.startsWith("Bearer ")) {
                jwtToken = jwtToken.substring(7).trim();
            }
            // Safely remove any existing session for this token to prevent uniqueness violations
            try {
                sessionRepository.findByJwtToken(jwtToken).ifPresent(existing -> {
                    log.info("Removing existing session for token");
                    sessionRepository.delete(existing);
                });
            } catch (Exception ex) {
                log.debug("Session cleanup note: {}", ex.getMessage());
            }
            
            // Encrypt password
            String encryptedPassword = encrypt(password);
            
            // Extract request details (IP, User Agent, Device Name)
            String ipAddress = null;
            String userAgent = null;
            String deviceName = null;
            String location = null;
            try {
                org.springframework.web.context.request.ServletRequestAttributes attributes = 
                    (org.springframework.web.context.request.ServletRequestAttributes) org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
                if (attributes != null) {
                    jakarta.servlet.http.HttpServletRequest request = attributes.getRequest();
                    ipAddress = request.getHeader("X-Forwarded-For");
                    if (ipAddress == null || ipAddress.isEmpty()) {
                        ipAddress = request.getRemoteAddr();
                    } else {
                        ipAddress = ipAddress.split(",")[0].trim();
                    }
                    deviceName = request.getHeader("X-Device-Name");
                    userAgent = request.getHeader("User-Agent");
                    if (deviceName == null || deviceName.trim().isEmpty()) {
                        deviceName = userAgent;
                    }
                }
            } catch (Exception e) {
                log.warn("Could not extract request attributes: {}", e.getMessage());
            }

            if (deviceName != null && deviceName.length() > 250) {
                deviceName = deviceName.substring(0, 250);
            }
            if (ipAddress != null && ipAddress.length() > 60) {
                ipAddress = ipAddress.substring(0, 60);
            }

            java.time.ZoneId istZone = java.time.ZoneId.of("Asia/Kolkata");
            LocalDateTime now = java.time.ZonedDateTime.now(istZone).toLocalDateTime();

            // Create new session immediately so auth & refresh never block on external GeoIP lookups
            UserSession session = new UserSession();
            session.setUserId(userId);
            session.setMailAccountId(mailAccountId);
            session.setEncryptedPassword(encryptedPassword);
            session.setJwtToken(jwtToken);
            session.setIpAddress(ipAddress);
            session.setDeviceName(deviceName != null ? deviceName : "Web Browser");
            session.setLocation(null);
            session.setCreatedAt(now);
            session.setLastActiveAt(now);
            session.setExpiresAt(now.plusDays(30)); // 30 days
            
            session = sessionRepository.save(session);
            final Long sessionId = session.getId();
            log.info("Created session for user: {} (mail_account: {})", userId, mailAccountId);

            // Asynchronously resolve location in background so token refresh and login return in milliseconds
            if (ipAddress != null && !ipAddress.equals("127.0.0.1") && !ipAddress.equals("0:0:0:0:0:0:0:1") && !ipAddress.startsWith("192.168.")) {
                final String finalIp = ipAddress;
                java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        java.net.URL url = new java.net.URL("http://ip-api.com/line/" + finalIp);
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
                            String loc = lines.get(5) + ", " + lines.get(4) + ", " + lines.get(2);
                            sessionRepository.findById(sessionId).ifPresent(s -> {
                                s.setLocation(loc);
                                sessionRepository.save(s);
                            });
                        }
                    } catch (Exception ignored) {}
                });
            }

            return session;
            
        } catch (Exception e) {
            log.warn("[SESSION] Could not create session for user {}: {}", userId, e.getMessage());
            return null;
        }
    }
    
    /**
     * Get password from session by JWT token
     * Each user's password is isolated by their token
     */
    public String getPasswordFromSession(String jwtToken) {
        if (jwtToken == null || jwtToken.trim().isEmpty()) {
            return null;
        }
        if (jwtToken.startsWith("Bearer ")) {
            jwtToken = jwtToken.substring(7).trim();
        }
        try {
            Long jwtUserId = jwtUtil != null ? jwtUtil.extractUserId(jwtToken) : null;
            java.util.Optional<UserSession> sessionOpt = sessionRepository.findByJwtToken(jwtToken);
            if (sessionOpt.isPresent()) {
                UserSession session = sessionOpt.get();
                if (jwtUserId != null && !jwtUserId.equals(session.getUserId())) {
                    log.error("[SESSION DIAGNOSTIC] Session userId mismatch! JWT userId={} vs session userId={}",
                            jwtUserId, session.getUserId());
                    throw new MailException("Session identity mismatch. Please login again.");
                }
                if (session.getExpiresAt().isBefore(LocalDateTime.now())) {
                    log.warn("[SESSION DIAGNOSTIC] Session expired for user ID: {}", session.getUserId());
                    sessionRepository.delete(session);
                } else {
                    return decrypt(session.getEncryptedPassword());
                }
            }

            // Fallback: Token refreshed or session row absent; recover from user and mail account
            String email = null;
            try {
                if (jwtUtil != null) {
                    email = jwtUtil.extractEmail(jwtToken);
                }
            } catch (Exception ex) {
                log.warn("[SESSION DIAGNOSTIC] Could not extract email from token: {}", ex.getMessage());
            }

            if (email != null) {
                String cleanEmail = email.trim().toLowerCase();
                String recoveredPassword = null;
                Long resolvedUserId = null;
                Long resolvedMailAccountId = null;
                com.btctech.mailapp.entity.User user = null;

                if (user == null && jwtUserId != null && userRepository != null) {
                    user = userRepository.findById(jwtUserId).orElse(null);
                }

                // Priority 1: Check MailAccount directly by cleanEmail
                if (mailAccountRepository != null) {
                    var accOpt = mailAccountRepository.findByEmail(cleanEmail);
                    if (accOpt.isPresent()) {
                        var acc = accOpt.get();
                        if (jwtUserId == null || jwtUserId.equals(acc.getUserId())) {
                            resolvedMailAccountId = acc.getId();
                            resolvedUserId = acc.getUserId();
                            if (acc.getEncryptedPassword() != null && !acc.getEncryptedPassword().startsWith("{BLF-CRYPT}")) {
                                try {
                                    String dec = decrypt(acc.getEncryptedPassword());
                                    if (dec != null && !dec.isEmpty()) {
                                        recoveredPassword = dec;
                                    }
                                } catch (Exception ignored) {}
                            }
                            if (user == null && userRepository != null && resolvedUserId != null) {
                                user = userRepository.findById(resolvedUserId).orElse(null);
                            }
                        }
                    }
                }

                // Priority 2: Find user by email or username if not resolved yet
                if (user == null && jwtUserId == null && userRepository != null) {
                    user = userRepository.findByEmail(cleanEmail)
                            .or(() -> userRepository.findByUsername(cleanEmail))
                            .orElse(null);
                }
                if (user == null && jwtUserId == null && cleanEmail.contains("@") && userRepository != null) {
                    String usernamePart = cleanEmail.substring(0, cleanEmail.indexOf('@')).trim();
                    if (!usernamePart.isEmpty()) {
                        user = userRepository.findByUsername(usernamePart).orElse(null);
                    }
                }

                if (user != null) {
                    if (resolvedUserId == null) resolvedUserId = user.getId();

                    // If password not yet recovered, check active session for user
                    if (recoveredPassword == null) {
                        recoveredPassword = getPasswordByUserId(user.getId());
                    }

                    // If still not recovered, search all user mailboxes for AES encrypted password
                    if (recoveredPassword == null && mailAccountRepository != null) {
                        var accounts = mailAccountRepository.findByUserId(user.getId());
                        for (com.btctech.mailapp.entity.MailAccount acc : accounts) {
                            if (acc.getEncryptedPassword() != null && !acc.getEncryptedPassword().startsWith("{BLF-CRYPT}")) {
                                try {
                                    String dec = decrypt(acc.getEncryptedPassword());
                                    if (dec != null && !dec.isEmpty()) {
                                        recoveredPassword = dec;
                                        if (resolvedMailAccountId == null) resolvedMailAccountId = acc.getId();
                                        break;
                                    }
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                }

                if (recoveredPassword != null && !recoveredPassword.isEmpty()) {
                    // Auto-bind this jwtToken to a new UserSession so future lookups are instant
                    try {
                        Long uid = resolvedUserId != null ? resolvedUserId : (user != null ? user.getId() : null);
                        Long accId = resolvedMailAccountId;
                        if (accId == null && uid != null && mailAccountRepository != null) {
                            var primaryAcc = mailAccountRepository.findByUserIdAndIsPrimary(uid, true)
                                    .orElse(mailAccountRepository.findByUserId(uid).stream().findFirst().orElse(null));
                            if (primaryAcc != null) {
                                accId = primaryAcc.getId();
                            }
                        }
                        if (uid != null && accId != null) {
                            createSession(uid, accId, recoveredPassword, jwtToken);
                            log.info("[SESSION DIAGNOSTIC] ✓ Auto-bound recovered session for user ID: {} (account ID: {})", uid, accId);
                        }
                    } catch (Exception e) {
                        log.warn("[SESSION DIAGNOSTIC] Could not auto-bind session: {}", e.getMessage());
                    }
                    return recoveredPassword;
                } else {
                    log.warn("[SESSION DIAGNOSTIC] ✗ Password recovery failed for identifier: {}", cleanEmail);
                }
            } else {
                log.warn("[SESSION DIAGNOSTIC] ✗ Token email extraction returned null");
            }

            throw new MailException("Session not found. Please login again.");
        } catch (MailException e) {
            throw e;
        } catch (Exception e) {
            log.error("[SESSION DIAGNOSTIC] ✗ Failed to get password from session: {}", e.getMessage(), e);
            throw new MailException("Failed to retrieve session. Please login again.");
        }
    }

    /**
     * Get password for a user ID (for background tasks)
     */
    public String getPasswordByUserId(Long userId) {
        try {
            java.util.List<UserSession> sessions = sessionRepository.findByUserId(userId);
            if (sessions.isEmpty()) {
                log.warn("No active session found for user: {}", userId);
                return null;
            }
            
            // Get the most recent non-expired session (sort by ID descending)
            UserSession session = sessions.stream()
                .filter(s -> s.getExpiresAt().isAfter(LocalDateTime.now()))
                .sorted((a, b) -> b.getId().compareTo(a.getId()))
                .findFirst()
                .orElse(null);
                
            if (session == null) return null;
            
            return decrypt(session.getEncryptedPassword());
        } catch (Exception e) {
            log.error("Failed to retrieve password for background task: {}", e.getMessage());
            return null;
        }
    }

    
    /**
     * Cleanup expired sessions
     */
    @Transactional
    public void cleanupExpiredSessions() {
        int deleted = sessionRepository.deleteByExpiresAtBefore(LocalDateTime.now());
        if (deleted > 0) {
            log.info("Cleaned up {} expired sessions", deleted);
        }
    }
    
    /**
     * Delete session by token (logout)
     */
    @Transactional
    public void deleteSession(String jwtToken) {
        sessionRepository.findByJwtToken(jwtToken).ifPresent(session -> {
            sessionRepository.delete(session);
            log.info("Deleted session for user: {}", session.getUserId());
        });
    }

    /**
     * Delete all sessions by user ID
     */
    @Transactional
    public void deleteSessionsByUserId(Long userId) {
        sessionRepository.deleteByUserId(userId);
        log.info("Deleted all sessions for user: {}", userId);
    }
    
    /**
     * Encrypt text using AES
     */
    public String encrypt(String plainText) throws Exception {
        SecretKeySpec key = new SecretKeySpec(encryptionKey.getBytes(), "AES");
        Cipher cipher = Cipher.getInstance("AES");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] encrypted = cipher.doFinal(plainText.getBytes());
        return Base64.getEncoder().encodeToString(encrypted);
    }
    
    /**
     * Decrypt text using AES
     */
    public String decrypt(String encryptedText) throws Exception {
        SecretKeySpec key = new SecretKeySpec(encryptionKey.getBytes(), "AES");
        Cipher cipher = Cipher.getInstance("AES");
        cipher.init(Cipher.DECRYPT_MODE, key);
        byte[] decrypted = cipher.doFinal(Base64.getDecoder().decode(encryptedText));
        return new String(decrypted);
    }
}