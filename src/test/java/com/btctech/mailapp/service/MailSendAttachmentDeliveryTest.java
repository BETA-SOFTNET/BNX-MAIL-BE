package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.MailDraftController;
import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.dto.SendMailRequest;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.MailDraft;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.BlockedContactRepository;
import com.btctech.mailapp.repository.ImportantEmailRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.MailDraftRepository;
import com.btctech.mailapp.repository.MailLabelMappingRepository;
import com.btctech.mailapp.repository.PendingEmailRepository;
import com.btctech.mailapp.repository.ProcessedEmailRepository;
import com.btctech.mailapp.repository.SenderReputationRepository;
import com.btctech.mailapp.repository.SnoozedEmailRepository;
import com.btctech.mailapp.repository.StarredEmailRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.UserSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MailSendAttachmentDeliveryTest {

    @TempDir
    Path tempDir;

    private FileStorageService fileStorageService;
    private MailDraftRepository draftRepository;
    private MailAccountRepository mailAccountRepository;
    private PendingEmailRepository pendingEmailRepository;
    private MailDraftService mailDraftService;

    @BeforeEach
    void setUp() {
        fileStorageService = new FileStorageService();
        ReflectionTestUtils.setField(fileStorageService, "uploadDir", tempDir.toString());

        draftRepository = mock(MailDraftRepository.class);
        mailAccountRepository = mock(MailAccountRepository.class);
        pendingEmailRepository = mock(PendingEmailRepository.class);

        mailDraftService = new MailDraftService(
                draftRepository,
                mailAccountRepository,
                mock(MailSendService.class),
                fileStorageService,
                mock(AttachmentSecurityService.class),
                mock(ImagePreviewService.class),
                mock(DraftCollaborationService.class),
                new ObjectMapper(),
                mock(SessionService.class)
        );
        ReflectionTestUtils.setField(mailDraftService, "pendingEmailRepository", pendingEmailRepository);
    }

    private MailReceiveService createRealMailReceiveService() {
        return new MailReceiveService(
                mock(StarredEmailRepository.class),
                mock(ImportantEmailRepository.class),
                mock(SmartImportanceService.class),
                mock(SnoozedEmailRepository.class),
                mock(MailLabelMappingRepository.class),
                mock(BlockedContactRepository.class),
                mock(ProcessedEmailRepository.class),
                mock(SpamClassifierService.class),
                mock(SenderReputationRepository.class),
                mock(ReadReceiptService.class)
        );
    }

    @Test
    void resolveAttachmentFileHandlesRelativeAndTimestampPrefixedDraftFiles() throws Exception {
        MockMultipartFile pdf = new MockMultipartFile(
                "file",
                "quarterly-report.pdf",
                "application/pdf",
                "%PDF-1.4\nTEST_DATA".getBytes(StandardCharsets.UTF_8)
        );
        String savedPath = fileStorageService.saveFile(42L, pdf);
        assertTrue(Files.isRegularFile(Path.of(savedPath)));

        File byDirect = fileStorageService.resolveAttachmentFile(savedPath, 42L, "quarterly-report.pdf");
        assertNotNull(byDirect);
        assertEquals(Path.of(savedPath).toAbsolutePath().normalize(), byDirect.toPath().toAbsolutePath().normalize());

        File byDraftAndName = fileStorageService.resolveAttachmentFile("", 42L, "quarterly-report.pdf");
        assertNotNull(byDraftAndName);
        assertTrue(byDraftAndName.getName().endsWith("quarterly-report.pdf"));
    }

    @Test
    void missingAttachmentThrowsBeforeSending() {
        MailSendService sendService = new MailSendService(
                mock(MailReceiveService.class),
                mock(StarredEmailRepository.class),
                mock(SmartImportanceService.class),
                mock(ReadReceiptService.class)
        );
        ReflectionTestUtils.setField(sendService, "fileStorageService", fileStorageService);

        SendMailRequest req = new SendMailRequest();
        req.setTo("receiver@bnxmail.com");
        req.setSubject("Re: Missing Attachment Check");
        req.setBody("<p>Body</p>");
        req.setIsHtml(true);
        req.setDraftId(99L);
        req.setAttachments(List.of(new AttachmentInfo("deleted.pdf", "uploads/drafts/99/deleted.pdf", 123L)));

        MailException ex = assertThrows(MailException.class, () ->
                sendService.sendMail("sender@bnxmail.com", null, req)
        );
        assertTrue(ex.getMessage().contains("Attachment file not found"));
    }

    @Test
    void rawMimeWireRoundtripPreservesAllTypesContentAndReceiveExtractionForReplyAndForward() throws Exception {
        Map<String, byte[]> fixtures = Map.of(
                "photo-preview.png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3},
                "Report (Final) v2.pdf", "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF".getBytes(StandardCharsets.UTF_8),
                "Proposal.docx", "PK\u0003\u0004MOCK_DOCX_BINARY_BYTES".getBytes(StandardCharsets.ISO_8859_1),
                "Budget.xlsx", "PK\u0003\u0004MOCK_XLSX_BINARY_BYTES".getBytes(StandardCharsets.ISO_8859_1),
                "Bundle.zip", "PK\u0003\u0004MOCK_ZIP_BINARY_BYTES".getBytes(StandardCharsets.ISO_8859_1)
        );

        List<AttachmentInfo> savedInfos = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : fixtures.entrySet()) {
            MockMultipartFile mf = new MockMultipartFile("file", entry.getKey(), null, entry.getValue());
            String path = fileStorageService.saveFile(55L, mf);
            savedInfos.add(new AttachmentInfo(entry.getKey(), path, entry.getValue().length));
        }

        MailAccount account = new MailAccount();
        account.setId(7L);
        account.setUserId(77L);
        account.setEmail("sender@bnxmail.com");

        MailDraft draft = new MailDraft();
        draft.setId(55L);
        draft.setMailAccountId(7L);
        draft.setAttachmentsJson(new ObjectMapper().writeValueAsString(savedInfos));

        when(mailAccountRepository.findByEmail("sender@bnxmail.com")).thenReturn(Optional.of(account));
        when(draftRepository.findById(55L)).thenReturn(Optional.of(draft));

        MailSendService sendService = new MailSendService(
                mock(MailReceiveService.class),
                mock(StarredEmailRepository.class),
                mock(SmartImportanceService.class),
                mock(ReadReceiptService.class)
        );
        ReflectionTestUtils.setField(sendService, "fileStorageService", fileStorageService);
        ReflectionTestUtils.setField(sendService, "mailDraftRepository", draftRepository);
        ReflectionTestUtils.setField(sendService, "mailAccountRepository", mailAccountRepository);
        ReflectionTestUtils.setField(sendService, "objectMapper", new ObjectMapper());

        // 1. Reply request (simulating draft fallback for missing filePath + threading headers)
        SendMailRequest replyReq = new SendMailRequest();
        replyReq.setTo("receiver@bnxmail.com");
        replyReq.setSubject("Re: Project Documents");
        replyReq.setBody("<p>Please find reply images and documents attached.</p>");
        replyReq.setIsHtml(true);
        replyReq.setDraftId(55L);
        replyReq.setInReplyTo("<orig-123@mail.bnxmail.com>");
        replyReq.setReferences("<root-1@mail.bnxmail.com> <orig-123@mail.bnxmail.com>");
        List<AttachmentInfo> strippedClientAttachments = new ArrayList<>();
        for (AttachmentInfo s : savedInfos) {
            strippedClientAttachments.add(new AttachmentInfo(s.getFileName(), "", s.getSize()));
        }
        replyReq.setAttachments(strippedClientAttachments);

        @SuppressWarnings("unchecked")
        List<AttachmentInfo> hydrated = (List<AttachmentInfo>) ReflectionTestUtils.invokeMethod(
                sendService, "resolveSendAttachments", "sender@bnxmail.com", replyReq
        );
        assertNotNull(hydrated);
        assertEquals(fixtures.size(), hydrated.size());
        for (AttachmentInfo info : hydrated) {
            assertNotNull(info.getFilePath());
            assertFalse(info.getFilePath().isBlank());
        }

        Session session = Session.getInstance(new Properties());
        MimeMessage outbound = sendService.buildOutboundMimeMessage(session, "sender@bnxmail.com", replyReq, hydrated);

        // Serialize to RFC-822 raw wire bytes & re-parse as MailReceiveService would read from Dovecot/Sent/INBOX
        ByteArrayOutputStream rawWire = new ByteArrayOutputStream();
        outbound.writeTo(rawWire);
        String rawMimeText = rawWire.toString(StandardCharsets.UTF_8);
        assertTrue(rawMimeText.contains("Content-Type: multipart/mixed;"));
        assertTrue(rawMimeText.contains("Content-Type: multipart/alternative;"));
        assertTrue(rawMimeText.contains("Content-Disposition: attachment;"));
        assertTrue(rawMimeText.contains("In-Reply-To: <orig-123@mail.bnxmail.com>"));
        assertTrue(rawMimeText.contains("References: <root-1@mail.bnxmail.com> <orig-123@mail.bnxmail.com>"));

        MimeMessage parsedFromImap = new MimeMessage(session, new ByteArrayInputStream(rawWire.toByteArray()));
        MailReceiveService receiveService = createRealMailReceiveService();

        Boolean hasAtt = ReflectionTestUtils.invokeMethod(receiveService, "hasAttachments", parsedFromImap);
        assertEquals(Boolean.TRUE, hasAtt);

        @SuppressWarnings("unchecked")
        List<String> extractedNames = (List<String>) ReflectionTestUtils.invokeMethod(
                receiveService, "extractAttachments", parsedFromImap
        );
        assertNotNull(extractedNames);
        assertEquals(fixtures.size(), extractedNames.size());

        // Verify byte-for-byte download extraction for EVERY single file type!
        for (Map.Entry<String, byte[]> entry : fixtures.entrySet()) {
            assertTrue(extractedNames.contains(entry.getKey()), "Missing extracted filename: " + entry.getKey());
            ByteArrayOutputStream dlOut = new ByteArrayOutputStream();
            Boolean found = ReflectionTestUtils.invokeMethod(
                    receiveService,
                    "findAndWriteAttachment",
                    (Multipart) parsedFromImap.getContent(),
                    entry.getKey(),
                    dlOut
            );
            assertEquals(Boolean.TRUE, found, "Failed to locate attachment for download: " + entry.getKey());
            assertArrayEquals(entry.getValue(), dlOut.toByteArray(), "Byte mismatch on " + entry.getKey());
        }
    }

    @Test
    void concurrentUploadsPreserveAllDraftAttachmentsAndDeleteDraftDefersWhilePending() throws Exception {
        MailAccount account = new MailAccount();
        account.setId(7L);
        account.setUserId(77L);
        account.setEmail("sender@bnxmail.com");

        MailDraft draft = new MailDraft();
        draft.setId(88L);
        draft.setMailAccountId(7L);
        draft.setAttachmentsJson("[]");

        when(draftRepository.findById(88L)).thenReturn(Optional.of(draft));
        when(draftRepository.save(any(MailDraft.class))).thenAnswer(inv -> inv.getArgument(0));

        MockMultipartFile f1 = new MockMultipartFile("file", "one.png", "image/png", "111".getBytes(StandardCharsets.UTF_8));
        MockMultipartFile f2 = new MockMultipartFile("file", "two.pdf", "application/pdf", "222".getBytes(StandardCharsets.UTF_8));

        Thread t1 = new Thread(() -> mailDraftService.addAttachment(88L, 7L, 77L, f1));
        Thread t2 = new Thread(() -> mailDraftService.addAttachment(88L, 7L, 77L, f2));
        t1.start();
        t2.start();
        t1.join(5000);
        t2.join(5000);

        List<AttachmentInfo> savedList = new ObjectMapper().readValue(
                draft.getAttachmentsJson(),
                new com.fasterxml.jackson.core.type.TypeReference<List<AttachmentInfo>>() {}
        );
        List<String> names = new ArrayList<>();
        for (AttachmentInfo info : savedList) names.add(info.getFileName());
        assertEquals(2, names.size());
        assertTrue(names.contains("one.png"));
        assertTrue(names.contains("two.pdf"));

        when(pendingEmailRepository.existsByDraftIdAndStatusIn(eq(88L), anyCollection())).thenReturn(true);
        mailDraftService.deleteDraft(88L, 7L);
        assertNotNull(fileStorageService.resolveAttachmentFile("", 88L, "one.png"));
        assertNotNull(fileStorageService.resolveAttachmentFile("", 88L, "two.pdf"));
    }

    @Test
    void draftControllerFallsBackToJwtAndMailAccountWhenJwtWasRefreshed() {
        UserSessionRepository sessionRepo = mock(UserSessionRepository.class);
        JwtUtil jwtUtil = mock(JwtUtil.class);
        MailboxService mailboxService = mock(MailboxService.class);
        MailAccountRepository accRepo = mock(MailAccountRepository.class);
        UserRepository userRepo = mock(UserRepository.class);

        String refreshedToken = "refreshed.jwt.token";
        when(sessionRepo.findByJwtToken(refreshedToken)).thenReturn(Optional.empty());
        when(jwtUtil.extractUserId(refreshedToken)).thenReturn(77L);
        when(jwtUtil.extractEmail(refreshedToken)).thenReturn("sender@bnxmail.com");
        when(mailboxService.resolveMailboxEmail("sender@bnxmail.com")).thenReturn("sender@bnxmail.com");

        MailAccount acc = new MailAccount();
        acc.setId(9L);
        acc.setUserId(77L);
        acc.setEmail("sender@bnxmail.com");
        acc.setActive(true);
        when(accRepo.findByEmail("sender@bnxmail.com")).thenReturn(Optional.of(acc));
        when(draftRepository.findByMailAccountIdOrderByUpdatedAtDesc(9L)).thenReturn(List.of());

        MailDraftController controller = new MailDraftController(mailDraftService, sessionRepo);
        ReflectionTestUtils.setField(controller, "jwtUtil", jwtUtil);
        ReflectionTestUtils.setField(controller, "mailboxService", mailboxService);
        ReflectionTestUtils.setField(controller, "mailAccountRepository", accRepo);
        ReflectionTestUtils.setField(controller, "userRepository", userRepo);

        var resp = controller.listDrafts("Bearer " + refreshedToken);
        assertEquals(200, resp.getStatusCode().value());
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().isSuccess());
    }
}
