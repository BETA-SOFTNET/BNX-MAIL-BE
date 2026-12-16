package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.MailDraftController;
import com.btctech.mailapp.controller.MailSendController;
import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.dto.DraftRequest;
import com.btctech.mailapp.dto.SendMailRequest;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.MailDraft;
import com.btctech.mailapp.entity.PendingEmail;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.entity.UserSession;
import com.btctech.mailapp.repository.BlockedContactRepository;
import com.btctech.mailapp.repository.ImportantEmailRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.MailDraftRepository;
import com.btctech.mailapp.repository.MailLabelMappingRepository;
import com.btctech.mailapp.repository.PendingEmailRepository;
import com.btctech.mailapp.repository.ProcessedEmailRepository;
import com.btctech.mailapp.repository.ScheduledEmailRepository;
import com.btctech.mailapp.repository.SenderReputationRepository;
import com.btctech.mailapp.repository.SnoozedEmailRepository;
import com.btctech.mailapp.repository.StarredEmailRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.UserSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:pendingtest;MODE=MySQL;DB_CLOSE_DELAY=-1"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PendingEmailJpaIntegrationTest {

    @TempDir
    Path tempDir;

    @Autowired
    private PendingEmailRepository pendingEmailRepository;

    @Autowired
    private MailDraftRepository mailDraftRepository;

    @Autowired
    private MailAccountRepository mailAccountRepository;

    private FileStorageService fileStorageService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        pendingEmailRepository.deleteAll();
        mailDraftRepository.deleteAll();
        mailAccountRepository.deleteAll();
        fileStorageService = new FileStorageService();
        ReflectionTestUtils.setField(fileStorageService, "uploadDir", tempDir.toString());
        objectMapper = new ObjectMapper();
    }

    @Test
    void queuedReplyWithJpegAttachmentDeliversOutsideCallerTransaction() throws Exception {
        MailAccount acc = new MailAccount();
        acc.setUserId(10L);
        acc.setDomainId(1L);
        acc.setEmailName("sender");
        acc.setEmail("sender@bnxmail.com");
        acc.setMaildirPath("/var/mail/sender");
        acc = mailAccountRepository.save(acc);

        MailDraft draft = new MailDraft();
        draft.setMailAccountId(acc.getId());
        draft.setTo("receiver@bnxmail.com");
        draft.setSubject("Re: Hello");
        draft.setBody("<p>hell</p>");
        draft.setIsHtml(true);
        draft = mailDraftRepository.save(draft);

        byte[] jpegBytes = new byte[88 * 1024];
        jpegBytes[0] = (byte) 0xFF;
        jpegBytes[1] = (byte) 0xD8;
        jpegBytes[2] = (byte) 0xFF;
        MockMultipartFile jpegFile = new MockMultipartFile("file", "DILLI photo-90kb.jpeg", "image/jpeg", jpegBytes);
        String savedPath = fileStorageService.saveFile(draft.getId(), jpegFile);

        AttachmentInfo attInfo = new AttachmentInfo("DILLI photo-90kb.jpeg", savedPath, "", jpegBytes.length);
        draft.setAttachmentsJson(objectMapper.writeValueAsString(List.of(attInfo)));
        draft = mailDraftRepository.save(draft);

        SessionService sessionService = mock(SessionService.class);
        when(sessionService.encrypt(anyString())).thenAnswer(inv -> "enc:" + inv.getArgument(0));
        when(sessionService.decrypt(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).substring(4));

        MailboxService mailboxService = mock(MailboxService.class);

        MailSendService realHelper = new MailSendService(
                mock(MailReceiveService.class),
                null,
                null,
                null
        );
        ReflectionTestUtils.setField(realHelper, "fileStorageService", fileStorageService);
        ReflectionTestUtils.setField(realHelper, "mailDraftRepository", mailDraftRepository);
        ReflectionTestUtils.setField(realHelper, "mailAccountRepository", mailAccountRepository);
        ReflectionTestUtils.setField(realHelper, "objectMapper", objectMapper);

        AtomicReference<MimeMessage> sentMimeRef = new AtomicReference<>();
        MailSendService sendService = mock(MailSendService.class);
        when(sendService.sendMail(eq("sender@bnxmail.com"), eq("secret"), any(SendMailRequest.class)))
                .thenAnswer(inv -> {
                    SendMailRequest req = inv.getArgument(2);
                    @SuppressWarnings("unchecked")
                    List<AttachmentInfo> hydrated = (List<AttachmentInfo>) ReflectionTestUtils.invokeMethod(
                            realHelper, "resolveSendAttachments", "sender@bnxmail.com", req
                    );
                    MimeMessage msg = realHelper.buildOutboundMimeMessage(
                            Session.getInstance(new Properties()), "sender@bnxmail.com", req, hydrated
                    );
                    sentMimeRef.set(msg);
                    return "sent-uid-999";
                });

        PendingEmailService pendingEmailService = new PendingEmailService(
                pendingEmailRepository,
                sendService,
                sessionService,
                mailboxService,
                objectMapper
        );
        ReflectionTestUtils.setField(pendingEmailService, "fileStorageService", fileStorageService);
        ReflectionTestUtils.setField(pendingEmailService, "mailDraftRepository", mailDraftRepository);

        SendMailRequest req = new SendMailRequest();
        req.setTo("receiver@bnxmail.com");
        req.setSubject("Re: Hello");
        req.setBody("<p>hell</p>");
        req.setIsHtml(true);
        req.setDraftId(draft.getId());
        req.setSendId("reply-jpeg-send-1");
        req.setInReplyTo("<orig-1@mail.bnxmail.com>");
        req.setReferences("<orig-1@mail.bnxmail.com>");
        req.setAttachments(List.of(attInfo));

        PendingEmail queued = pendingEmailService.queuePendingEmail(
                "sender@bnxmail.com", 10L, acc.getId(), "secret", req, 1
        );
        assertEquals("PENDING_UNDO", queued.getStatus());

        // Move undoDeadline into the past and deliver as background executor would (no ambient transaction)
        PendingEmail stored = pendingEmailRepository.findBySendId("reply-jpeg-send-1").orElseThrow();
        stored.setUndoDeadline(LocalDateTime.now().minusSeconds(1));
        pendingEmailRepository.save(stored);

        pendingEmailService.deliverPendingEmail("reply-jpeg-send-1");

        PendingEmail afterDelivery = pendingEmailRepository.findBySendId("reply-jpeg-send-1").orElseThrow();
        assertEquals("SENT", afterDelivery.getStatus(), "PendingEmail must transition to SENT cleanly outside caller tx");
        assertEquals("sent-uid-999", afterDelivery.getSentUid());
        assertNotNull(sentMimeRef.get(), "MimeMessage must be constructed with attachments");

        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        sentMimeRef.get().writeTo(raw);
        MimeMessage parsed = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(raw.toByteArray()));
        assertInstanceOf(Multipart.class, parsed.getContent());
        Multipart top = (Multipart) parsed.getContent();
        assertEquals(2, top.getCount(), "Expected body + 1 attachment in multipart/mixed");
        assertEquals("DILLI photo-90kb.jpeg", top.getBodyPart(1).getFileName());
    }

    @Test
    void fullControllerToMimeAndReceiveExtractionForReplyJpegAndForwardPdf() throws Exception {
        MailAccount acc = new MailAccount();
        acc.setUserId(20L);
        acc.setDomainId(1L);
        acc.setEmailName("dilli");
        acc.setEmail("dilli@bnxmail.com");
        acc.setMaildirPath("/var/mail/dilli");
        acc = mailAccountRepository.save(acc);

        User user = new User();
        user.setId(20L);
        user.setEmail("dilli@bnxmail.com");

        UserSession userSession = new UserSession();
        userSession.setId(500L);
        userSession.setJwtToken("jwt-token-20");
        userSession.setMailAccountId(acc.getId());
        userSession.setUserId(20L);

        UserSessionRepository sessionRepo = mock(UserSessionRepository.class);
        when(sessionRepo.findByJwtToken("jwt-token-20")).thenReturn(Optional.of(userSession));
        JwtUtil jwtUtil = mock(JwtUtil.class);
        when(jwtUtil.extractUserId("jwt-token-20")).thenReturn(20L);

        SessionService sessionService = mock(SessionService.class);
        when(sessionService.getPasswordFromSession("jwt-token-20")).thenReturn("imap-pass");
        when(sessionService.encrypt(anyString())).thenAnswer(inv -> "enc:" + inv.getArgument(0));
        when(sessionService.decrypt(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).substring(4));

        MailboxService mailboxService = mock(MailboxService.class);
        when(mailboxService.resolveMailboxEmail("dilli@bnxmail.com")).thenReturn("dilli@bnxmail.com");
        when(mailboxService.getMailAccountByEmail("dilli@bnxmail.com")).thenReturn(acc);

        UserService userService = mock(UserService.class);
        when(userService.getUserByEmailOrUsername("dilli@bnxmail.com")).thenReturn(user);

        MailDraftService draftService = new MailDraftService(
                mailDraftRepository,
                mailAccountRepository,
                mock(MailSendService.class),
                fileStorageService,
                mock(AttachmentSecurityService.class),
                mock(ImagePreviewService.class),
                mock(DraftCollaborationService.class),
                objectMapper,
                sessionService
        );
        ReflectionTestUtils.setField(draftService, "pendingEmailRepository", pendingEmailRepository);

        MailDraftController draftController = new MailDraftController(draftService, sessionRepo);
        ReflectionTestUtils.setField(draftController, "jwtUtil", jwtUtil);
        ReflectionTestUtils.setField(draftController, "mailboxService", mailboxService);
        ReflectionTestUtils.setField(draftController, "mailAccountRepository", mailAccountRepository);

        // 1. Create inline Reply draft + upload 88KB JPEG
        DraftRequest replyDraftReq = new DraftRequest();
        replyDraftReq.setTo("receiver@bnxmail.com");
        replyDraftReq.setSubject("Re: Test");
        replyDraftReq.setBody("<p>hell</p>");
        replyDraftReq.setIsHtml(true);
        MailDraft replyDraft = draftController.saveDraft("Bearer jwt-token-20", replyDraftReq).getBody().getData();

        byte[] jpegBytes = new byte[88 * 1024];
        jpegBytes[0] = (byte) 0xFF;
        jpegBytes[1] = (byte) 0xD8;
        jpegBytes[2] = (byte) 0xFF;
        MockMultipartFile jpegUpload = new MockMultipartFile("file", "DILLI photo-90kb.jpeg", "image/jpeg", jpegBytes);
        AttachmentInfo uploadedJpeg = draftController
                .uploadAttachment("Bearer jwt-token-20", replyDraft.getId(), jpegUpload)
                .getBody().getData();
        assertNotNull(uploadedJpeg.getFilePath());

        // Simulate FE createDbDraft sync right before send
        DraftRequest syncReq = new DraftRequest();
        syncReq.setId(replyDraft.getId());
        syncReq.setTo("receiver@bnxmail.com");
        syncReq.setSubject("Re: Test");
        syncReq.setBody("<p>hell</p>");
        syncReq.setIsHtml(true);
        MailDraft syncedDraft = draftController.saveDraft("Bearer jwt-token-20", syncReq).getBody().getData();
        assertNotNull(syncedDraft.getAttachmentsJson(), "Draft sync must preserve attachmentsJson");

        MailReceiveService realReceiveService = new MailReceiveService(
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

        MailSendService mimeHelper = new MailSendService(realReceiveService, null, null, null);
        ReflectionTestUtils.setField(mimeHelper, "fileStorageService", fileStorageService);
        ReflectionTestUtils.setField(mimeHelper, "mailDraftRepository", mailDraftRepository);
        ReflectionTestUtils.setField(mimeHelper, "mailAccountRepository", mailAccountRepository);
        ReflectionTestUtils.setField(mimeHelper, "objectMapper", objectMapper);

        AtomicReference<MimeMessage> capturedMime = new AtomicReference<>();
        MailSendService sendService = mock(MailSendService.class);
        when(sendService.sendMail(eq("dilli@bnxmail.com"), eq("imap-pass"), any(SendMailRequest.class)))
                .thenAnswer(inv -> {
                    SendMailRequest r = inv.getArgument(2);
                    @SuppressWarnings("unchecked")
                    List<AttachmentInfo> hydrated = (List<AttachmentInfo>) ReflectionTestUtils.invokeMethod(
                            mimeHelper, "resolveSendAttachments", "dilli@bnxmail.com", r
                    );
                    MimeMessage msg = mimeHelper.buildOutboundMimeMessage(
                            Session.getInstance(new Properties()), "dilli@bnxmail.com", r, hydrated
                    );
                    capturedMime.set(msg);
                    return "uid-sent-200";
                });

        PendingEmailService pendingEmailService = new PendingEmailService(
                pendingEmailRepository, sendService, sessionService, mailboxService, objectMapper
        );
        ReflectionTestUtils.setField(pendingEmailService, "fileStorageService", fileStorageService);
        ReflectionTestUtils.setField(pendingEmailService, "mailDraftRepository", mailDraftRepository);

        MailSendController sendController = new MailSendController(
                sendService, sessionService, mailboxService, userService,
                mock(ScheduledEmailRepository.class), objectMapper, pendingEmailService, mock(ReadReceiptService.class)
        );

        Authentication auth = new UsernamePasswordAuthenticationToken("dilli@bnxmail.com", null, List.of());

        // 2. Reply via Undo Send path (undoDelay = 5)
        SendMailRequest replySendReq = new SendMailRequest();
        replySendReq.setTo("receiver@bnxmail.com");
        replySendReq.setSubject("Re: Test");
        replySendReq.setBody("<p>hell</p>");
        replySendReq.setIsHtml(true);
        replySendReq.setDraftId(replyDraft.getId());
        replySendReq.setSendId("ctrl-reply-1");
        replySendReq.setUndoDelay(5);
        replySendReq.setInReplyTo("<orig@mail.bnxmail.com>");
        replySendReq.setReferences("<orig@mail.bnxmail.com>");
        replySendReq.setAttachments(List.of(uploadedJpeg));

        Map<String, Object> sendRespData = sendController.sendMail(replySendReq, "Bearer jwt-token-20", auth).getBody().getData();
        @SuppressWarnings("unchecked")
        List<AttachmentInfo> queuedAtts = (List<AttachmentInfo>) sendRespData.get("attachments");
        assertNotNull(queuedAtts);
        assertEquals(1, queuedAtts.size());

        PendingEmail stored = pendingEmailRepository.findBySendId("ctrl-reply-1").orElseThrow();
        stored.setUndoDeadline(LocalDateTime.now().minusSeconds(1));
        pendingEmailRepository.save(stored);
        pendingEmailService.deliverPendingEmail("ctrl-reply-1");

        ByteArrayOutputStream replyRaw = new ByteArrayOutputStream();
        capturedMime.get().writeTo(replyRaw);
        MimeMessage replyImapMsg = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(replyRaw.toByteArray()));
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(realReceiveService, "hasAttachments", replyImapMsg));
        @SuppressWarnings("unchecked")
        List<String> extractedReplyAtts = (List<String>) ReflectionTestUtils.invokeMethod(realReceiveService, "extractAttachments", replyImapMsg);
        assertEquals(List.of("DILLI photo-90kb.jpeg"), extractedReplyAtts);

        ByteArrayOutputStream dlJpeg = new ByteArrayOutputStream();
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(
                realReceiveService, "findAndWriteAttachment", (Multipart) replyImapMsg.getContent(), "DILLI photo-90kb.jpeg", dlJpeg
        ));
        assertArrayEquals(jpegBytes, dlJpeg.toByteArray());

        // 3. Forward via Immediate Send path (undoDelay = 0) with PDF attachment
        byte[] pdfBytes = "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile pdfUpload = new MockMultipartFile("file", "Contract-Review.pdf", "application/pdf", pdfBytes);
        AttachmentInfo uploadedPdf = draftController
                .uploadAttachment("Bearer jwt-token-20", replyDraft.getId(), pdfUpload)
                .getBody().getData();

        SendMailRequest fwdSendReq = new SendMailRequest();
        fwdSendReq.setTo("colleague@bnxmail.com");
        fwdSendReq.setSubject("Fwd: Test");
        fwdSendReq.setBody("<p>See attached</p>");
        fwdSendReq.setIsHtml(true);
        fwdSendReq.setDraftId(replyDraft.getId());
        fwdSendReq.setSendId("ctrl-fwd-2");
        fwdSendReq.setUndoDelay(0);
        fwdSendReq.setAttachments(List.of(uploadedPdf));

        Map<String, Object> fwdRespData = sendController.sendMail(fwdSendReq, "Bearer jwt-token-20", auth).getBody().getData();
        assertEquals("uid-sent-200", fwdRespData.get("uid"));

        ByteArrayOutputStream fwdRaw = new ByteArrayOutputStream();
        capturedMime.get().writeTo(fwdRaw);
        MimeMessage fwdImapMsg = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(fwdRaw.toByteArray()));
        @SuppressWarnings("unchecked")
        List<String> extractedFwdAtts = (List<String>) ReflectionTestUtils.invokeMethod(realReceiveService, "extractAttachments", fwdImapMsg);
        assertEquals(List.of("Contract-Review.pdf"), extractedFwdAtts);
    }

    @Test
    void backendGeneratedPendingIdSupportsViewBeforeAndAfterDeliveryAndAtomicUndo() throws Exception {
        MailAccount acc = new MailAccount();
        acc.setUserId(30L);
        acc.setDomainId(1L);
        acc.setEmailName("alice");
        acc.setEmail("alice@bnxmail.com");
        acc.setMaildirPath("/var/mail/alice");
        acc = mailAccountRepository.save(acc);

        User user = new User();
        user.setId(30L);
        user.setEmail("alice@bnxmail.com");

        SessionService sessionService = mock(SessionService.class);
        when(sessionService.getPasswordFromSession("jwt-30")).thenReturn("pass-30");
        when(sessionService.encrypt(anyString())).thenAnswer(inv -> "enc:" + inv.getArgument(0));
        when(sessionService.decrypt(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).substring(4));

        MailboxService mailboxService = mock(MailboxService.class);
        when(mailboxService.resolveMailboxEmail("alice@bnxmail.com")).thenReturn("alice@bnxmail.com");
        when(mailboxService.getMailAccountByEmail("alice@bnxmail.com")).thenReturn(acc);

        UserService userService = mock(UserService.class);
        when(userService.getUserByEmailOrUsername("alice@bnxmail.com")).thenReturn(user);

        MailSendService sendService = mock(MailSendService.class);
        when(sendService.sendMail(eq("alice@bnxmail.com"), eq("pass-30"), any(SendMailRequest.class)))
                .thenReturn("sent-imap-uid-888");

        PendingEmailService pendingEmailService = new PendingEmailService(
                pendingEmailRepository, sendService, sessionService, mailboxService, objectMapper
        );

        MailSendController controller = new MailSendController(
                sendService, sessionService, mailboxService, userService,
                mock(ScheduledEmailRepository.class), objectMapper, pendingEmailService, mock(ReadReceiptService.class)
        );

        Authentication auth = new UsernamePasswordAuthenticationToken("alice@bnxmail.com", null, List.of());

        // 1. Send WITHOUT client-supplied sendId -> backend generates authoritative pendingId/sendId
        SendMailRequest req1 = new SendMailRequest();
        req1.setTo("bob@bnxmail.com");
        req1.setSubject("First Pending");
        req1.setBody("<p>Body 1</p>");
        req1.setIsHtml(true);
        req1.setUndoDelay(5);
        req1.setReplyMode("compose");

        var sendResp1 = controller.sendMail(req1, "Bearer jwt-30", auth);
        assertEquals(200, sendResp1.getStatusCode().value());
        Map<String, Object> d1 = sendResp1.getBody().getData();
        String backendPendingId1 = (String) d1.get("pendingId");
        assertNotNull(backendPendingId1);
        assertEquals(backendPendingId1, d1.get("sendId"));
        assertEquals("PENDING_UNDO", d1.get("status"));
        assertEquals(Boolean.TRUE, d1.get("queued"));

        // 2. View message BEFORE delivery returns 200 without triggering sendMail
        var viewBeforeResp = controller.getPendingEmail(backendPendingId1, auth);
        assertEquals(200, viewBeforeResp.getStatusCode().value());
        assertEquals("PENDING_UNDO", viewBeforeResp.getBody().getData().get("status"));
        verify(sendService, never()).sendMail(any(), any(), any());

        // 3. Undo within 5s window succeeds and restores email fields
        var undoResp1 = controller.undoSend(backendPendingId1, auth);
        assertEquals(200, undoResp1.getStatusCode().value());
        assertEquals("CANCELLED", undoResp1.getBody().getData().get("status"));
        assertEquals("First Pending", undoResp1.getBody().getData().get("subject"));
        verify(sendService, never()).sendMail(any(), any(), any());

        // 4. Send a second email -> independent backend ID, then let it deliver
        SendMailRequest req2 = new SendMailRequest();
        req2.setTo("carol@bnxmail.com");
        req2.setSubject("Second Pending");
        req2.setBody("<p>Body 2</p>");
        req2.setIsHtml(true);
        req2.setUndoDelay(5);

        Map<String, Object> d2 = controller.sendMail(req2, "Bearer jwt-30", auth).getBody().getData();
        String backendPendingId2 = (String) d2.get("pendingId");
        assertNotNull(backendPendingId2);
        assertNotEquals(backendPendingId1, backendPendingId2);

        PendingEmail stored2 = pendingEmailRepository.findBySendId(backendPendingId2).orElseThrow();
        stored2.setUndoDeadline(LocalDateTime.now().minusSeconds(1));
        pendingEmailRepository.save(stored2);
        pendingEmailService.deliverPendingEmail(backendPendingId2);

        // 5. View message AFTER delivery returns 200 (never 404) with SENT + sentUid, and lookup by sentUid also works
        var viewAfterByPending = controller.getPendingEmail(backendPendingId2, auth);
        assertEquals(200, viewAfterByPending.getStatusCode().value());
        assertEquals("SENT", viewAfterByPending.getBody().getData().get("status"));
        assertEquals("sent-imap-uid-888", viewAfterByPending.getBody().getData().get("sentUid"));

        var viewAfterBySentUid = controller.getPendingEmail("sent-imap-uid-888", auth);
        assertEquals(200, viewAfterBySentUid.getStatusCode().value());
        assertEquals(backendPendingId2, viewAfterBySentUid.getBody().getData().get("pendingId"));

        // 6. Undo after delivery returns 409 Conflict; nonexistent ID returns 404
        var undoAfterDelivery = controller.undoSend(backendPendingId2, auth);
        assertEquals(409, undoAfterDelivery.getStatusCode().value());

        var undoMissing = controller.undoSend("non-existent-pending-id", auth);
        assertEquals(404, undoMissing.getStatusCode().value());
    }
}
