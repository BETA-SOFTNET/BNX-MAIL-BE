package com.btctech.mailapp.service;

import com.btctech.mailapp.controller.MailReceiveController;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.FolderResult;
import com.btctech.mailapp.dto.InboxResponse;
import com.btctech.mailapp.exception.ImapConnectionLimitException;
import com.btctech.mailapp.repository.*;
import jakarta.mail.*;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ImapConnectionManagementTest {

    private StarredEmailRepository starredRepo;
    private ImportantEmailRepository importantRepo;
    private SmartImportanceService smartImportanceService;
    private SnoozedEmailRepository snoozedRepo;
    private MailLabelMappingRepository labelRepo;
    private BlockedContactRepository blockedRepo;
    private ProcessedEmailRepository processedRepo;
    private SpamClassifierService spamClassifierService;
    private SenderReputationRepository reputationRepo;
    private ReadReceiptService readReceiptService;
    private MailReceiveService mailReceiveService;

    @BeforeEach
    void setUp() {
        starredRepo = mock(StarredEmailRepository.class);
        importantRepo = mock(ImportantEmailRepository.class);
        smartImportanceService = mock(SmartImportanceService.class);
        snoozedRepo = mock(SnoozedEmailRepository.class);
        labelRepo = mock(MailLabelMappingRepository.class);
        blockedRepo = mock(BlockedContactRepository.class);
        processedRepo = mock(ProcessedEmailRepository.class);
        spamClassifierService = mock(SpamClassifierService.class);
        reputationRepo = mock(SenderReputationRepository.class);
        readReceiptService = mock(ReadReceiptService.class);

        when(starredRepo.findByUserEmail(anyString())).thenReturn(Collections.emptyList());
        when(starredRepo.findByUserEmailAndUid(anyString(), anyString())).thenReturn(Collections.emptyList());
        when(importantRepo.findByUserEmailAndIsImportantTrue(anyString())).thenReturn(Collections.emptyList());
        when(labelRepo.findByUserEmailAndEmailUid(anyString(), anyString())).thenReturn(Collections.emptyList());
        when(blockedRepo.findByUserEmail(anyString())).thenReturn(Collections.emptyList());

        mailReceiveService = spy(new MailReceiveService(
                starredRepo,
                importantRepo,
                smartImportanceService,
                snoozedRepo,
                labelRepo,
                blockedRepo,
                processedRepo,
                spamClassifierService,
                reputationRepo,
                readReceiptService
        ));
        ReflectionTestUtils.setField(mailReceiveService, "maxConnectionsPerUser", 3);
        ReflectionTestUtils.setField(mailReceiveService, "maxGlobalConnections", 24);
        ReflectionTestUtils.setField(mailReceiveService, "acquireTimeoutMs", 10000L);
        mailReceiveService.resetConnectionStatsForTest();
    }

    private Store createMockInboxStore(String userEmail, AtomicInteger currentlyOpenStores, AtomicInteger closedStoresCount, long simulatedLatencyMs) throws Exception {
        Store store = mock(Store.class);
        Folder inbox = mock(Folder.class, withSettings().extraInterfaces(UIDFolder.class));
        Folder defaultFolder = mock(Folder.class);

        when(store.getDefaultFolder()).thenReturn(defaultFolder);
        when(defaultFolder.list(anyString())).thenReturn(new Folder[0]);
        when(store.getFolder(anyString())).thenReturn(mock(Folder.class));
        when(store.getFolder("INBOX")).thenReturn(inbox);

        when(inbox.exists()).thenReturn(true);
        when(inbox.list(anyString())).thenReturn(new Folder[0]);
        when(inbox.getFullName()).thenReturn("INBOX");
        when(inbox.getMessageCount()).thenAnswer(inv -> {
            if (simulatedLatencyMs > 0) Thread.sleep(simulatedLatencyMs);
            return 1;
        });
        when(inbox.getUnreadMessageCount()).thenReturn(1);
        when(inbox.isOpen()).thenReturn(true);

        MimeMessage msg = new MimeMessage(Session.getInstance(new Properties()));
        msg.setFrom("sender@bnxmail.com");
        msg.setRecipients(Message.RecipientType.TO, userEmail);
        msg.setSubject("Concurrency Test");
        msg.setSentDate(new Date());
        msg.setText("Hello");

        when(inbox.getMessages(anyInt(), anyInt())).thenReturn(new Message[]{msg});
        when(((UIDFolder) inbox).getUID(any(Message.class))).thenReturn(101L);

        doAnswer(inv -> {
            currentlyOpenStores.decrementAndGet();
            closedStoresCount.incrementAndGet();
            return null;
        }).when(store).close();

        return store;
    }

    @Test
    @DisplayName("Concurrent Inbox/Sent/Unread bursts never exceed 3 per-user IMAP connections and leak zero stores")
    void testConcurrentRequestsStayStrictlyBelowDovecotLimit() throws Exception {
        String userEmail = "alice@bnxmail.com";
        // Pre-populate spam scan timestamp to isolate interactive connection concurrency first
        @SuppressWarnings("unchecked")
        var lastRunMap = (java.util.Map<String, Long>) ReflectionTestUtils.getField(mailReceiveService, "lastProcessedUserTime");
        lastRunMap.put(userEmail, System.currentTimeMillis());

        AtomicInteger currentlyOpenStores = new AtomicInteger(0);
        AtomicInteger closedStoresCount = new AtomicInteger(0);
        AtomicInteger totalStoresOpened = new AtomicInteger(0);

        doAnswer(inv -> {
            currentlyOpenStores.incrementAndGet();
            totalStoresOpened.incrementAndGet();
            return createMockInboxStore(userEmail, currentlyOpenStores, closedStoresCount, 60L);
        }).when(mailReceiveService).connect(eq(userEmail), eq("secret"));

        ExecutorService pool = Executors.newFixedThreadPool(12);
        List<Callable<FolderResult>> tasks = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            final int idx = i;
            tasks.add(() -> {
                if (idx % 3 == 0) return mailReceiveService.getInbox(userEmail, "secret", 1, 20);
                if (idx % 3 == 1) return mailReceiveService.getUnreadEmails(userEmail, "secret", 1, 20);
                return mailReceiveService.getAllMail(userEmail, "secret", 1, 20);
            });
        }

        List<Future<FolderResult>> futures = pool.invokeAll(tasks);
        for (Future<FolderResult> f : futures) {
            assertNotNull(f.get());
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

        assertEquals(12, totalStoresOpened.get(), "Each of the 12 serialized/bounded tasks should open 1 store");
        assertEquals(12, closedStoresCount.get(), "Every opened store MUST be closed cleanly");
        assertEquals(0, currentlyOpenStores.get(), "Zero stores must remain open after completion");
        assertEquals(0, mailReceiveService.getActiveConnectionCount(), "Active global connection gauge must return to 0");
        assertEquals(0, mailReceiveService.getActiveUserConnectionCount(userEmail), "Active user connection gauge must return to 0");
        assertTrue(mailReceiveService.getPeakUserConnectionCount(userEmail) <= 3,
                "Peak per-user concurrent connections exceeded cap 3: was " + mailReceiveService.getPeakUserConnectionCount(userEmail));
    }

    @Test
    @DisplayName("Folder.close exceptions or MessagingExceptions still close Store and release semaphore permits cleanly")
    void testStoreAndPermitAlwaysReleasedWhenFolderCloseThrows() throws Exception {
        String userEmail = "bob@bnxmail.com";
        Store store = mock(Store.class);
        Folder failingFolder = mock(Folder.class);
        when(store.getFolder("INBOX")).thenReturn(failingFolder);
        when(failingFolder.exists()).thenReturn(true);
        when(failingFolder.isOpen()).thenReturn(true);
        doThrow(new MessagingException("Simulated folder failure")).when(failingFolder).getMessageCount();
        doThrow(new MessagingException("Simulated close failure")).when(failingFolder).close(false);

        AtomicInteger closeCalls = new AtomicInteger(0);
        doAnswer(inv -> {
            closeCalls.incrementAndGet();
            return null;
        }).when(store).close();

        doReturn(store).when(mailReceiveService).connect(userEmail, "secret");

        assertThrows(Exception.class, () -> mailReceiveService.getInbox(userEmail, "secret", 1, 20));
        assertEquals(1, closeCalls.get(), "Store.close() MUST be called even when Folder.close() throws");
        assertEquals(0, mailReceiveService.getActiveConnectionCount());
        assertEquals(0, mailReceiveService.getActiveUserConnectionCount(userEmail));
    }

    @Test
    @DisplayName("Dovecot mail_max_userip_connections error maps to ImapConnectionLimitException, HTTP 503, and brief cooldown")
    void testDovecotMaxConnectionsTriggers503AndCooldown() throws Exception {
        String userEmail = "charlie@bnxmail.com";
        AtomicInteger connectAttempts = new AtomicInteger(0);
        doAnswer(inv -> {
            connectAttempts.incrementAndGet();
            throw new MessagingException("[UNAVAILABLE] Maximum number of connections from user+IP exceeded (mail_max_userip_connections=10)");
        }).when(mailReceiveService).connect(eq(userEmail), eq("secret"));

        ImapConnectionLimitException ex = assertThrows(ImapConnectionLimitException.class,
                () -> mailReceiveService.getInbox(userEmail, "secret", 1, 20));
        assertTrue(ex.getMessage().contains("mail_max_userip_connections"));
        assertEquals(1, connectAttempts.get());

        // Immediate second request hits the 4-second server cooldown without slamming Dovecot again
        assertThrows(ImapConnectionLimitException.class,
                () -> mailReceiveService.getSent(userEmail, "secret", 1, 20));
        assertEquals(1, connectAttempts.get(), "Cooldown must block immediate repeat Dovecot connection attempts");
        assertEquals(0, mailReceiveService.getActiveUserConnectionCount(userEmail));

        // Controller returns HTTP 503 IMAP_CONNECTION_LIMIT instead of generic HTTP 500
        SessionService sessionService = mock(SessionService.class);
        when(sessionService.getPasswordFromSession("tok-1")).thenReturn("secret");
        MailReceiveController controller = new MailReceiveController(
                mailReceiveService,
                sessionService,
                mock(RecipientSuggestionService.class),
                null
        );
        Authentication auth = new UsernamePasswordAuthenticationToken(userEmail, null, Collections.emptyList());

        ResponseEntity<ApiResponse<InboxResponse>> res = controller.getInbox(1, 20, null, "Bearer tok-1", auth);
        assertEquals(503, res.getStatusCode().value());
        assertNotNull(res.getBody());
        assertEquals("IMAP_CONNECTION_LIMIT", res.getBody().getErrorCode());
    }
}
