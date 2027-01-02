package com.btctech.mailapp.service;

import com.btctech.mailapp.controller.MailReceiveController;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.dto.EmailDTO;
import com.btctech.mailapp.dto.InboxResponse;
import com.btctech.mailapp.dto.SpamClassificationResult;
import com.btctech.mailapp.entity.ProcessedEmail;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:restorespamtest;MODE=MySQL;DB_CLOSE_DELAY=-1"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class RestoreSpamToInboxTest {

    @Autowired
    private SnoozedEmailRepository snoozedEmailRepository;

    @Autowired
    private StarredEmailRepository starredEmailRepository;

    @Autowired
    private ImportantEmailRepository importantEmailRepository;

    @Autowired
    private MailLabelMappingRepository labelMappingRepository;

    @Autowired
    private ProcessedEmailRepository processedEmailRepository;

    private BlockedContactRepository blockedContactRepository;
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
        final AtomicLong uidSeq = new AtomicLong(200);

        InMemoryImapState() {
            folders.put("INBOX", new LinkedHashMap<>());
            folders.put("Sent", new LinkedHashMap<>());
            folders.put("Spam", new LinkedHashMap<>());
        }

        long addMessage(String folder, String subject, String from, String to, String msgId) throws Exception {
            long uid = uidSeq.incrementAndGet();
            MimeMessage msg = new MimeMessage(Session.getInstance(new Properties()));
            msg.setFrom(new InternetAddress(from));
            msg.setRecipient(Message.RecipientType.TO, new InternetAddress(to));
            msg.setSubject(subject);
            msg.setText("Body for " + subject);
            msg.setSentDate(new Date());
            msg.saveChanges();
            msg.setHeader("Message-ID", msgId);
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
        processedEmailRepository.deleteAll();

        blockedContactRepository = mock(BlockedContactRepository.class);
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

    private MailReceiveService createService() throws Exception {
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

        for (String folderName : List.of("INBOX", "Sent", "Spam")) {
            UidMockFolder folder = mockUidFolder(folderName);
            when(store.getFolder(folderName)).thenReturn(folder);
        }
        Folder missing = mock(Folder.class);
        when(missing.exists()).thenReturn(false);
        when(store.getFolder((String) argThat(n -> n != null && !List.of("INBOX", "Sent", "Spam").contains(n))))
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
        when(folder.getMessages()).thenAnswer(inv -> imapState.folders.get(name).values().toArray(new Message[0]));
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
        when(mailboxSvc.resolveMailboxEmail("jobssteve002@bnxmail.com")).thenReturn("jobssteve002@bnxmail.com");
        return new MailReceiveController(service, sessionService, recipientSvc, mailboxSvc);
    }

    @Test
    @DisplayName("Self-sent email moved to Spam and restored via POST /api/mail/restore-spam/{uid} appears in INBOX and disappears from Spam")
    void restoreSelfSentEmailFromSpam_restoresToInboxNotSent() throws Exception {
        String userEmail = "jobssteve002@bnxmail.com";
        String msgId = "<self-sent-1@bnxmail.com>";

        long initialInboxUid = imapState.addMessage(
                "INBOX", "Testing the restore to inbox in spam folder", userEmail, userEmail, msgId);
        starredEmailRepository.saveAndFlush(StarredEmail.builder()
                .userEmail(userEmail)
                .uid(String.valueOf(initialInboxUid))
                .folderName("INBOX")
                .build());

        MailReceiveService service = createService();
        MailReceiveController controller = createController(service);
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn(userEmail);

        // 1. Move to Spam
        ResponseEntity<ApiResponse<Void>> spamResp =
                controller.markAsSpam(String.valueOf(initialInboxUid), "INBOX", "Bearer tok", auth);
        assertTrue(spamResp.getStatusCode().is2xxSuccessful());
        assertEquals(0, imapState.folders.get("INBOX").size());
        assertEquals(1, imapState.folders.get("Spam").size());

        // Get UID in Spam
        ResponseEntity<ApiResponse<InboxResponse>> spamList = controller.getSpam(1, 50, "Bearer tok", auth);
        List<EmailDTO> spamEmails = spamList.getBody().getData().getEmails();
        assertEquals(1, spamEmails.size());
        String spamUid = spamEmails.get(0).getUid();

        // 2. Restore from Spam to Inbox
        ResponseEntity<ApiResponse<Void>> restoreResp = controller.restoreFromSpam(spamUid, "Bearer tok", auth);
        assertTrue(restoreResp.getStatusCode().is2xxSuccessful());

        // 3. Verify absent from Spam & Sent, present in INBOX
        ResponseEntity<ApiResponse<InboxResponse>> spamAfter = controller.getSpam(1, 50, "Bearer tok", auth);
        assertEquals(0, spamAfter.getBody().getData().getEmails().size());
        assertEquals(0, imapState.folders.get("Sent").size());

        ResponseEntity<ApiResponse<InboxResponse>> inboxAfter = controller.getInbox(1, 50, null, "Bearer tok", auth);
        List<EmailDTO> inboxEmails = inboxAfter.getBody().getData().getEmails();
        assertEquals(1, inboxEmails.size());
        assertEquals("Testing the restore to inbox in spam folder", inboxEmails.get(0).getSubject());
        assertTrue(inboxEmails.get(0).isStarred());

        // 4. Verify ProcessedEmail updated to INBOX
        List<ProcessedEmail> processed = processedEmailRepository.findAll();
        assertFalse(processed.isEmpty());
        assertTrue(processed.stream().allMatch(pe -> "INBOX".equals(pe.getFolder())));
    }

    @Test
    @DisplayName("Third-party email restored from Spam marks sender as not spam and restores to INBOX")
    void restoreExternalEmailFromSpam_marksNotSpamAndRestoresToInbox() throws Exception {
        String userEmail = "jobssteve002@bnxmail.com";
        String senderEmail = "friend@example.com";
        long spamUid = imapState.addMessage("Spam", "Hello", senderEmail, userEmail, "<ext-1@example.com>");

        MailReceiveService service = createService();
        MailReceiveController controller = createController(service);
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn(userEmail);

        ResponseEntity<ApiResponse<Void>> restoreResp =
                controller.restoreFromSpam(String.valueOf(spamUid), "Bearer tok", auth);
        assertTrue(restoreResp.getStatusCode().is2xxSuccessful());

        verify(spamClassifierService).markSenderAsNotSpam(userEmail, senderEmail);
        assertEquals(0, imapState.folders.get("Spam").size());
        assertEquals(1, imapState.folders.get("INBOX").size());
    }
}
