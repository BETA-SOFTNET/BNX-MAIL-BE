package com.btctech.mailapp.service;

import com.btctech.mailapp.config.JwtUtil;
import com.btctech.mailapp.controller.MailDraftController;
import com.btctech.mailapp.controller.MediaController;
import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.MailDraft;
import com.btctech.mailapp.exception.GlobalExceptionHandler;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.MailDraftRepository;
import com.btctech.mailapp.repository.PendingEmailRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.UserSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DraftAttachmentUploadTest {

    @TempDir
    Path tempDir;

    private FileStorageService fileStorageService;
    private ImagePreviewService imagePreviewService;
    private AttachmentSecurityService securityService;
    private MailDraftRepository draftRepository;
    private MailAccountRepository accountRepository;
    private MailDraftService draftService;
    private MailDraftController draftController;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        fileStorageService = new FileStorageService();
        ReflectionTestUtils.setField(fileStorageService, "uploadDir", tempDir.toString());

        imagePreviewService = new ImagePreviewService();

        ClamAVService clamAVService = mock(ClamAVService.class);
        accountRepository = mock(MailAccountRepository.class);
        securityService = new AttachmentSecurityService(clamAVService, accountRepository);

        draftRepository = mock(MailDraftRepository.class);
        draftService = new MailDraftService(
                draftRepository,
                accountRepository,
                mock(MailSendService.class),
                fileStorageService,
                securityService,
                imagePreviewService,
                mock(DraftCollaborationService.class),
                new ObjectMapper(),
                mock(SessionService.class)
        );
        ReflectionTestUtils.setField(draftService, "pendingEmailRepository", mock(PendingEmailRepository.class));

        UserSessionRepository sessionRepo = mock(UserSessionRepository.class);
        JwtUtil jwtUtil = mock(JwtUtil.class);
        MailboxService mailboxService = mock(MailboxService.class);
        when(sessionRepo.findByJwtToken("test-token")).thenReturn(Optional.empty());
        when(jwtUtil.extractUserId("test-token")).thenReturn(11L);
        when(jwtUtil.extractEmail("test-token")).thenReturn("user@bnxmail.com");
        when(mailboxService.resolveMailboxEmail("user@bnxmail.com")).thenReturn("user@bnxmail.com");

        MailAccount account = new MailAccount();
        account.setId(5L);
        account.setUserId(11L);
        account.setEmail("user@bnxmail.com");
        account.setActive(true);
        account.setStorageUsed(0L);
        account.setStorageLimit(100L * 1024 * 1024);
        when(accountRepository.findByEmail("user@bnxmail.com")).thenReturn(Optional.of(account));
        when(accountRepository.findById(5L)).thenReturn(Optional.of(account));

        MailDraft draft = new MailDraft();
        draft.setId(324L);
        draft.setMailAccountId(5L);
        draft.setAttachmentsJson("[]");
        when(draftRepository.findById(324L)).thenReturn(Optional.of(draft));
        when(draftRepository.save(any(MailDraft.class))).thenAnswer(inv -> inv.getArgument(0));

        draftController = new MailDraftController(draftService, sessionRepo);
        ReflectionTestUtils.setField(draftController, "jwtUtil", jwtUtil);
        ReflectionTestUtils.setField(draftController, "mailboxService", mailboxService);
        ReflectionTestUtils.setField(draftController, "mailAccountRepository", accountRepository);
        ReflectionTestUtils.setField(draftController, "userRepository", mock(UserRepository.class));

        mockMvc = MockMvcBuilders.standaloneSetup(draftController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private byte[] createRealJpegBytes() throws Exception {
        BufferedImage img = new BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", out);
        return out.toByteArray();
    }

    @Test
    void multiMbVideoAndImageAndPdfUploadSucceedWithoutHttp500() throws Exception {
        // 1. Simulate Screen Recording MP4 (~2.15 MB)
        byte[] videoBytes = new byte[2_153_648];
        videoBytes[0] = 0x00;
        videoBytes[1] = 0x00;
        videoBytes[2] = 0x00;
        videoBytes[3] = 0x18;
        videoBytes[4] = 'f';
        videoBytes[5] = 't';
        videoBytes[6] = 'y';
        videoBytes[7] = 'p';
        MockMultipartFile mp4File = new MockMultipartFile(
                "file",
                "Screen Recording 2026-12-15 120436.mp4",
                "video/mp4",
                videoBytes
        );

        mockMvc.perform(multipart("/api/mail/drafts/324/attachments")
                        .file(mp4File)
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.fileName").value("Screen Recording 2026-12-15 120436.mp4"))
                .andExpect(jsonPath("$.data.size").value(2_153_648));

        // 2. Simulate JPEG (> 2.5 MB with realistic header + spaces)
        byte[] validJpegHeader = createRealJpegBytes();
        byte[] jpegBytes = new byte[2_671_882];
        System.arraycopy(validJpegHeader, 0, jpegBytes, 0, Math.min(validJpegHeader.length, jpegBytes.length));
        MockMultipartFile jpegFile = new MockMultipartFile(
                "file",
                "murugar wallpaper.jpeg",
                "image/jpeg",
                jpegBytes
        );

        mockMvc.perform(multipart("/api/mail/drafts/324/attachments")
                        .file(jpegFile)
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.fileName").value("murugar wallpaper.jpeg"))
                .andExpect(jsonPath("$.data.size").value(2_671_882));

        // 3. Simulate corrupt/non-decodable JPEG where Thumbnailator fails: original attachment MUST still succeed cleanly
        MockMultipartFile corruptJpeg = new MockMultipartFile(
                "file",
                "corrupt image.jpg",
                "image/jpeg",
                "NOT_A_VALID_JPEG_BINARY_STREAM".getBytes(StandardCharsets.UTF_8)
        );
        AttachmentInfo corruptInfo = draftService.addAttachment(324L, 5L, 11L, corruptJpeg);
        assertNotNull(corruptInfo);
        assertEquals("corrupt image.jpg", corruptInfo.getFileName());
        assertNull(corruptInfo.getThumbnailPath());
        assertTrue(Files.isRegularFile(Path.of(corruptInfo.getFilePath())));

        // 4. Simulate PNG thumbnail generation & MediaController serving
        BufferedImage pngImg = new BufferedImage(300, 300, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        ImageIO.write(pngImg, "png", pngOut);
        MockMultipartFile pngFile = new MockMultipartFile("file", "diagram preview.png", "image/png", pngOut.toByteArray());
        AttachmentInfo pngInfo = draftService.addAttachment(324L, 5L, 11L, pngFile);
        assertNotNull(pngInfo.getThumbnailPath());
        assertTrue(pngInfo.getThumbnailPath().endsWith(".jpg"));

        MediaController mediaController = new MediaController();
        ReflectionTestUtils.setField(mediaController, "uploadDir", tempDir.toString());
        String thumbLeaf = Path.of(pngInfo.getThumbnailPath()).getFileName().toString();
        assertEquals(200, mediaController.getThumbnail(324L, thumbLeaf).getStatusCode().value());
        assertEquals(400, mediaController.getThumbnail(324L, "..bad").getStatusCode().value());
    }

    @Test
    void expectedValidationErrorsReturn413And400InsteadOf500AndCleanupOrphans() throws Exception {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        var tooLargeResp = handler.handleMaxUploadSizeExceeded(new MaxUploadSizeExceededException(26_214_400L));
        assertEquals(413, tooLargeResp.getStatusCode().value());
        assertEquals("FILE_TOO_LARGE", tooLargeResp.getBody().getErrorCode());

        // Unsupported executable rejected with 400
        MockMultipartFile exeFile = new MockMultipartFile("file", "bad.exe", "application/octet-stream", new byte[]{1, 2, 3});
        mockMvc.perform(multipart("/api/mail/drafts/324/attachments")
                        .file(exeFile)
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));

        // Empty file rejected with 400
        MockMultipartFile emptyFile = new MockMultipartFile("file", "empty.mp4", "video/mp4", new byte[0]);
        mockMvc.perform(multipart("/api/mail/drafts/324/attachments")
                        .file(emptyFile)
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));

        // DB persistence failure rolls back/deletes stored attachment file cleanly (no orphan)
        when(draftRepository.save(any(MailDraft.class))).thenThrow(new RuntimeException("DB write failed"));
        MockMultipartFile pdfFile = new MockMultipartFile("file", "sample.pdf", MediaType.APPLICATION_PDF_VALUE, "%PDF-1.4\ntest".getBytes(StandardCharsets.UTF_8));
        assertThrows(MailException.class, () -> draftService.addAttachment(324L, 5L, 11L, pdfFile));
        Path draftFolder = tempDir.resolve("324");
        if (Files.isDirectory(draftFolder)) {
            try (var s = Files.list(draftFolder)) {
                List<Path> remaining = s.filter(Files::isRegularFile).toList();
                assertTrue(remaining.isEmpty(), "Orphaned files must be cleaned up when metadata persistence fails");
            }
        }
    }
}
