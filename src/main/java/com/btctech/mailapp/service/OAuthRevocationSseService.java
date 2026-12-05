package com.btctech.mailapp.service;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages Server-Sent Events (SSE) streams for active external OAuth application sessions
 * so revocation events propagate immediately across browsers and devices.
 */
@Slf4j
@Service
public class OAuthRevocationSseService {

    private final List<SessionSubscription> subscriptions = new CopyOnWriteArrayList<>();

    public SseEmitter subscribe(Long userId, String clientId, Long sessionId, String email) {
        SseEmitter emitter = new SseEmitter(1800000L);
        SessionSubscription sub = new SessionSubscription(userId, clientId, sessionId, email, emitter);
        subscriptions.add(sub);

        emitter.onCompletion(() -> subscriptions.remove(sub));
        emitter.onTimeout(() -> {
            subscriptions.remove(sub);
            try {
                emitter.complete();
            } catch (Exception ignored) {}
        });
        emitter.onError(ex -> subscriptions.remove(sub));

        try {
            Map<String, Object> connectedPayload = new HashMap<>();
            connectedPayload.put("type", "CONNECTED");
            connectedPayload.put("sessionId", sessionId);
            connectedPayload.put("clientId", clientId);
            connectedPayload.put("timestamp", System.currentTimeMillis());
            emitter.send(SseEmitter.event().name("connected").data(connectedPayload));
        } catch (IOException e) {
            subscriptions.remove(sub);
        }

        return emitter;
    }

    public SseEmitter immediateRevokedEmitter(Long userId, String clientId, Long sessionId, String appName, String email, String message) {
        SseEmitter emitter = new SseEmitter(5000L);
        Map<String, Object> payload = buildRevocationPayload(userId, clientId, sessionId, appName, email, message);
        try {
            emitter.send(SseEmitter.event().name("session_revoked").data(payload));
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    public void broadcastRevocation(Long userId, String clientId, Long sessionId, String appName, String email, String message) {
        Map<String, Object> payload = buildRevocationPayload(userId, clientId, sessionId, appName, email, message);

        for (SessionSubscription sub : subscriptions) {
            if (!matches(sub, userId, clientId, sessionId, email)) {
                continue;
            }
            try {
                sub.getEmitter().send(SseEmitter.event().name("session_revoked").data(payload));
                sub.getEmitter().complete();
            } catch (Exception ex) {
                log.debug("Removing closed SSE subscriber for session {}: {}", sub.getSessionId(), ex.getMessage());
            } finally {
                subscriptions.remove(sub);
            }
        }
    }

    public int getActiveSubscriberCount() {
        return subscriptions.size();
    }

    private boolean matches(SessionSubscription sub, Long userId, String clientId, Long sessionId, String email) {
        if (sessionId != null && sessionId.equals(sub.getSessionId())) {
            return true;
        }
        boolean sameClient = clientId != null && sub.getClientId() != null && clientId.equalsIgnoreCase(sub.getClientId());
        if (!sameClient) {
            return false;
        }
        if (userId != null && sub.getUserId() != null) {
            return userId.equals(sub.getUserId());
        }
        return email != null && sub.getEmail() != null && email.equalsIgnoreCase(sub.getEmail());
    }

    private Map<String, Object> buildRevocationPayload(Long userId, String clientId, Long sessionId, String appName, String email, String message) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "SESSION_REVOKED");
        payload.put("action", "REVOKE_SESSION");
        payload.put("sessionId", sessionId);
        payload.put("clientId", clientId);
        payload.put("appName", appName);
        payload.put("userId", userId);
        payload.put("email", email);
        payload.put("timestamp", System.currentTimeMillis());
        payload.put("message", message != null ? message : OAuthService.REVOKED_ACCESS_MESSAGE);
        return payload;
    }

    @Getter
    @AllArgsConstructor
    private static class SessionSubscription {
        private final Long userId;
        private final String clientId;
        private final Long sessionId;
        private final String email;
        private final SseEmitter emitter;
    }
}
