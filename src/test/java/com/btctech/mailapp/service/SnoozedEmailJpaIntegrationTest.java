package com.btctech.mailapp.service;

import com.btctech.mailapp.controller.MailReceiveController;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.EmailDTO;
import com.btctech.mailapp.dto.InboxResponse;
import com.btctech.mailapp.dto.SpamClassificationResult;
import com.btctech.mailapp.entity.SnoozedEmail;
import com.btctech.mailapp.entity.StarredEmail;
import com.btctech.mailapp.repository.BlockedContactRepository;
import com.btctech.mailapp.repository.ImportantEmailRepository;
import com.btctech.mailapp.repository.MailLabelMappingRepository;
import com.btctech.mailapp.repository.ProcessedEmailRepository;
import com.btctech.mailapp.repository.SenderReputationRepository;
import com.btctech.mailapp.repository.SnoozedEmailRepository;
import com.btctech.mailapp.repository.StarredEmailRepository;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:snoozetest;MODE=MySQL;DB_CLOSE_DELAY=-1"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SnoozedEmailJpaIntegrationTest {

    @Autowired
    private SnoozedEmailRepository snoozedEmailRepository;

    @Autowired
    private StarredEmailRepository starredEmailRepository;

    @Autowired
    private ImportantEmailRepository importantEmailRepository;

    @Autowired
    private MailLabelMappingRepository labelMappingRepository;

    private BlockedContactRepository blockedContactRepository;
    private ProcessedEmailRepository processedEmailRepository;
    private SenderReputationRepository senderReputationRepository;
    private SmartImportanceService smartImportanceService;
    private SpamClassifierService spamClassifierService;
    private ReadReceiptService readReceiptService;

    private InMemoryImapState imapState;

    private abstract static class UidMockFolder extends Folder implements UIDFolder {
        protected UidMockFolder() {
            super(null);
        }
    }

    private static class InMemoryImapState {
        final Map<String, Map<Long, MimeMessage>> folders = new LinkedHashMap<>();
        final AtomicLong uidSeq = new AtomicLong(100);

        InMemoryImapState() {
            folders.put("INBOX", new LinkedHashMap<>());
            folders.put("Sent", new LinkedHashMap<>());
            folders.put("Snoozed", new LinkedHashMap<>());
        }

        long addMessage(String folder, String subject, String from) throws Exception {
            long uid = uidSeq.incrementAndGet();
            MimeMessage msg = new MimeMessage(Session.getInstance(new Properties()));
            msg.setFrom(new InternetAddress(from));
            msg.setRecipient(Message.RecipientType.TO, new InternetAddress("user@bnxmail.com"));
            msg.setSubject(subject);
            msg.setText("Body for " + subject);
            msg.setSentDate(new Date());
            folders.computeIfAbsent(folder, k -> new LinkedHashMap<>()).put(uid, msg);
            return uid;
        }
    }

    @BeforeEach
    void setUp() {
        snoozedEmailRepository.deleteAll();
        starredEmailRepository.deleteAll();
        importantEmailRepository.deleteAll();
        labelMappingRepository.deleteAll();

        blockedContactRepository = mock(BlockedContactRepository.class);
        processedEmailRepository = mock(ProcessedEmailRepository.class);
        senderReputationRepository = mock(SenderReputationRepository.class);
        smartImportanceService = mock(SmartImportanceService.class);
        spamClassifierService = mock(SpamClassifierService.class);
        readReceiptService = mock(ReadReceiptService.class);

        when(blockedContactRepository.findByUserEmail(anyString())).thenReturn(Collections.emptyList());
        SpamClassificationResult clean = new SpamClassificationResult();
        clean.setVerdict(SpamClassificationResult.Verdict.INBOX);
        clean.setCategory("PRIMARY");
        when(spamClassifierService.classify(any(Message.class), anyString())).thenReturn(clean);

        imapState = new InMemoryImapState();
    }

    private MailReceiveService createServiceWithImapState() throws Exception {
        MailReceiveService service = spy(new MailReceiveService(
                starredEmailRepository,
                importantEmailRepository,
                smartImportanceService,
                snoozedEmailRepository,
                labelMappingRepository,
                blockedContactRepository,
                processedEmailRepository,
                spamClassifierService,
                senderReputationRepository,
                readReceiptService
        ));

        Store store = mock(Store.class);
        Folder defaultFolder = mock(Folder.class);
        when(store.getDefaultFolder()).thenReturn(defaultFolder);
        when(defaultFolder.list("*")).thenReturn(new Folder[0]);
        when(defaultFolder.list()).thenReturn(new Folder[0]);

        for (String folderName : List.of("INBOX", "Sent", "Snoozed")) {
            UidMockFolder folder = mockUidFolder(folderName);
            when(store.getFolder(folderName)).thenReturn(folder);
        }
        Folder missing = mock(Folder.class);
        when(missing.exists()).thenReturn(false);
        when(store.getFolder((String) argThat(n -> n != null && !List.of("INBOX", "Sent", "Snoozed").contains(n))))
                .thenReturn(missing);

        var ctor = MailReceiveService.ManagedImapSession.class.getDeclaredConstructor(Store.class, Runnable.class);
        ctor.setAccessible(true);
        MailReceiveService.ManagedImapSession session = ctor.newInstance(store, (Runnable) () -> {});
        doReturn(session).when(service).openManagedSession(anyString(), anyString());

        return service;
    }

    private UidMockFolder mockUidFolder(String name) throws Exception {
        UidMockFolder folder = mock(UidMockFolder.class);
        when(folder.getFullName()).thenReturn(name);
        when(folder.getName()).thenReturn(name);
        when(folder.exists()).thenReturn(true);
        when(folder.getMessageCount()).thenAnswer(inv -> imapState.folders.get(name).size());
        when(folder.getUnreadMessageCount()).thenReturn(0);
        when(folder.getMessageByUID(anyLong())).thenAnswer(inv -> {
            long uid = inv.getArgument(0);
            return imapState.folders.get(name).get(uid);
        });
        when(folder.getMessages(anyInt(), anyInt())).thenAnswer(inv -> {
            int start = inv.getArgument(0);
            int end = inv.getArgument(1);
            List<MimeMessage> list = new ArrayList<>(imapState.folders.get(name).values());
            if (list.isEmpty()) return new Message[0];
            return list.subList(start - 1, Math.min(end, list.size())).toArray(new Message[0]);
        });
        when(folder.getMessage(anyInt())).thenAnswer(inv -> {
            int idx = inv.getArgument(0);
            List<MimeMessage> list = new ArrayList<>(imapState.folders.get(name).values());
            return list.get(idx - 1);
        });
        when(folder.getUID(any(Message.class))).thenAnswer(inv -> {
            Message target = inv.getArgument(0);
            return imapState.folders.get(name).entrySet().stream()
                    .filter(e -> e.getValue() == target)
                    .map(Map.Entry::getKey)
                    .findFirst()
                    .orElse(-1L);
        });
        doAnswer(inv -> {
            Message[] msgs = inv.getArgument(0);
            Folder dest = inv.getArgument(1);
            String destName = dest.getFullName();
            for (Message m : msgs) {
                MimeMessage copy = new MimeMessage((MimeMessage) m);
                long newUid = imapState.uidSeq.incrementAndGet();
                imapState.folders.get(destName).put(newUid, copy);
            }
            return null;
        }).when(folder).copyMessages(any(Message[].class), any(Folder.class));
        doAnswer(inv -> {
            imapState.folders.get(name).entrySet().removeIf(e -> {
                try {
                    return e.getValue().isSet(Flags.Flag.DELETED);
                } catch (Exception ex) {
                    return false;
                }
            });
            return new Message[0];
        }).when(folder).expunge();
        return folder;
    }

    private MailReceiveController createController(MailReceiveService service) {
        SessionService sessionService = mock(SessionService.class);
        when(sessionService.getPasswordFromSession("tok")).thenReturn("pass");
        RecipientSuggestionService recipientSvc = mock(RecipientSuggestionService.class);
        MailboxService mailboxSvc = mock(MailboxService.class);
        when(mailboxSvc.resolveMailboxEmail("user@bnxmail.com")).thenReturn("user@bnxmail.com");
        return new MailReceiveController(service, sessionService, recipientSvc, mailboxSvc);
    }

    private Authentication mockAuth() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("user@bnxmail.com");
        return auth;
    }

    @Test
    @DisplayName("Tests 1-5: Starred snooze, hard refresh, restart persistence, multi-folder, and unsnooze")
    void fullSnoozePersistenceAndUnsnoozeLifecycle() throws Exception {
        String userEmail = "user@bnxmail.com";

        // Seed 1 starred email originally in Sent, and 1 email in INBOX
        long sentUid = imapState.addMessage("Sent", "Starred Sent Email", "user@bnxmail.com");
        starredEmailRepository.saveAndFlush(StarredEmail.builder()
                .userEmail(userEmail)
                .uid(String.valueOf(sentUid))
                .folderName("Sent")
                .build());

        long inboxUid = imapState.addMessage("INBOX", "Inbox Email", "sender@example.com");

        MailReceiveService service1 = createServiceWithImapState();
        MailReceiveController controller1 = createController(service1);
        Authentication auth = mockAuth();

        String wakeUpUtc = Instant.now().plusSeconds(7200).toString();

        // Test 1: Snooze from Starred
        ResponseEntity<ApiResponse<Void>> snoozeStarredResp = controller1.snoozeEmail(
                String.valueOf(sentUid), wakeUpUtc, "STARRED", false, null, "Bearer tok", auth);
        assertTrue(snoozeStarredResp.getStatusCode().is2xxSuccessful());

        List<SnoozedEmail> dbAfterStarredSnooze = snoozedEmailRepository.findByUserEmailAndProcessedFalse(userEmail);
        assertEquals(1, dbAfterStarredSnooze.size());
        assertEquals("Sent", dbAfterStarredSnooze.get(0).getOriginalFolderName());
        String snoozedSentUid = dbAfterStarredSnooze.get(0).getUid();

        // Test 2: Hard refresh (repeated GET /api/mail/snoozed calls)
        for (int i = 0; i < 3; i++) {
            ResponseEntity<ApiResponse<InboxResponse>> snoozedResp =
                    controller1.getSnoozed(1, 50, "Bearer tok", auth);
            assertTrue(snoozedResp.getStatusCode().is2xxSuccessful());
            List<EmailDTO> emails = snoozedResp.getBody().getData().getEmails();
            assertEquals(1, emails.size());
            assertEquals("Starred Sent Email", emails.get(0).getSubject());
            assertNotNull(emails.get(0).getWakeUpAt());
            assertEquals("Sent", emails.get(0).getOriginalFolderName());
            assertTrue(emails.get(0).isStarred());
        }

        // Test 4: Snooze another email from INBOX -> both appear in Snoozed
        ResponseEntity<ApiResponse<Void>> snoozeInboxResp = controller1.snoozeEmail(
                String.valueOf(inboxUid), wakeUpUtc, "INBOX", false, null, "Bearer tok", auth);
        assertTrue(snoozeInboxResp.getStatusCode().is2xxSuccessful());
        assertEquals(2, snoozedEmailRepository.findByUserEmailAndProcessedFalse(userEmail).size());

        // Test 3: Simulate backend restart (fresh service & controller instances backed by same DB)
        MailReceiveService serviceAfterRestart = createServiceWithImapState();
        MailReceiveController controllerAfterRestart = createController(serviceAfterRestart);

        ResponseEntity<ApiResponse<InboxResponse>> afterRestartResp =
                controllerAfterRestart.getSnoozed(1, 50, "Bearer tok", auth);
        assertTrue(afterRestartResp.getStatusCode().is2xxSuccessful());
        List<EmailDTO> snoozedAfterRestart = afterRestartResp.getBody().getData().getEmails();
        assertEquals(2, snoozedAfterRestart.size());
        assertTrue(snoozedAfterRestart.stream().anyMatch(e -> "Starred Sent Email".equals(e.getSubject())));
        assertTrue(snoozedAfterRestart.stream().anyMatch(e -> "Inbox Email".equals(e.getSubject())));

        // Test 5: Manual unsnooze of the Starred-from-Sent email -> removed from Snoozed, restored to Sent
        ResponseEntity<ApiResponse<Void>> unsnoozeResp = controllerAfterRestart.snoozeEmail(
                snoozedSentUid, null, "Snoozed", true, null, "Bearer tok", auth);
        assertTrue(unsnoozeResp.getStatusCode().is2xxSuccessful());

        assertEquals(1, snoozedEmailRepository.findByUserEmailAndProcessedFalse(userEmail).size());
        assertEquals(1, imapState.folders.get("Sent").size());

        ResponseEntity<ApiResponse<InboxResponse>> finalSnoozedResp =
                controllerAfterRestart.getSnoozed(1, 50, "Bearer tok", auth);
        List<EmailDTO> remainingSnoozed = finalSnoozedResp.getBody().getData().getEmails();
        assertEquals(1, remainingSnoozed.size());
        assertEquals("Inbox Email", remainingSnoozed.get(0).getSubject());
    }
}
