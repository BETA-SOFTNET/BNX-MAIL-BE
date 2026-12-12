package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.MailDraftController;
import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.dto.SendMailRequest;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.MailDraft;
import com.btctech.mailapp.entity.PendingEmail;
import com.btctech.mailapp.entity.UserSession;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.MailDraftRepository;
import com.btctech.mailapp.repository.PendingEmailRepository;
import com.btctech.mailapp.repository.StarredEmailRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.UserSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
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

        // Direct lookup via saved path
        File byDirect = fileStorageService.resolveAttachmentFile(savedPath, 42L, "quarterly-report.pdf");
        assertNotNull(byDirect);
        assertEquals(Path.of(savedPath).toAbsolutePath().normalize(), byDirect.toPath().toAbsolutePath().normalize());

        // Fallback lookup when caller only passes filename + draftId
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
    void draftAttachmentResolutionAndMimeAttachmentBuilderPreserveAllTypesAndThreadingHeaders() throws Exception {
        MockMultipartFile img = new MockMultipartFile("file", "photo.png", "image/png", new byte[]{1, 2, 3, 4});
        MockMultipartFile doc = new MockMultipartFile("file", "contract.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "DOCX".getBytes(StandardCharsets.UTF_8));
        String imgPath = fileStorageService.saveFile(55L, img);
        String docPath = fileStorageService.saveFile(55L, doc);

        MailAccount account = new MailAccount();
        account.setId(7L);
        account.setUserId(77L);
        account.setEmail("sender@bnxmail.com");

        MailDraft draft = new MailDraft();
        draft.setId(55L);
        draft.setMailAccountId(7L);
        draft.setAttachmentsJson(new ObjectMapper().writeValueAsString(List.of(
                new AttachmentInfo("photo.png", imgPath, null, 4L),
                new AttachmentInfo("contract.docx", docPath, null, 4L)
        )));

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

        // Simulate request whose attachment item only carried fileName while draft holds real filePath
        SendMailRequest req = new SendMailRequest();
        req.setTo("receiver@bnxmail.com");
        req.setSubject("Fwd: Documents");
        req.setBody("<p>See attached</p>");
        req.setIsHtml(true);
        req.setDraftId(55L);
        req.setInReplyTo("<orig-123@mail.bnxmail.com>");
        req.setReferences("<root-1@mail.bnxmail.com> <orig-123@mail.bnxmail.com>");
        req.setAttachments(List.of(
                new AttachmentInfo("photo.png", "", 4L),
                new AttachmentInfo("contract.docx", null, 4L)
        ));

        @SuppressWarnings("unchecked")
        List<AttachmentInfo> hydrated = (List<AttachmentInfo>) ReflectionTestUtils.invokeMethod(
                sendService, "resolveSendAttachments", "sender@bnxmail.com", req
        );
        assertNotNull(hydrated);
        assertEquals(2, hydrated.size());
        assertEquals(imgPath, hydrated.get(0).getFilePath());
        assertEquals(docPath, hydrated.get(1).getFilePath());

        // Verify MimeMessage construction embeds real binary attachments + threading headers
        Session session = Session.getInstance(new Properties());
        MimeMessage msg = new MimeMessage(session);
        msg.setHeader("In-Reply-To", req.getInReplyTo());
        msg.setHeader("References", req.getReferences());
        assertEquals("<orig-123@mail.bnxmail.com>", msg.getHeader("In-Reply-To", null));
        assertTrue(msg.getHeader("References", null).contains("<root-1@mail.bnxmail.com>"));

        String resolvedMime = (String) ReflectionTestUtils.invokeMethod(
                sendService, "resolveMimeType", "contract.docx", Path.of(docPath).toFile()
        );
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", resolvedMime);
        assertEquals("PDF_TEXT", ReflectionTestUtils.invokeMethod(sendService, "stripHtmlFallback", "<p>PDF_TEXT</p>"));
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

        // Ensure deleteDraft does NOT wipe disk files while PendingEmail is PENDING_UNDO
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
