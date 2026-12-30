package com.btctech.mailapp.service;

import com.btctech.mailapp.controller.MailReceiveController;
import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.entity.ImportantEmail;
import com.btctech.mailapp.entity.MailLabel;
import com.btctech.mailapp.entity.MailLabelMapping;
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
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MailSnoozeUnsnoozeTest {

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

    private abstract static class UidMockFolder extends Folder implements UIDFolder {
        protected UidMockFolder() {
            super(null);
        }
    }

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
    }

    private MailReceiveService.ManagedImapSession mockSessionWithStore(Store store) throws Exception {
        var ctor = MailReceiveService.ManagedImapSession.class.getDeclaredConstructor(Store.class, Runnable.class);
        ctor.setAccessible(true);
        MailReceiveService.ManagedImapSession session = ctor.newInstance(store, (Runnable) () -> {});
        doReturn(session).when(mailReceiveService).openManagedSession(anyString(), anyString());
        return session;
    }

    @Test
    @DisplayName("unsnoozeEmail restores email from Snoozed to INBOX, migrates flags/mappings, and deletes snooze DB record")
    void unsnoozeEmail_restoresToInboxAndClearsDb() throws Exception {
        String email = "user@example.com";
        String snoozedUid = "42";
        String inboxNewUid = "108";

        Store store = mock(Store.class);
        mockSessionWithStore(store);

        Folder defaultFolder = mock(Folder.class);
        when(store.getDefaultFolder()).thenReturn(defaultFolder);
        when(defaultFolder.list()).thenReturn(new Folder[0]);

        UidMockFolder snoozedFolder = mock(UidMockFolder.class);
        when(snoozedFolder.getFullName()).thenReturn("Snoozed");
        when(snoozedFolder.getName()).thenReturn("Snoozed");
        when(snoozedFolder.exists()).thenReturn(true);
        when(store.getFolder("Snoozed")).thenReturn(snoozedFolder);

        UidMockFolder inboxFolder = mock(UidMockFolder.class);
        when(inboxFolder.getFullName()).thenReturn("INBOX");
        when(inboxFolder.exists()).thenReturn(true);
        when(store.getFolder("INBOX")).thenReturn(inboxFolder);

        Message snoozedMsg = mock(Message.class);
        when(snoozedMsg.isSet(Flags.Flag.DRAFT)).thenReturn(false);
        when(snoozedFolder.getMessageByUID(42L)).thenReturn(snoozedMsg);

        Message copiedInboxMsg = mock(Message.class);
        when(inboxFolder.getMessageCount()).thenReturn(1);
        when(inboxFolder.getMessage(1)).thenReturn(copiedInboxMsg);
        when(inboxFolder.getUID(copiedInboxMsg)).thenReturn(108L);

        StarredEmail star = StarredEmail.builder().userEmail(email).uid(snoozedUid).folderName("Snoozed").build();
        ImportantEmail imp = ImportantEmail.builder().userEmail(email).uid(snoozedUid).folderName("Snoozed").build();
        MailLabelMapping lbl = MailLabelMapping.builder().userEmail(email).emailUid(snoozedUid).folderName("Snoozed")
                .label(MailLabel.builder().id(7L).name("Work").build()).build();

        when(starredRepo.findByUserEmailAndUid(email, snoozedUid)).thenReturn(List.of(star));
        when(importantRepo.findByUserEmailAndUid(email, snoozedUid)).thenReturn(List.of(imp));
        when(labelRepo.findByUserEmailAndEmailUid(email, snoozedUid)).thenReturn(List.of(lbl));

        SnoozedEmail snoozeRecord = SnoozedEmail.builder()
                .id(1L)
                .userEmail(email)
                .uid(snoozedUid)
                .originalFolderName("INBOX")
                .wakeUpAt(LocalDateTime.now().plusHours(3))
                .processed(false)
                .build();
        when(snoozedRepo.findByUserEmailAndUid(email, snoozedUid)).thenReturn(List.of(snoozeRecord));

        mailReceiveService.unsnoozeEmail(email, "pass", snoozedUid);

        verify(snoozedFolder).copyMessages(argThat(msgs -> msgs.length == 1 && msgs[0] == snoozedMsg), eq(inboxFolder));
        verify(snoozedMsg).setFlag(Flags.Flag.DELETED, true);
        verify(snoozedFolder).expunge();

        assertEquals(inboxNewUid, star.getUid());
        assertEquals("INBOX", star.getFolderName());
        verify(starredRepo).save(star);

        assertEquals(inboxNewUid, imp.getUid());
        assertEquals("INBOX", imp.getFolderName());
        verify(importantRepo).save(imp);

        assertEquals(inboxNewUid, lbl.getEmailUid());
        assertEquals("INBOX", lbl.getFolderName());
        verify(labelRepo).save(lbl);

        verify(snoozedRepo).deleteAll(List.of(snoozeRecord));
        verify(snoozedRepo).flush();
    }

    @Test
    @DisplayName("unsnoozeEmail propagates DB failure and does not return success")
    void unsnoozeEmail_dbFailureThrows() throws Exception {
        String email = "user@example.com";
        String snoozedUid = "42";

        Store store = mock(Store.class);
        mockSessionWithStore(store);

        Folder defaultFolder = mock(Folder.class);
        when(store.getDefaultFolder()).thenReturn(defaultFolder);
        when(defaultFolder.list()).thenReturn(new Folder[0]);

        UidMockFolder snoozedFolder = mock(UidMockFolder.class);
        when(snoozedFolder.exists()).thenReturn(false);
        when(store.getFolder(anyString())).thenReturn(snoozedFolder);

        SnoozedEmail snoozeRecord = SnoozedEmail.builder()
                .id(1L)
                .userEmail(email)
                .uid(snoozedUid)
                .originalFolderName("INBOX")
                .wakeUpAt(LocalDateTime.now().plusHours(1))
                .build();
        when(snoozedRepo.findByUserEmailAndUid(email, snoozedUid)).thenReturn(List.of(snoozeRecord));
        doThrow(new RuntimeException("DB write failed")).when(snoozedRepo).flush();

        assertThrows(RuntimeException.class, () -> mailReceiveService.unsnoozeEmail(email, "pass", snoozedUid));
    }

    @Test
    @DisplayName("snoozeEmail persists new Snoozed folder UID even without stars/labels/important")
    void snoozeEmail_persistsTargetUid() throws Exception {
        String email = "user@example.com";
        String inboxUid = "15";

        Store store = mock(Store.class);
        mockSessionWithStore(store);

        Folder defaultFolder = mock(Folder.class);
        when(store.getDefaultFolder()).thenReturn(defaultFolder);
        when(defaultFolder.list()).thenReturn(new Folder[0]);

        UidMockFolder inboxFolder = mock(UidMockFolder.class);
        when(inboxFolder.getFullName()).thenReturn("INBOX");
        when(inboxFolder.exists()).thenReturn(true);
        when(store.getFolder("INBOX")).thenReturn(inboxFolder);

        UidMockFolder snoozedFolder = mock(UidMockFolder.class);
        when(snoozedFolder.getFullName()).thenReturn("Snoozed");
        when(snoozedFolder.exists()).thenReturn(true);
        when(store.getFolder("Snoozed")).thenReturn(snoozedFolder);

        Message inboxMsg = mock(Message.class);
        when(inboxFolder.getMessageByUID(15L)).thenReturn(inboxMsg);

        Message copiedSnoozedMsg = mock(Message.class);
        when(snoozedFolder.getMessageCount()).thenReturn(1);
        when(snoozedFolder.getMessage(1)).thenReturn(copiedSnoozedMsg);
        when(snoozedFolder.getUID(copiedSnoozedMsg)).thenReturn(99L);

        when(starredRepo.findByUserEmailAndUid(email, inboxUid)).thenReturn(Collections.emptyList());
        when(labelRepo.findByUserEmailAndEmailUid(email, inboxUid)).thenReturn(Collections.emptyList());
        when(importantRepo.findByUserEmailAndUid(email, inboxUid)).thenReturn(Collections.emptyList());
        when(snoozedRepo.findByUserEmailAndUid(email, "99")).thenReturn(Collections.emptyList());

        LocalDateTime wakeUpAt = LocalDateTime.now().plusDays(1);
        mailReceiveService.snoozeEmail(email, "pass", "INBOX", inboxUid, wakeUpAt);

        verify(snoozedRepo).saveAndFlush(argThat(se ->
                email.equals(se.getUserEmail())
                        && "99".equals(se.getUid())
                        && "INBOX".equals(se.getOriginalFolderName())
                        && wakeUpAt.equals(se.getWakeUpAt())
        ));
    }

    @Test
    @DisplayName("Controller POST /api/mail/snooze/{uid} routes unsnooze variants and preserves snooze")
    void controller_routesSnoozeAndUnsnooze() {
        MailReceiveService service = mock(MailReceiveService.class);
        SessionService sessionService = mock(SessionService.class);
        RecipientSuggestionService recipientSuggestionService = mock(RecipientSuggestionService.class);
        MailboxService mailboxService = mock(MailboxService.class);

        MailReceiveController controller = new MailReceiveController(
                service, sessionService, recipientSuggestionService, mailboxService
        );

        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("user@example.com");
        when(mailboxService.resolveMailboxEmail("user@example.com")).thenReturn("user@example.com");
        when(sessionService.getPasswordFromSession("tok")).thenReturn("pass");

        // 1. unsnooze=true query param
        ResponseEntity<ApiResponse<Void>> r1 = controller.snoozeEmail(
                "42", null, "Snoozed", true, null, "Bearer tok", auth);
        assertTrue(r1.getStatusCode().is2xxSuccessful());

        // 2. wakeUpAt omitted / null
        ResponseEntity<ApiResponse<Void>> r2 = controller.snoozeEmail(
                "43", null, "Snoozed", false, null, "Bearer tok", auth);
        assertTrue(r2.getStatusCode().is2xxSuccessful());

        // 3. folder=Snoozed with immediate/past wakeUpAt
        ResponseEntity<ApiResponse<Void>> r3 = controller.snoozeEmail(
                "44", java.time.Instant.now().toString(), "Snoozed", false, null, "Bearer tok", auth);
        assertTrue(r3.getStatusCode().is2xxSuccessful());

        // 4. JSON body unsnooze=true
        ResponseEntity<ApiResponse<Void>> r4 = controller.snoozeEmail(
                "45", null, "INBOX", false, Map.of("unsnooze", true), "Bearer tok", auth);
        assertTrue(r4.getStatusCode().is2xxSuccessful());

        verify(service).unsnoozeEmail("user@example.com", "pass", "42");
        verify(service).unsnoozeEmail("user@example.com", "pass", "43");
        verify(service).unsnoozeEmail("user@example.com", "pass", "44");
        verify(service).unsnoozeEmail("user@example.com", "pass", "45");

        // 5. Normal future snooze from INBOX
        String futureIso = java.time.Instant.now().plusSeconds(3600).toString();
        ResponseEntity<ApiResponse<Void>> r5 = controller.snoozeEmail(
                "46", futureIso, "INBOX", false, null, "Bearer tok", auth);
        assertTrue(r5.getStatusCode().is2xxSuccessful());
        verify(service).snoozeEmail(eq("user@example.com"), eq("pass"), eq("INBOX"), eq("46"), any(LocalDateTime.class));

        // 6. Offset timestamp (+05:30) converts to UTC LocalDateTime accurately
        java.time.OffsetDateTime futureOffset = java.time.OffsetDateTime.now(java.time.ZoneOffset.ofHoursMinutes(5, 30)).plusHours(2);
        LocalDateTime expectedUtc = futureOffset.withOffsetSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime();
        ResponseEntity<ApiResponse<Void>> r6 = controller.snoozeEmail(
                "47", futureOffset.toString(), "STARRED", false, null, "Bearer tok", auth);
        assertTrue(r6.getStatusCode().is2xxSuccessful());
        verify(service).snoozeEmail("user@example.com", "pass", "STARRED", "47", expectedUtc);
    }

    @Test
    @DisplayName("snoozeEmail from STARRED resolves originalFolderName to actual IMAP folder (INBOX) and prevents duplicates")
    void snoozeEmail_fromStarredResolvesOriginalFolder() throws Exception {
        String email = "user@example.com";
        String inboxUid = "21";

        Store store = mock(Store.class);
        mockSessionWithStore(store);

        Folder defaultFolder = mock(Folder.class);
        when(store.getDefaultFolder()).thenReturn(defaultFolder);
        when(defaultFolder.list()).thenReturn(new Folder[0]);

        UidMockFolder inboxFolder = mock(UidMockFolder.class);
        when(inboxFolder.getFullName()).thenReturn("INBOX");
        when(inboxFolder.exists()).thenReturn(true);
        when(store.getFolder("INBOX")).thenReturn(inboxFolder);

        UidMockFolder snoozedFolder = mock(UidMockFolder.class);
        when(snoozedFolder.getFullName()).thenReturn("Snoozed");
        when(snoozedFolder.exists()).thenReturn(true);
        when(store.getFolder("Snoozed")).thenReturn(snoozedFolder);

        Message inboxMsg = mock(Message.class);
        when(inboxFolder.getMessageByUID(21L)).thenReturn(inboxMsg);

        Message copiedSnoozedMsg = mock(Message.class);
        when(snoozedFolder.getMessageCount()).thenReturn(1);
        when(snoozedFolder.getMessage(1)).thenReturn(copiedSnoozedMsg);
        when(snoozedFolder.getUID(copiedSnoozedMsg)).thenReturn(200L);

        StarredEmail star = StarredEmail.builder().userEmail(email).uid(inboxUid).folderName("INBOX").build();
        when(starredRepo.findByUserEmailAndUid(email, inboxUid)).thenReturn(List.of(star));
        when(labelRepo.findByUserEmailAndEmailUid(email, inboxUid)).thenReturn(Collections.emptyList());
        when(importantRepo.findByUserEmailAndUid(email, inboxUid)).thenReturn(Collections.emptyList());

        SnoozedEmail oldDuplicate = SnoozedEmail.builder().id(5L).userEmail(email).uid(inboxUid).build();
        when(snoozedRepo.findByUserEmailAndUid(email, inboxUid)).thenReturn(List.of(oldDuplicate));
        when(snoozedRepo.findByUserEmailAndUid(email, "200")).thenReturn(Collections.emptyList());

        LocalDateTime wakeUpUtc = LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(4);
        mailReceiveService.snoozeEmail(email, "pass", "STARRED", inboxUid, wakeUpUtc);

        verify(snoozedRepo).deleteAll(List.of(oldDuplicate));
        verify(snoozedRepo).saveAndFlush(argThat(se ->
                email.equals(se.getUserEmail())
                        && "200".equals(se.getUid())
                        && "INBOX".equals(se.getOriginalFolderName())
                        && !se.isProcessed()
                        && wakeUpUtc.equals(se.getWakeUpAt())
        ));
    }

    @Test
    @DisplayName("SnoozeScheduler uses UTC now and sanitizes legacy virtual originalFolderName (STARRED -> INBOX)")
    void scheduler_usesUtcAndSanitizesVirtualFolder() {
        SnoozedEmailRepository repo = mock(SnoozedEmailRepository.class);
        com.btctech.mailapp.repository.UserRepository userRepo = mock(com.btctech.mailapp.repository.UserRepository.class);
        SessionService sessionSvc = mock(SessionService.class);
        MailReceiveService mailSvc = mock(MailReceiveService.class);

        com.btctech.mailapp.scheduler.SnoozeScheduler scheduler =
                new com.btctech.mailapp.scheduler.SnoozeScheduler(repo, userRepo, sessionSvc, mailSvc);

        com.btctech.mailapp.entity.User user = new com.btctech.mailapp.entity.User();
        user.setId(1L);
        user.setEmail("user@example.com");

        SnoozedEmail legacyStarredSnooze = SnoozedEmail.builder()
                .id(10L)
                .userEmail("user@example.com")
                .uid("200")
                .originalFolderName("STARRED")
                .wakeUpAt(LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1))
                .processed(false)
                .build();

        when(repo.findByProcessedFalseAndWakeUpAtBefore(any(LocalDateTime.class))).thenReturn(List.of(legacyStarredSnooze));
        when(userRepo.findByEmail("user@example.com")).thenReturn(java.util.Optional.of(user));
        when(sessionSvc.getPasswordByUserId(1L)).thenReturn("pass");

        scheduler.processSnoozedEmails();

        verify(mailSvc).moveMessage("user@example.com", "pass", "Snoozed", "200", "INBOX");
        assertTrue(legacyStarredSnooze.isProcessed());
        verify(repo).save(legacyStarredSnooze);
    }
}
