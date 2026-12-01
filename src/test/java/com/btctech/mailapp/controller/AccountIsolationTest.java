package com.btctech.mailapp.controller;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.service.ChatService;
import com.btctech.mailapp.service.EmailTemplateService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountIsolationTest {

    @Test
    @DisplayName("JwtUtil embeds userId and unique jti in access and refresh tokens")
    void testJwtUtilEmbedsUserIdAndUniqueJti() {
        JwtUtil jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "0123456789abcdef0123456789abcdef0123456789abcdef");
        ReflectionTestUtils.setField(jwtUtil, "jwtExpiration", 3600000L);
        ReflectionTestUtils.setField(jwtUtil, "refreshExpiration", 2592000000L);

        User userA = new User();
        userA.setId(101L);
        userA.setUsername("usera12345");
        userA.setEmail("usera12345@bnxmail.com");

        User userB = new User();
        userB.setId(202L);
        userB.setUsername("userb12345");
        userB.setEmail("userb12345@bnxmail.com");

        String accessA = jwtUtil.generateTokenForUser(userA, "usera12345@bnxmail.com");
        String accessB = jwtUtil.generateTokenForUser(userB, "userb12345@bnxmail.com");
        String refreshA1 = jwtUtil.generateRefreshTokenForUser(userA, "usera12345@bnxmail.com");
        String refreshA2 = jwtUtil.generateRefreshTokenForUser(userA, "usera12345@bnxmail.com");

        assertEquals("usera12345@bnxmail.com", jwtUtil.extractEmail(accessA));
        assertEquals(101L, jwtUtil.extractUserId(accessA));
        assertEquals("userb12345@bnxmail.com", jwtUtil.extractEmail(accessB));
        assertEquals(202L, jwtUtil.extractUserId(accessB));
        assertEquals(101L, jwtUtil.extractUserId(refreshA1));
        assertNotEquals(refreshA1, refreshA2, "Refresh tokens issued concurrently must have unique JTIs");
    }

    @Test
    @DisplayName("EmailTemplateController blocks Account A from querying or modifying Account B templates")
    void testEmailTemplateControllerBlocksCrossAccountAccess() {
        EmailTemplateService templateService = mock(EmailTemplateService.class);
        EmailTemplateController controller = new EmailTemplateController(templateService);
        Authentication authA = new UsernamePasswordAuthenticationToken("usera@bnxmail.com", null, Collections.emptyList());

        assertThrows(AccessDeniedException.class,
                () -> controller.getTemplates("userb@bnxmail.com", authA));
        verifyNoInteractions(templateService);

        when(templateService.getTemplatesByUser("usera@bnxmail.com")).thenReturn(Collections.emptyList());
        var res = controller.getTemplates(null, authA);
        assertEquals(200, res.getStatusCode().value());
        verify(templateService).getTemplatesByUser("usera@bnxmail.com");
    }

    @Test
    @DisplayName("ChatController blocks Account A from accessing Account B chats or non-member chat messages")
    void testChatControllerEnforcesAccountIsolation() {
        ChatService chatService = mock(ChatService.class);
        ChatController controller = new ChatController(chatService, null, null);
        Authentication authA = new UsernamePasswordAuthenticationToken("usera@bnxmail.com", null, Collections.emptyList());

        var chatsForbidden = controller.getUserChats("userb@bnxmail.com", authA);
        assertEquals(403, chatsForbidden.getStatusCode().value());

        when(chatService.isMemberOfChat(99L, "usera@bnxmail.com")).thenReturn(false);
        var msgsForbidden = controller.getChatMessages(99L, authA);
        assertEquals(403, msgsForbidden.getStatusCode().value());

        var mbrsForbidden = controller.getMembers(99L, authA);
        assertEquals(403, mbrsForbidden.getStatusCode().value());
    }
}
