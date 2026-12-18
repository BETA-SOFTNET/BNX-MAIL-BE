package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.BulkMailRequest;
import com.btctech.mailapp.dto.SendMailRequest;
import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.MailDraft;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.entity.StarredEmail;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.MailDraftRepository;
import com.btctech.mailapp.repository.StarredEmailRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.activation.DataHandler;
import jakarta.activation.FileDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import jakarta.mail.*;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimeUtility;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class MailSendService {
    
    private final MailReceiveService mailReceiveService;
    private final StarredEmailRepository starredEmailRepository;
    private final SmartImportanceService smartImportanceService;
    private final ReadReceiptService readReceiptService;

    @Autowired(required = false)
    private FileStorageService fileStorageService;

    @Autowired(required = false)
    private MailDraftRepository mailDraftRepository;

    @Autowired(required = false)
    private MailAccountRepository mailAccountRepository;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    private static final Map<String, String> EXTENSION_MIME_MAP = Map.ofEntries(
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"),
            Map.entry("webp", "image/webp"),
            Map.entry("svg", "image/svg+xml"),
            Map.entry("bmp", "image/bmp"),
            Map.entry("pdf", "application/pdf"),
            Map.entry("doc", "application/msword"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("zip", "application/zip"),
            Map.entry("rar", "application/vnd.rar"),
            Map.entry("7z", "application/x-7z-compressed"),
            Map.entry("txt", "text/plain"),
            Map.entry("csv", "text/csv"),
            Map.entry("json", "application/json"),
            Map.entry("mp4", "video/mp4"),
            Map.entry("m4v", "video/mp4"),
            Map.entry("mov", "video/quicktime"),
            Map.entry("avi", "video/x-msvideo"),
            Map.entry("webm", "video/webm"),
            Map.entry("mkv", "video/x-matroska"),
            Map.entry("3gp", "video/3gpp"),
            Map.entry("wmv", "video/x-ms-wmv"),
            Map.entry("flv", "video/x-flv"),
            Map.entry("ogv", "video/ogg"),
            Map.entry("mp3", "audio/mpeg"),
            Map.entry("wav", "audio/wav"),
            Map.entry("ogg", "audio/ogg"),
            Map.entry("m4a", "audio/mp4")
    );

    @Value("${mail.smtp.host:localhost}")
    private String smtpHost = "localhost";

    @Value("${mail.smtp.port:25}")
    private int smtpPort = 25;

    @Value("${mail.imap.host:localhost}")
    private String imapHost = "localhost";

    @Value("${mail.imap.port:143}")
    private int imapPort = 143;


    public String sendMail(String fromEmail, String password, SendMailRequest request) {
        
        log.info("Attempting to send email from {} to {}", fromEmail, request.getTo());
        
        String draftUid = (request.getDraftUid() != null && !request.getDraftUid().isEmpty())
                ? request.getDraftUid()
                : (request.getUid() != null && !request.getUid().isEmpty() ? request.getUid() : null);
        boolean isStarred = Boolean.TRUE.equals(request.getIsStarred()) || Boolean.TRUE.equals(request.getStarred());

        // If not explicitly passed, inspect local starred database mapping for the draft UID
        if (!isStarred && draftUid != null && starredEmailRepository != null) {
            List<StarredEmail> draftStars = starredEmailRepository.findByUserEmailAndUid(fromEmail, draftUid);
            if (!draftStars.isEmpty()) {
                isStarred = true;
            }
        }
        
        try {
            validateOutboundRecipients(request);

            String primaryHost = (smtpHost != null && !smtpHost.trim().isEmpty()) ? smtpHost.trim() : "localhost";
            log.debug("SMTP Config: host={}, port={}", primaryHost, smtpPort);

            Session session = createSmtpSession(primaryHost);
            List<AttachmentInfo> resolvedAttachments = resolveSendAttachments(fromEmail, request);
            MimeMessage message = buildOutboundMimeMessage(session, fromEmail, request, resolvedAttachments);

            log.info("Sending email to SMTP server (attachments={})...", resolvedAttachments.size());
            String messageId = message.getHeader("Message-ID", null);

            log.info("Message-ID generated: {}", messageId);
            dispatchWithLocalIpv4Fallback(session, primaryHost, message);
            
            try {
                smartImportanceService.recordEmailSentOrReplied(fromEmail, request.getTo(), request.getSubject());
                if (request.getCc() != null && !request.getCc().trim().isEmpty()) {
                    smartImportanceService.recordEmailSentOrReplied(fromEmail, request.getCc(), request.getSubject());
                }
            } catch (Exception actEx) {
                log.debug("Could not record sent/reply activity: {}", actEx.getMessage());
            }

            log.info("✓ Email sent successfully from {} to {}", fromEmail, request.getTo());
            
            String sentUid = null;
            if (password != null && !password.isEmpty()) {
                sentUid = saveCopyToSent(fromEmail, password, message, isStarred, draftUid, messageId);
            } else {
                log.info("Skipping Sent folder IMAP archival (no password provided / public send)");
            }

            if (request.getReadReceiptId() != null && readReceiptService != null) {
                try {
                    readReceiptService.associateSentDetails(request.getReadReceiptId(), messageId, sentUid);
                } catch (Exception ex) {
                    log.warn("Could not associate read receipt sent details: {}", ex.getMessage());
                }
            }

            return sentUid;
            
        } catch (MailException e) {
            throw e;
        } catch (MessagingException e) {
            log.error("Failed to send email from {} to {}: {}", fromEmail, request.getTo(), e.getMessage());
            throw new MailException("Failed to send email: " + e.getMessage());
        } catch (Exception e) {
            log.error("Unexpected error sending email: {}", e.getMessage());
            throw new MailException("Unexpected error: " + e.getMessage());
        }
    }


    @Async
    public void sendBulkMail(String fromEmail, String password, BulkMailRequest request) {
        log.info("Starting asynchronous bulk email send from {} to {} recipients", fromEmail, request.getRecipients().size());
        
        if (password == null || password.isEmpty()) {
            log.error("Bulk send failed: Password not found in session for {}", fromEmail);
            return;
        }

        try {
            String primaryHost = (smtpHost != null && !smtpHost.trim().isEmpty()) ? smtpHost.trim() : "localhost";
            Session session = createSmtpSession(primaryHost);

            for (String recipient : request.getRecipients()) {
                try {
                    MimeMessage message = new MimeMessage(session);
                    message.setFrom(new InternetAddress(fromEmail));
                    message.setRecipients(Message.RecipientType.TO, parseRecipientAddresses(recipient, true));
                    message.setSubject(request.getSubject() != null ? request.getSubject() : "", "UTF-8");

                    if (request.getIsHtml() != null && request.getIsHtml()) {
                        message.setContent(request.getBody() != null ? request.getBody() : "", "text/html; charset=utf-8");
                    } else {
                        message.setText(request.getBody() != null ? request.getBody() : "", "utf-8");
                    }

                    message.saveChanges();
                    String messageId = "<" + UUID.randomUUID() + "@mail.bnxmail.com>";
                    message.setHeader("Message-ID", messageId);

                    log.info(
                        "Message-ID generated: {}",
                        message.getHeader("Message-ID", null)
                    );
                    dispatchWithLocalIpv4Fallback(session, primaryHost, message);
                    log.info("✓ Bulk item sent to {}", recipient);

                
                    Thread.sleep(500);
                } catch (Exception e) {
                    log.error("Failed to send bulk email to {}: {}", recipient, e.getMessage());
                }
            }
            log.info("✓ Finished bulk email send process for {}", fromEmail);
        } catch (Exception e) {
            log.error("Critical error in bulk send for {}: {}", fromEmail, e.getMessage());
        }
    }

    public void validateOutboundRecipients(SendMailRequest request) {
        if (request == null) {
            throw new MailException("Mail request cannot be null");
        }
        InternetAddress[] toAddresses = parseRecipientAddresses(request.getTo(), false);
        InternetAddress[] ccAddresses = parseRecipientAddresses(request.getCc(), false);
        InternetAddress[] bccAddresses = parseRecipientAddresses(request.getBcc(), false);

        if (toAddresses.length == 0 && ccAddresses.length == 0 && bccAddresses.length == 0) {
            throw new MailException("At least one valid recipient email address is required");
        }
    }

    InternetAddress[] parseRecipientAddresses(String rawRecipients, boolean required) {
        if (rawRecipients == null || rawRecipients.trim().isEmpty()) {
            if (required) {
                throw new MailException("Recipient email address is required");
            }
            return new InternetAddress[0];
        }
        try {
            InternetAddress[] parsed = InternetAddress.parse(rawRecipients, false);
            List<InternetAddress> valid = new ArrayList<>();
            for (InternetAddress candidate : parsed) {
                if (candidate == null || candidate.getAddress() == null) {
                    continue;
                }
                String trimmed = candidate.getAddress().trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                candidate.setAddress(trimmed);
                candidate.validate();
                valid.add(candidate);
            }
            if (required && valid.isEmpty()) {
                throw new MailException("At least one valid recipient email address is required");
            }
            return valid.toArray(new InternetAddress[0]);
        } catch (AddressException e) {
            throw new MailException("Invalid recipient email address: " + e.getMessage());
        }
    }

    Session createSmtpSession(String host) {
        Properties props = new Properties();
        props.put("mail.smtp.host", host);
        props.put("mail.smtp.localhost", "mail.bnxmail.com");
        props.put("mail.smtp.port", String.valueOf(smtpPort));
        props.put("mail.smtp.auth", "false");
        props.put("mail.smtp.starttls.enable", "false");
        props.put("mail.smtp.ssl.trust", "*");
        props.put("mail.smtp.timeout", "10000");
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.writetimeout", "10000");
        return Session.getInstance(props);
    }

    void dispatchWithLocalIpv4Fallback(Session primarySession, String primaryHost, MimeMessage message) throws MessagingException {
        try {
            sendViaTransport(primarySession, message);
        } catch (MessagingException primaryEx) {
            if (!"localhost".equalsIgnoreCase(primaryHost) || !isLocalhostConnectFailure(primaryEx)) {
                throw primaryEx;
            }
            log.warn("SMTP connection to localhost:{} failed ({}); retrying with 127.0.0.1", smtpPort, primaryEx.getMessage());
            Session fallbackSession = createSmtpSession("127.0.0.1");
            sendViaTransport(fallbackSession, message);
        }
    }

    void sendViaTransport(Session session, MimeMessage message) throws MessagingException {
        Transport transport = session.getTransport("smtp");
        sendUsingTransport(transport, message);
    }

    void sendUsingTransport(Transport transport, MimeMessage message) throws MessagingException {
        Address[] recipients = message.getAllRecipients();
        if (recipients == null || recipients.length == 0) {
            throw new MailException("No valid recipients specified for outbound message");
        }
        try {
            transport.connect();
            transport.sendMessage(message, recipients);
        } finally {
            try {
                transport.close();
            } catch (MessagingException closeEx) {
                log.debug("Failed to close SMTP transport cleanly: {}", closeEx.getMessage());
            }
        }
    }

    private boolean isLocalhostConnectFailure(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof ConnectException || cursor instanceof UnknownHostException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    MimeMessage buildOutboundMimeMessage(
            Session session,
            String fromEmail,
            SendMailRequest request,
            List<AttachmentInfo> resolvedAttachments) throws Exception {
        MimeMessage message = new MimeMessage(session);

        InternetAddress fromAddress;
        if (request.getFromName() != null && !request.getFromName().isEmpty()) {
            fromAddress = new InternetAddress(fromEmail, request.getFromName(), "UTF-8");
        } else {
            fromAddress = new InternetAddress(fromEmail);
        }
        message.setFrom(fromAddress);

        InternetAddress[] toAddresses = parseRecipientAddresses(request.getTo(), false);
        if (toAddresses.length > 0) {
            message.setRecipients(Message.RecipientType.TO, toAddresses);
        }

        InternetAddress[] ccAddresses = parseRecipientAddresses(request.getCc(), false);
        if (ccAddresses.length > 0) {
            message.setRecipients(Message.RecipientType.CC, ccAddresses);
        }

        InternetAddress[] bccAddresses = parseRecipientAddresses(request.getBcc(), false);
        if (bccAddresses.length > 0) {
            message.setRecipients(Message.RecipientType.BCC, bccAddresses);
        }

        if (toAddresses.length == 0 && ccAddresses.length == 0 && bccAddresses.length == 0) {
            throw new MailException("At least one valid recipient email address is required");
        }

        message.setSubject(request.getSubject() != null ? request.getSubject() : "", "UTF-8");

        if (request.getInReplyTo() != null && !request.getInReplyTo().trim().isEmpty()) {
            message.setHeader("In-Reply-To", request.getInReplyTo().trim());
        }
        if (request.getReferences() != null && !request.getReferences().trim().isEmpty()) {
            message.setHeader("References", request.getReferences().trim());
        }

        if (Boolean.TRUE.equals(request.getRequestReadReceipt())) {
            message.setHeader("Disposition-Notification-To", fromEmail);
            message.setHeader("Return-Receipt-To", fromEmail);
            if (request.getReadReceiptId() != null && !request.getReadReceiptId().trim().isEmpty()) {
                message.setHeader("X-BNX-Read-Receipt-Id", request.getReadReceiptId().trim());
            }
            log.info("Appended read receipt headers to email (receiptId={})", request.getReadReceiptId());
        }

        String bodyContent = request.getBody() != null ? request.getBody() : "";
        boolean isHtml = Boolean.TRUE.equals(request.getIsHtml());

        if (resolvedAttachments != null && !resolvedAttachments.isEmpty()) {
            Multipart multipart = new MimeMultipart("mixed");

            MimeBodyPart bodyContainer = new MimeBodyPart();
            if (isHtml) {
                MimeMultipart alternative = new MimeMultipart("alternative");
                MimeBodyPart textPart = new MimeBodyPart();
                textPart.setText(stripHtmlFallback(bodyContent), "utf-8");
                MimeBodyPart htmlPart = new MimeBodyPart();
                htmlPart.setContent(bodyContent, "text/html; charset=utf-8");
                alternative.addBodyPart(textPart);
                alternative.addBodyPart(htmlPart);
                bodyContainer.setContent(alternative);
            } else {
                bodyContainer.setText(bodyContent, "utf-8");
            }
            multipart.addBodyPart(bodyContainer);

            for (AttachmentInfo attachment : resolvedAttachments) {
                if (attachment == null) continue;
                String safeName = (attachment.getFileName() != null && !attachment.getFileName().trim().isEmpty())
                        ? attachment.getFileName().trim()
                        : (attachment.getFilePath() != null ? new File(attachment.getFilePath()).getName() : "attachment");
                File f = resolveAttachmentFileOrThrow(attachment, request.getDraftId(), safeName);
                String resolvedMime = resolveMimeType(safeName, f);

                MimeBodyPart attachPart = new MimeBodyPart();
                FileDataSource dataSource = new FileDataSource(f) {
                    @Override
                    public String getContentType() {
                        return resolvedMime;
                    }
                };
                attachPart.setDataHandler(new DataHandler(dataSource));
                attachPart.setFileName(MimeUtility.encodeText(safeName, "UTF-8", null));
                attachPart.setDisposition(Part.ATTACHMENT);
                multipart.addBodyPart(attachPart);
            }

            message.setContent(multipart);
        } else {
            if (isHtml) {
                MimeMultipart alternative = new MimeMultipart("alternative");

                MimeBodyPart textPart = new MimeBodyPart();
                textPart.setText(stripHtmlFallback(bodyContent), "utf-8");

                MimeBodyPart htmlPart = new MimeBodyPart();
                htmlPart.setContent(bodyContent, "text/html; charset=utf-8");

                alternative.addBodyPart(textPart);
                alternative.addBodyPart(htmlPart);

                message.setContent(alternative);
            } else {
                message.setText(bodyContent, "utf-8");
            }
        }

        message.setSentDate(new java.util.Date());
        message.saveChanges();
        String messageId = "<" + UUID.randomUUID() + "@mail.bnxmail.com>";
        message.setHeader("Message-ID", messageId);
        return message;
    }

    private List<AttachmentInfo> resolveSendAttachments(String fromEmail, SendMailRequest request) {
        List<AttachmentInfo> draftItems = new ArrayList<>();
        Long draftId = request.getDraftId();
        if (draftId != null && mailDraftRepository != null) {
            try {
                MailDraft draft = mailDraftRepository.findById(draftId).orElse(null);
                if (draft != null && draft.getAttachmentsJson() != null && !draft.getAttachmentsJson().trim().isEmpty()) {
                    boolean ownerAllowed = true;
                    if (mailAccountRepository != null && fromEmail != null && !fromEmail.trim().isEmpty()) {
                        MailAccount senderAccount = mailAccountRepository.findByEmail(fromEmail.trim().toLowerCase(Locale.ROOT))
                                .orElseGet(() -> {
                                    List<MailAccount> list = mailAccountRepository.findAllByEmailIgnoreCase(fromEmail.trim());
                                    return (list != null && !list.isEmpty()) ? list.get(0) : null;
                                });
                        ownerAllowed = senderAccount != null && Objects.equals(draft.getMailAccountId(), senderAccount.getId());
                    }
                    if (ownerAllowed) {
                        ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
                        List<AttachmentInfo> parsed = mapper.readValue(
                                draft.getAttachmentsJson(),
                                new TypeReference<List<AttachmentInfo>>() {}
                        );
                        if (parsed != null) {
                            draftItems.addAll(parsed);
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("Could not inspect draft {} attachments fallback: {}", draftId, ex.getMessage());
            }
        }

        List<AttachmentInfo> requested = request.getAttachments();
        if (requested == null || requested.isEmpty()) {
            return draftItems;
        }

        List<AttachmentInfo> resolved = new ArrayList<>(requested.size());
        for (AttachmentInfo item : requested) {
            if (item == null) continue;
            String filePath = item.getFilePath();
            if ((filePath == null || filePath.trim().isEmpty()) && item.getFileName() != null && !draftItems.isEmpty()) {
                String targetName = item.getFileName().trim();
                for (AttachmentInfo d : draftItems) {
                    if (d != null && d.getFileName() != null
                            && d.getFileName().trim().equalsIgnoreCase(targetName)
                            && d.getFilePath() != null && !d.getFilePath().trim().isEmpty()) {
                        filePath = d.getFilePath();
                        break;
                    }
                }
            }
            resolved.add(new AttachmentInfo(item.getFileName(), filePath, item.getThumbnailPath(), item.getSize()));
        }
        return resolved;
    }

    private File resolveAttachmentFileOrThrow(AttachmentInfo attachment, Long draftId, String safeName) {
        String rawPath = attachment.getFilePath();
        File resolved = fileStorageService != null
                ? fileStorageService.resolveAttachmentFile(rawPath, draftId, safeName)
                : (rawPath != null && !rawPath.trim().isEmpty() ? new File(rawPath.trim()) : null);
        if (resolved == null || !resolved.exists() || !resolved.isFile()) {
            throw new MailException("Attachment file not found on server for '" + safeName + "'. Please re-attach and try again.");
        }
        return resolved;
    }

    private String resolveMimeType(String fileName, File f) {
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot < fileName.length() - 1) {
                String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
                String mapped = EXTENSION_MIME_MAP.get(ext);
                if (mapped != null) return mapped;
            }
        }
        if (f != null) {
            try {
                String probed = Files.probeContentType(f.toPath());
                if (probed != null && !probed.isBlank()) return probed;
            } catch (IOException ignored) {}
        }
        return "application/octet-stream";
    }

    private String stripHtmlFallback(String html) {
        if (html == null) return "";
        return html.replaceAll("(?is)<br\\s*/?>", "\n")
                .replaceAll("(?is)</p>", "\n")
                .replaceAll("<[^>]+>", "")
                .replace("&nbsp;", " ")
                .trim();
    }

    private String saveCopyToSent(String email, String password, MimeMessage message, boolean isStarred, String draftUid, String sentMessageId) {
        log.info("Starting archival process for sent email from {} (isStarred={})", email, isStarred);
        MailReceiveService.ManagedImapSession imapSession = null;
        Folder sentFolder = null;
        String sentUid = null;

        try {
            imapSession = mailReceiveService.openManagedSession(email, password);
            Store store = imapSession.getStore();
            log.info("✓ Connected to IMAP for archival on {}:{}", imapHost, imapPort);
            String actualSentFolder = mailReceiveService.resolveSentFolderName(store);
            log.info("Resolved Sent folder name: {}", actualSentFolder);

            sentFolder = store.getFolder(actualSentFolder);
            if (!sentFolder.exists()) {
                log.info("Sent folder '{}' does not exist, attempting to create it...", actualSentFolder);
                sentFolder.create(Folder.HOLDS_MESSAGES);
            }

            sentFolder.open(Folder.READ_WRITE);
            
            MimeMessage copy = new MimeMessage(message);
            copy.setFlag(Flags.Flag.SEEN, true);
            if (isStarred) {
                copy.setFlag(Flags.Flag.FLAGGED, true);
            }
            copy.saveChanges();
            if (sentMessageId != null && !sentMessageId.isBlank()) {
                copy.setHeader("Message-ID", sentMessageId);
            }
            
            sentFolder.appendMessages(new Message[]{copy});
            log.info("✓ Message successfully archived to '{}' folder for {}", actualSentFolder, email);

            if (sentFolder instanceof UIDFolder uidFolder) {
                int totalCount = sentFolder.getMessageCount();
                if (totalCount > 0) {
                    Message lastMsg = sentFolder.getMessage(totalCount);
                    sentUid = String.valueOf(uidFolder.getUID(lastMsg));
                    log.info("✓ Retrieved sent message UID {} in {}", sentUid, actualSentFolder);
                }
            }

            // Persist transferred star status in backend database
            if (isStarred && sentUid != null && starredEmailRepository != null) {
                List<StarredEmail> existingStars = starredEmailRepository.findByUserEmailAndUid(email, sentUid);
                if (existingStars.isEmpty()) {
                    StarredEmail star = StarredEmail.builder()
                            .userEmail(email)
                            .uid(sentUid)
                            .folderName("Sent")
                            .starredAt(java.time.LocalDateTime.now())
                            .build();
                    starredEmailRepository.save(star);
                    log.info("✓ Transferred STAR status to sent email UID {} in Sent folder for {}", sentUid, email);
                }

                // Clean up old draft stars to prevent duplicates in Starred view
                if (draftUid != null && !draftUid.isEmpty()) {
                    List<StarredEmail> oldStars = starredEmailRepository.findByUserEmailAndUid(email, draftUid);
                    if (!oldStars.isEmpty()) {
                        starredEmailRepository.deleteAll(oldStars);
                        log.info("✓ Cleaned up old draft STAR mapping for UID {}", draftUid);
                    }
                }
            }

        } catch (Exception e) {
            log.warn("⚠ SENT ARCHIVAL WARNING: Failed to archive copy for {}. Reason: {}", email, e.getMessage());
        } finally {
            try { if (sentFolder != null && sentFolder.isOpen()) sentFolder.close(false); } catch (Exception ignored) {}
            if (imapSession != null) {
                try { imapSession.close(); } catch (Exception ignored) {}
            }
        }
        return sentUid;
    }
}