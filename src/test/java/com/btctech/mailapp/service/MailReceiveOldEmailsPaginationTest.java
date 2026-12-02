package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.EmailDTO;
import com.btctech.mailapp.dto.FolderResult;
import com.btctech.mailapp.dto.SpamClassificationResult;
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
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MailReceiveOldEmailsPaginationTest {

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

        when(starredRepo.findByUserEmailAndUid(anyString(), anyString())).thenReturn(Collections.emptyList());
        when(labelRepo.findByUserEmailAndEmailUid(anyString(), anyString())).thenReturn(Collections.emptyList());
        when(blockedRepo.findByUserEmail(anyString())).thenReturn(Collections.emptyList());

        SpamClassificationResult cleanResult = new SpamClassificationResult();
        cleanResult.setVerdict(SpamClassificationResult.Verdict.INBOX);
        cleanResult.setCategory("PRIMARY");
        when(spamClassifierService.classify(any(Message.class), anyString())).thenReturn(cleanResult);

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

    @SuppressWarnings("unchecked")
    private void suppressBackgroundSpamScan(String email) {
        Map<String, Long> map = (Map<String, Long>) ReflectionTestUtils.getField(mailReceiveService, "lastProcessedUserTime");
        if (map != null) {
            map.put(email.trim().toLowerCase(), System.currentTimeMillis());
        }
    }

    private MimeMessage buildMimeMessage(String from, String to, String subject, String body, Date sentDate, String msgId, boolean seen) throws Exception {
        Session session = Session.getInstance(new Properties());
        MimeMessage msg = new MimeMessage(session) {
            @Override
            public Folder getFolder() {
                return null;
            }
        };
        msg.setHeader("From", from);
        msg.setHeader("To", to);
        msg.setSubject(subject, "UTF-8");
        msg.setSentDate(sentDate);
        msg.setText(body, "UTF-8");
        if (seen) {
            msg.setFlag(Flags.Flag.SEEN, true);
        }
        msg.saveChanges();
        msg.setHeader("Message-ID", msgId);
        return msg;
    }

    private MimeMessage buildDeepNestedAndUnknownCharsetMessage(String from, String to, String subject, Date sentDate, String msgId) throws Exception {
        Session session = Session.getInstance(new Properties());
        MimeMessage msg = new MimeMessage(session);
        msg.setHeader("From", from);
        msg.setHeader("To", to);
        msg.setSubject(subject, "UTF-8");
        msg.setSentDate(sentDate);
        msg.setHeader("Message-ID", msgId);

        // 3-level nested multipart: mixed -> related -> alternative
        MimeBodyPart plainPart = new MimeBodyPart();
        plainPart.setContent("Legacy plain body text", "text/plain; charset=x-unknown-legacy-99");
        MimeBodyPart htmlPart = new MimeBodyPart();
        htmlPart.setContent("<p>Legacy nested HTML body</p>", "text/html; charset=UTF-8");

        MimeMultipart alt = new MimeMultipart("alternative");
        alt.addBodyPart(plainPart);
        alt.addBodyPart(htmlPart);
        MimeBodyPart altWrapper = new MimeBodyPart();
        altWrapper.setContent(alt);

        MimeMultipart related = new MimeMultipart("related");
        related.addBodyPart(altWrapper);
        MimeBodyPart relWrapper = new MimeBodyPart();
        relWrapper.setContent(related);

        MimeBodyPart attachment = new MimeBodyPart();
        attachment.setFileName("legacy_invoice.pdf");
        attachment.setDisposition(jakarta.mail.Part.ATTACHMENT);
        attachment.setDataHandler(new jakarta.activation.DataHandler(
                new jakarta.mail.util.ByteArrayDataSource(
                        new ByteArrayInputStream("PDFDATA".getBytes(StandardCharsets.UTF_8)),
                        "application/pdf"
                )
        ));

        MimeMultipart mixed = new MimeMultipart("mixed");
        mixed.addBodyPart(relWrapper);
        mixed.addBodyPart(attachment);

        msg.setContent(mixed);
        msg.saveChanges();
        return msg;
    }

    private Folder mockImapFolder(String folderName, List<MimeMessage> orderedOldToNew) throws Exception {
        Folder folder = mock(Folder.class, withSettings().extraInterfaces(UIDFolder.class));
        UIDFolder uidFolder = (UIDFolder) folder;
        when(folder.exists()).thenReturn(true);
        when(folder.isOpen()).thenReturn(true);
        when(folder.getFullName()).thenReturn(folderName);
        when(folder.getMessageCount()).thenReturn(orderedOldToNew.size());
        when(folder.getUnreadMessageCount()).thenReturn((int) orderedOldToNew.stream()
                .filter(m -> {
                    try { return !m.isSet(Flags.Flag.SEEN); } catch (Exception e) { return false; }
                }).count());

        for (int i = 0; i < orderedOldToNew.size(); i++) {
            MimeMessage m = orderedOldToNew.get(i);
            long uid = 100L + i + 1;
            when(uidFolder.getUID(m)).thenReturn(uid);
        }

        when(folder.getMessages(anyInt(), anyInt())).thenAnswer(inv -> {
            int start = inv.getArgument(0);
            int end = inv.getArgument(1);
            int fromIdx = Math.max(0, start - 1);
            int toIdx = Math.min(orderedOldToNew.size(), end);
            if (fromIdx >= toIdx) return new Message[0];
            return orderedOldToNew.subList(fromIdx, toIdx).toArray(new Message[0]);
        });
        return folder;
    }

    @Test
    @DisplayName("Inbox retrieves all old and new emails across pages with resilient parsing and no date cutoff")
    void testGetInboxRetrievesAllOldAndNewEmailsAcrossPages() throws Exception {
        String userEmail = "alice12345@bnxmail.com";
        suppressBackgroundSpamScan(userEmail);

        List<MimeMessage> msgs = new java.util.ArrayList<>();
        // 25 messages: oldest is 400 days ago, including deeply nested multipart & unquoted malformed display name
        for (int i = 0; i < 25; i++) {
            Date date = Date.from(Instant.now().minus(400L - (i * 15L), ChronoUnit.DAYS));
            if (i == 0) {
                MimeMessage legacyDeep = buildDeepNestedAndUnknownCharsetMessage(
                        "Legacy, Vendor <billing@vendor.com>",
                        userEmail,
                        "Old 400-day nested MIME email",
                        date,
                        "<legacy-0@vendor.com>"
                );
                msgs.add(legacyDeep);
            } else {
                msgs.add(buildMimeMessage(
                        "sender" + i + "@example.com",
                        userEmail,
                        "Inbox Email #" + i,
                        "Body " + i,
                        date,
                        "<inbox-" + i + "@example.com>",
                        i % 2 == 0
                ));
            }
        }

        Store store = mock(Store.class);
        Folder inboxFolder = mockImapFolder("INBOX", msgs);
        when(store.getFolder("INBOX")).thenReturn(inboxFolder);
        doReturn(store).when(mailReceiveService).connect(userEmail, "secret");

        // Page 1 (limit=20): returns 20 newest (#5..#24), totalCount = 25
        FolderResult page1 = mailReceiveService.getInbox(userEmail, "secret", 1, 20);
        assertEquals(25, page1.getTotalCount());
        assertEquals(20, page1.getEmails().size());
        assertEquals("Inbox Email #24", page1.getEmails().get(0).getSubject());

        // Page 2 (limit=20): returns remaining 5 oldest (#0..#4), including the 400-day legacy nested MIME message
        FolderResult page2 = mailReceiveService.getInbox(userEmail, "secret", 2, 20);
        assertEquals(25, page2.getTotalCount());
        assertEquals(5, page2.getEmails().size());
        EmailDTO oldest = page2.getEmails().get(4);
        assertEquals("Old 400-day nested MIME email", oldest.getSubject());
        assertTrue(oldest.isHasAttachments());
        assertEquals(List.of("legacy_invoice.pdf"), oldest.getAttachments());
        assertEquals("<p>Legacy nested HTML body</p>", oldest.getHtmlBody());
    }

    @Test
    @DisplayName("Sent resolves non-empty legacy folders, merges Sent + INBOX.Sent without duplicates, and paginates old mail")
    void testGetSentMergesMultipleSentFoldersAndPrefersNonEmpty() throws Exception {
        String userEmail = "bob12345@bnxmail.com";
        Store store = mock(Store.class);
        Folder defaultFolder = mock(Folder.class);
        Folder emptyInbox = mock(Folder.class);

        when(store.getDefaultFolder()).thenReturn(defaultFolder);
        when(defaultFolder.list("*")).thenReturn(new Folder[0]);
        when(store.getFolder("INBOX")).thenReturn(emptyInbox);
        when(emptyInbox.exists()).thenReturn(false);

        // Prepare other Sent candidate folders as non-existent
        for (String cand : List.of("SENT", "Sent Messages", "Sent Items", "INBOX/Sent", "[Gmail]/Sent Mail", "Sent Mail", "SentMessages", "Sent messages")) {
            Folder f = mock(Folder.class);
            when(f.exists()).thenReturn(false);
            when(store.getFolder(cand)).thenReturn(f);
        }

        // Legacy Sent emails in INBOX.Sent (older, plus 1 duplicate Message-ID also present in Sent)
        List<MimeMessage> legacySentMsgs = new java.util.ArrayList<>();
        for (int i = 0; i < 15; i++) {
            Date d = Date.from(Instant.now().minus(300L - (i * 10L), ChronoUnit.DAYS));
            legacySentMsgs.add(buildMimeMessage(
                    "bob12345@btctech.shop",
                    "client" + i + "@example.com",
                    "Legacy Sent #" + i,
                    "Legacy body " + i,
                    d,
                    "<sent-legacy-" + i + "@bnxmail.com>",
                    true
            ));
        }
        // Recent Sent emails in Sent (10 new + 1 overlapping Message-ID)
        List<MimeMessage> primarySentMsgs = new java.util.ArrayList<>();
        primarySentMsgs.add(buildMimeMessage(
                userEmail,
                "client14@example.com",
                "Legacy Sent #14",
                "Legacy body 14",
                Date.from(Instant.now().minus(160L, ChronoUnit.DAYS)),
                "<sent-legacy-14@bnxmail.com>",
                true
        ));
        for (int i = 0; i < 10; i++) {
            Date d = Date.from(Instant.now().minus(10L - i, ChronoUnit.DAYS));
            primarySentMsgs.add(buildMimeMessage(
                    userEmail,
                    "newclient" + i + "@example.com",
                    "Recent Sent #" + i,
                    "Recent body " + i,
                    d,
                    "<sent-recent-" + i + "@bnxmail.com>",
                    true
            ));
        }

        Folder primarySent = mockImapFolder("Sent", primarySentMsgs);
        Folder legacyInboxSent = mockImapFolder("INBOX.Sent", legacySentMsgs);
        when(store.getFolder("Sent")).thenReturn(primarySent);
        when(store.getFolder("INBOX.Sent")).thenReturn(legacyInboxSent);
        doReturn(store).when(mailReceiveService).connect(userEmail, "secret");

        // Total unique Sent messages = 15 legacy + 10 recent = 25
        FolderResult page1 = mailReceiveService.getSent(userEmail, "secret", 1, 20);
        assertEquals(25, page1.getTotalCount());
        assertEquals(20, page1.getEmails().size());
        assertEquals("Recent Sent #9", page1.getEmails().get(0).getSubject());

        FolderResult page2 = mailReceiveService.getSent(userEmail, "secret", 2, 20);
        assertEquals(25, page2.getTotalCount());
        assertEquals(5, page2.getEmails().size());
        assertEquals("Legacy Sent #0", page2.getEmails().get(4).getSubject());

        // When "Sent" exists but has 0 messages and "INBOX.Sent" has messages, resolveSentFolderName selects INBOX.Sent
        Folder emptySent = mockImapFolder("Sent", Collections.emptyList());
        when(store.getFolder("Sent")).thenReturn(emptySent);
        assertEquals("INBOX.Sent", mailReceiveService.resolveSentFolderName(store));
    }

    private Store createBlankMockStore() throws Exception {
        Store store = mock(Store.class);
        Folder defaultFolder = mock(Folder.class);
        Folder emptyInbox = mock(Folder.class);
        when(store.getDefaultFolder()).thenReturn(defaultFolder);
        when(defaultFolder.list("*")).thenReturn(new Folder[0]);
        when(store.getFolder(anyString())).thenAnswer(inv -> {
            Folder f = mock(Folder.class);
            when(f.exists()).thenReturn(false);
            return f;
        });
        when(emptyInbox.exists()).thenReturn(false);
        when(store.getFolder("INBOX")).thenReturn(emptyInbox);
        return store;
    }

    @Test
    @DisplayName("Empty primary Trash/Drafts/Archive/Spam/Snoozed never hides populated legacy INBOX.* folders and Snoozed preserves wakeUpAt")
    void testLegacyFoldersNotShadowedByEmptyPrimaryFolders() throws Exception {
        String userEmail = "carol@bnxmail.com";
        suppressBackgroundSpamScan(userEmail);
        Store store = createBlankMockStore();

        MimeMessage oldDraft = buildMimeMessage(userEmail, "to@example.com", "Old Draft 2024", "Draft body",
                Date.from(Instant.now().minus(365, ChronoUnit.DAYS)), "<draft-old-1@bnxmail.com>", true);
        MimeMessage oldTrash = buildMimeMessage("sender@example.com", userEmail, "Old Trash 2024", "Trash body",
                Date.from(Instant.now().minus(300, ChronoUnit.DAYS)), "<trash-old-1@bnxmail.com>", true);
        MimeMessage oldArchive = buildMimeMessage("boss@example.com", userEmail, "Old Archive 2024", "Archive body",
                Date.from(Instant.now().minus(250, ChronoUnit.DAYS)), "<archive-old-1@bnxmail.com>", true);
        MimeMessage oldSpam = buildMimeMessage("promo@spam.com", userEmail, "Old Spam 2024", "Spam body",
                Date.from(Instant.now().minus(200, ChronoUnit.DAYS)), "<spam-old-1@spam.com>", false);
        Folder fInboxSnoozed = mock(Folder.class, withSettings().extraInterfaces(UIDFolder.class));
        MimeMessage oldSnoozed = new MimeMessage(Session.getInstance(new Properties())) {
            @Override public Folder getFolder() { return fInboxSnoozed; }
        };
        oldSnoozed.setHeader("From", "client@example.com");
        oldSnoozed.setHeader("To", userEmail);
        oldSnoozed.setSubject("Snoozed Followup", "UTF-8");
        oldSnoozed.setSentDate(Date.from(Instant.now().minus(90, ChronoUnit.DAYS)));
        oldSnoozed.setText("Snooze body", "UTF-8");
        oldSnoozed.saveChanges();
        oldSnoozed.setHeader("Message-ID", "<snoozed-1@example.com>");

        Folder fDraftsEmpty = mockImapFolder("Drafts", Collections.emptyList());
        Folder fInboxDrafts = mockImapFolder("INBOX.Drafts", List.of(oldDraft));
        Folder fTrashEmpty = mockImapFolder("Trash", Collections.emptyList());
        Folder fInboxTrash = mockImapFolder("INBOX.Trash", List.of(oldTrash));
        Folder fArchiveEmpty = mockImapFolder("Archive", Collections.emptyList());
        Folder fInboxArchive = mockImapFolder("INBOX.Archive", List.of(oldArchive));
        Folder fSpamEmpty = mockImapFolder("Spam", Collections.emptyList());
        Folder fInboxSpam = mockImapFolder("INBOX.Spam", List.of(oldSpam));
        Folder fSnoozedEmpty = mockImapFolder("Snoozed", Collections.emptyList());
        when(fInboxSnoozed.exists()).thenReturn(true);
        when(fInboxSnoozed.isOpen()).thenReturn(true);
        when(fInboxSnoozed.getFullName()).thenReturn("INBOX.Snoozed");
        when(fInboxSnoozed.getMessageCount()).thenReturn(1);
        when(((UIDFolder) fInboxSnoozed).getUID(oldSnoozed)).thenReturn(101L);
        when(fInboxSnoozed.getMessages(1, 1)).thenReturn(new Message[]{oldSnoozed});

        when(store.getFolder("Drafts")).thenReturn(fDraftsEmpty);
        when(store.getFolder("INBOX.Drafts")).thenReturn(fInboxDrafts);
        when(store.getFolder("Trash")).thenReturn(fTrashEmpty);
        when(store.getFolder("INBOX.Trash")).thenReturn(fInboxTrash);
        when(store.getFolder("Archive")).thenReturn(fArchiveEmpty);
        when(store.getFolder("INBOX.Archive")).thenReturn(fInboxArchive);
        when(store.getFolder("Spam")).thenReturn(fSpamEmpty);
        when(store.getFolder("INBOX.Spam")).thenReturn(fInboxSpam);
        when(store.getFolder("Snoozed")).thenReturn(fSnoozedEmpty);
        when(store.getFolder("INBOX.Snoozed")).thenReturn(fInboxSnoozed);

        when(snoozedRepo.findByUserEmailAndProcessedFalse(userEmail)).thenReturn(List.of(
                SnoozedEmail.builder()
                        .id(1L)
                        .userEmail(userEmail)
                        .uid("101")
                        .originalFolderName("INBOX")
                        .wakeUpAt(LocalDateTime.now().plusDays(2))
                        .processed(false)
                        .build()
        ));

        doReturn(store).when(mailReceiveService).connect(userEmail, "secret");

        FolderResult draftsRes = mailReceiveService.getDrafts(userEmail, "secret", 1, 20);
        assertEquals(1, draftsRes.getTotalCount());
        assertEquals("Old Draft 2024", draftsRes.getEmails().get(0).getSubject());

        FolderResult trashRes = mailReceiveService.getTrash(userEmail, "secret", 1, 20);
        assertEquals(1, trashRes.getTotalCount());
        assertEquals("Old Trash 2024", trashRes.getEmails().get(0).getSubject());

        FolderResult archiveRes = mailReceiveService.getArchive(userEmail, "secret", 1, 20);
        assertEquals(1, archiveRes.getTotalCount());
        assertEquals("Old Archive 2024", archiveRes.getEmails().get(0).getSubject());

        FolderResult spamRes = mailReceiveService.getSpam(userEmail, "secret", 1, 20);
        assertEquals(1, spamRes.getTotalCount());
        assertEquals("Old Spam 2024", spamRes.getEmails().get(0).getSubject());

        FolderResult snoozedRes = mailReceiveService.getSnoozed(userEmail, "secret", 1, 20);
        assertEquals(1, snoozedRes.getTotalCount());
        assertEquals("Snoozed Followup", snoozedRes.getEmails().get(0).getSubject());
        assertNotNull(snoozedRes.getEmails().get(0).getWakeUpAt());
    }

    @Test
    @DisplayName("All Mail returns retained messages across Inbox, Sent, Drafts, Archive, Snoozed excluding Trash/Spam across pages")
    void testGetAllMailReturnsHistoricalEmailsAcrossFolders() throws Exception {
        String userEmail = "dave@bnxmail.com";
        Store store = createBlankMockStore();

        MimeMessage mInbox = buildMimeMessage("a@ex.com", userEmail, "Inbox Ancient", "Body 1",
                Date.from(Instant.now().minus(500, ChronoUnit.DAYS)), "<m-inbox-1@ex.com>", true);
        MimeMessage mSent = buildMimeMessage(userEmail, "b@ex.com", "Sent Ancient", "Body 2",
                Date.from(Instant.now().minus(400, ChronoUnit.DAYS)), "<m-sent-1@ex.com>", true);
        MimeMessage mDraft = buildMimeMessage(userEmail, "c@ex.com", "Draft Ancient", "Body 3",
                Date.from(Instant.now().minus(300, ChronoUnit.DAYS)), "<m-draft-1@ex.com>", true);
        MimeMessage mArchive = buildMimeMessage("d@ex.com", userEmail, "Archive Ancient", "Body 4",
                Date.from(Instant.now().minus(200, ChronoUnit.DAYS)), "<m-archive-1@ex.com>", true);
        MimeMessage mSnoozed = buildMimeMessage("e@ex.com", userEmail, "Snoozed Recent", "Body 5",
                Date.from(Instant.now().minus(10, ChronoUnit.DAYS)), "<m-snooze-1@ex.com>", true);
        MimeMessage mTrash = buildMimeMessage("f@ex.com", userEmail, "Trash Excluded", "Body 6",
                Date.from(Instant.now().minus(5, ChronoUnit.DAYS)), "<m-trash-1@ex.com>", true);
        MimeMessage mSpam = buildMimeMessage("g@ex.com", userEmail, "Spam Excluded", "Body 7",
                Date.from(Instant.now().minus(2, ChronoUnit.DAYS)), "<m-spam-1@ex.com>", false);

        Folder fInbox = mockImapFolder("INBOX", List.of(mInbox));
        Folder fInboxSent = mockImapFolder("INBOX.Sent", List.of(mSent));
        Folder fDrafts = mockImapFolder("Drafts", List.of(mDraft));
        Folder fArchive = mockImapFolder("Archive", List.of(mArchive));
        Folder fSnoozed = mockImapFolder("Snoozed", List.of(mSnoozed));
        Folder fTrash = mockImapFolder("Trash", List.of(mTrash));
        Folder fSpam = mockImapFolder("Spam", List.of(mSpam));

        when(store.getFolder("INBOX")).thenReturn(fInbox);
        when(store.getFolder("INBOX.Sent")).thenReturn(fInboxSent);
        when(store.getFolder("Drafts")).thenReturn(fDrafts);
        when(store.getFolder("Archive")).thenReturn(fArchive);
        when(store.getFolder("Snoozed")).thenReturn(fSnoozed);
        when(store.getFolder("Trash")).thenReturn(fTrash);
        when(store.getFolder("Spam")).thenReturn(fSpam);
        doReturn(store).when(mailReceiveService).connect(userEmail, "secret");

        FolderResult page1 = mailReceiveService.getAllMail(userEmail, "secret", 1, 3);
        assertEquals(5, page1.getTotalCount());
        assertEquals(3, page1.getEmails().size());
        assertEquals("Snoozed Recent", page1.getEmails().get(0).getSubject());

        FolderResult page2 = mailReceiveService.getAllMail(userEmail, "secret", 2, 3);
        assertEquals(5, page2.getTotalCount());
        assertEquals(2, page2.getEmails().size());
        assertEquals("Inbox Ancient", page2.getEmails().get(1).getSubject());
    }

    @Test
    @DisplayName("Important, Starred, and Label queries preserve distinct folders with identical UIDs and scan full category history")
    void testCrossFolderUidPreservationAndFullCategoryScan() throws Exception {
        String userEmail = "eve@bnxmail.com";
        Store store = createBlankMockStore();

        // UID 101 in BOTH INBOX and INBOX.Sent must not collide or drop one another
        Folder inboxFolder = mock(Folder.class, withSettings().extraInterfaces(UIDFolder.class));
        Folder sentFolder = mock(Folder.class, withSettings().extraInterfaces(UIDFolder.class));
        MimeMessage inboxMsg = new MimeMessage(Session.getInstance(new Properties())) {
            @Override public Folder getFolder() { return inboxFolder; }
        };
        inboxMsg.setHeader("From", "alice@ex.com");
        inboxMsg.setHeader("To", userEmail);
        inboxMsg.setSubject("Important Inbox UID 101", "UTF-8");
        inboxMsg.setSentDate(Date.from(Instant.now().minus(200, ChronoUnit.DAYS)));
        inboxMsg.setText("Body", "UTF-8");
        inboxMsg.saveChanges();
        inboxMsg.setHeader("Message-ID", "<imp-inbox@ex.com>");

        MimeMessage sentMsg = new MimeMessage(Session.getInstance(new Properties())) {
            @Override public Folder getFolder() { return sentFolder; }
        };
        sentMsg.setHeader("From", userEmail);
        sentMsg.setHeader("To", "bob@ex.com");
        sentMsg.setSubject("Important Sent UID 101", "UTF-8");
        sentMsg.setSentDate(Date.from(Instant.now().minus(100, ChronoUnit.DAYS)));
        sentMsg.setText("Body", "UTF-8");
        sentMsg.saveChanges();
        sentMsg.setHeader("Message-ID", "<imp-sent@ex.com>");

        when(inboxFolder.exists()).thenReturn(true);
        when(inboxFolder.isOpen()).thenReturn(true);
        when(inboxFolder.getFullName()).thenReturn("INBOX");
        when(inboxFolder.getMessageCount()).thenReturn(1);
        when(((UIDFolder) inboxFolder).getUID(inboxMsg)).thenReturn(101L);
        when(((UIDFolder) inboxFolder).getMessageByUID(101L)).thenReturn(inboxMsg);

        when(sentFolder.exists()).thenReturn(true);
        when(sentFolder.isOpen()).thenReturn(true);
        when(sentFolder.getFullName()).thenReturn("INBOX.Sent");
        when(sentFolder.getMessageCount()).thenReturn(1);
        when(((UIDFolder) sentFolder).getUID(sentMsg)).thenReturn(101L);
        when(((UIDFolder) sentFolder).getMessageByUID(101L)).thenReturn(sentMsg);

        when(store.getFolder("INBOX")).thenReturn(inboxFolder);
        when(store.getFolder("INBOX.Sent")).thenReturn(sentFolder);

        when(importantRepo.findByUserEmailAndIsImportantTrue(userEmail)).thenReturn(new java.util.ArrayList<>(List.of(
                ImportantEmail.builder().id(1L).userEmail(userEmail).uid("101").folderName("INBOX").isImportant(true).score(90.0).build(),
                ImportantEmail.builder().id(2L).userEmail(userEmail).uid("101").folderName("Sent").isImportant(true).score(85.0).build()
        )));
        when(starredRepo.findByUserEmail(userEmail)).thenReturn(new java.util.ArrayList<>(List.of(
                StarredEmail.builder().id(1L).userEmail(userEmail).uid("101").folderName("INBOX").build(),
                StarredEmail.builder().id(2L).userEmail(userEmail).uid("101").folderName("Sent").build()
        )));
        MailLabel workLabel = MailLabel.builder().id(77L).userEmail(userEmail).name("Work").build();
        when(labelRepo.findByUserEmailAndLabelId(userEmail, 77L)).thenReturn(new java.util.ArrayList<>(List.of(
                MailLabelMapping.builder().id(1L).userEmail(userEmail).emailUid("101").folderName("INBOX").label(workLabel).build(),
                MailLabelMapping.builder().id(2L).userEmail(userEmail).emailUid("101").folderName("Sent").label(workLabel).build()
        )));

        doReturn(store).when(mailReceiveService).connect(userEmail, "secret");

        FolderResult impRes = mailReceiveService.getImportant(userEmail, "secret", 1, 20);
        assertEquals(2, impRes.getTotalCount());
        assertEquals(2, impRes.getEmails().size());

        FolderResult starRes = mailReceiveService.getStarred(userEmail, "secret", 1, 20);
        assertEquals(2, starRes.getTotalCount());
        assertEquals(2, starRes.getEmails().size());

        FolderResult lblRes = mailReceiveService.getEmailsByLabel(userEmail, "secret", 77L, 1, 20);
        assertEquals(2, lblRes.getTotalCount());
        assertEquals(2, lblRes.getEmails().size());

        // Category scan beyond 100 messages: oldest message #0 is PROMOTIONS among 120 INBOX emails
        List<MimeMessage> largeInbox = new java.util.ArrayList<>();
        SpamClassificationResult promoVerdict = new SpamClassificationResult();
        promoVerdict.setVerdict(SpamClassificationResult.Verdict.INBOX);
        promoVerdict.setCategory("PROMOTIONS");
        SpamClassificationResult primaryVerdict = new SpamClassificationResult();
        primaryVerdict.setVerdict(SpamClassificationResult.Verdict.INBOX);
        primaryVerdict.setCategory("PRIMARY");

        for (int i = 0; i < 120; i++) {
            MimeMessage m = buildMimeMessage("sender" + i + "@ex.com", userEmail,
                    i == 0 ? "Ancient Promo 300d" : "Primary Msg #" + i,
                    "Body " + i,
                    Date.from(Instant.now().minus(300L - i, ChronoUnit.DAYS)),
                    "<cat-" + i + "@ex.com>", true);
            largeInbox.add(m);
            when(spamClassifierService.classify(m, userEmail)).thenReturn(i == 0 ? promoVerdict : primaryVerdict);
        }
        Folder largeInboxFolder = mockImapFolder("INBOX", largeInbox);
        when(store.getFolder("INBOX")).thenReturn(largeInboxFolder);

        FolderResult promoRes = mailReceiveService.getEmailsByCategory(userEmail, "secret", "PROMOTIONS", 1, 20);
        assertEquals(1, promoRes.getTotalCount());
        assertEquals("Ancient Promo 300d", promoRes.getEmails().get(0).getSubject());
    }
}
