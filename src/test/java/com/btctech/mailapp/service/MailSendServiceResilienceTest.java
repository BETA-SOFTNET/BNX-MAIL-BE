package com.btctech.mailapp.service;

import com.btctech.mailapp.controller.MailSendController;
import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.dto.SendMailRequest;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.PendingEmail;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.ScheduledEmailRepository;
import com.btctech.mailapp.repository.StarredEmailRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.ConnectException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MailSendServiceResilienceTest {

    private MailSendService mailSendService;

    @BeforeEach
    void setUp() {
        mailSendService = spy(new MailSendService(
                mock(MailReceiveService.class),
                mock(StarredEmailRepository.class),
                mock(SmartImportanceService.class),
                mock(ReadReceiptService.class)
        ));
        ReflectionTestUtils.setField(mailSendService, "smtpHost", "localhost");
        ReflectionTestUtils.setField(mailSendService, "smtpPort", 25);
    }

    @Test
    void parseRecipientAddressesStripsBlankTokensAndRejectsInvalidEmails() {
        InternetAddress[] parsed = mailSendService.parseRecipientAddresses("alice@bnxmail.com, , bob@bnxmail.com,", true);
        assertEquals(2, parsed.length);
        assertEquals("alice@bnxmail.com", parsed[0].getAddress());
        assertEquals("bob@bnxmail.com", parsed[1].getAddress());

        assertThrows(MailException.class, () -> mailSendService.parseRecipientAddresses("   ,  ", true));
        assertThrows(MailException.class, () -> mailSendService.parseRecipientAddresses("not an email@@@", true));
    }

    @Test
    void validateOutboundRecipientsRejectsEmptyToCcBccAndAcceptsCcOnly() {
        SendMailRequest emptyReq = new SendMailRequest();
        emptyReq.setTo("  , ");
        assertThrows(MailException.class, () -> mailSendService.validateOutboundRecipients(emptyReq));

        SendMailRequest ccOnlyReq = new SendMailRequest();
        ccOnlyReq.setCc("cc@bnxmail.com");
        assertDoesNotThrow(() -> mailSendService.validateOutboundRecipients(ccOnlyReq));
    }

    @Test
    void buildOutboundMimeMessageHandlesNullSubjectGracefully() throws Exception {
        SendMailRequest req = new SendMailRequest();
        req.setTo("alice@bnxmail.com");
        req.setSubject(null);
        req.setBody("Hello world");

        Session session = mailSendService.createSmtpSession("localhost");
        MimeMessage msg = mailSendService.buildOutboundMimeMessage(
                session,
                "sender@bnxmail.com",
                req,
                Collections.<AttachmentInfo>emptyList()
        );

        assertEquals("", msg.getSubject());
        assertEquals(1, msg.getAllRecipients().length);
    }

    @Test
    void dispatchWithLocalIpv4FallbackRetriesWith127001OnLocalhostConnectException() throws Exception {
        List<String> attemptedHosts = new ArrayList<>();
        doAnswer(invocation -> {
            Session s = invocation.getArgument(0);
            String host = s.getProperty("mail.smtp.host");
            attemptedHosts.add(host);
            if ("localhost".equals(host)) {
                throw new MessagingException("Connection refused", new ConnectException("Connection refused"));
            }
            return null;
        }).when(mailSendService).sendViaTransport(any(Session.class), any(MimeMessage.class));

        Session primarySession = mailSendService.createSmtpSession("localhost");
        MimeMessage msg = new MimeMessage(primarySession);
        msg.setRecipients(MimeMessage.RecipientType.TO, InternetAddress.parse("alice@bnxmail.com"));

        assertDoesNotThrow(() -> mailSendService.dispatchWithLocalIpv4Fallback(primarySession, "localhost", msg));
        assertEquals(List.of("localhost", "127.0.0.1"), attemptedHosts);
    }

    @Test
    void sendUsingTransportAlwaysClosesTransportEvenOnSendFailure() throws Exception {
        Transport mockTransport = mock(Transport.class);
        doThrow(new MessagingException("SMTP write error"))
                .when(mockTransport)
                .sendMessage(any(MimeMessage.class), any(Address[].class));

        Session session = mailSendService.createSmtpSession("localhost");
        MimeMessage msg = new MimeMessage(session);
        msg.setRecipients(MimeMessage.RecipientType.TO, InternetAddress.parse("alice@bnxmail.com"));

        assertThrows(MessagingException.class, () -> mailSendService.sendUsingTransport(mockTransport, msg));
        verify(mockTransport, times(1)).close();
    }

    @Test
    void parseRecipientAddressesAcceptsBnxExternalDisplayNamesSemicolonsAndNewlines() {
        InternetAddress[] mixed = mailSendService.parseRecipientAddresses(
                "alice@bnxmail.com; Dr. Bob <bob.tag+test@gmail.com>\n" +
                        "\"Doe, John\" <john@example.com>, Doe, Jane <jane@example.org>, Support: Team <support@company.co.uk>, <mailto:direct@bnxmail.com>",
                true
        );

        assertEquals(6, mixed.length);
        assertEquals("alice@bnxmail.com", mixed[0].getAddress());
        assertEquals("bob.tag+test@gmail.com", mixed[1].getAddress());
        assertEquals("Dr. Bob", mixed[1].getPersonal());
        assertEquals("john@example.com", mixed[2].getAddress());
        assertEquals("Doe, John", mixed[2].getPersonal());
        assertEquals("jane@example.org", mixed[3].getAddress());
        assertEquals("Doe, Jane", mixed[3].getPersonal());
        assertEquals("support@company.co.uk", mixed[4].getAddress());
        assertEquals("Support: Team", mixed[4].getPersonal());
        assertEquals("direct@bnxmail.com", mixed[5].getAddress());
    }

    @Test
    void parseRecipientAddressesTreatsEmptyOptionalCcBccAsEmptyAndRejectsInvalidAddresses() {
        assertEquals(0, mailSendService.parseRecipientAddresses(null, false).length);
        assertEquals(0, mailSendService.parseRecipientAddresses("   ", false).length);
        assertEquals(0, mailSendService.parseRecipientAddresses("null", false).length);
        assertEquals(0, mailSendService.parseRecipientAddresses("[]", false).length);
        assertEquals(0, mailSendService.parseRecipientAddresses(" , ; ", false).length);

        assertThrows(MailException.class, () -> mailSendService.parseRecipientAddresses("invalid-email", true));
        assertThrows(MailException.class, () -> mailSendService.parseRecipientAddresses("user@nodomain", true));
        assertThrows(MailException.class, () -> mailSendService.parseRecipientAddresses("bad..dot@bnxmail.com", true));
        assertThrows(MailException.class, () -> mailSendService.parseRecipientAddresses("bad user@bnxmail.com", true));
    }

    @Test
    void sendMailRequestDeserializesArrayAndRecipientObjectsCleanly() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String json = """
                {
                  "to": [
                    {"email": "alice@bnxmail.com", "name": "Alice B."},
                    "external+1@gmail.com"
                  ],
                  "cc": [],
                  "bcc": null,
                  "subject": "Test Subject",
                  "body": "<p>Hello</p>"
                }
                """;
        SendMailRequest req = mapper.readValue(json, SendMailRequest.class);
        assertEquals("\"Alice B.\" <alice@bnxmail.com>, external+1@gmail.com", req.getTo());
        assertEquals("", req.getCc());
        assertNull(req.getBcc());

        assertDoesNotThrow(() -> mailSendService.validateOutboundRecipients(req));
        InternetAddress[] parsedTo = mailSendService.parseRecipientAddresses(req.getTo(), true);
        assertEquals(2, parsedTo.length);
        assertEquals("alice@bnxmail.com", parsedTo[0].getAddress());
        assertEquals("external+1@gmail.com", parsedTo[1].getAddress());
    }

    @Test
    void controllerAcceptsValidExternalAndMultipleRecipientsWithUndoSendAndRejectsInvalid() {
        SessionService sessionService = mock(SessionService.class);
        MailboxService mailboxService = mock(MailboxService.class);
        UserService userService = mock(UserService.class);
        ScheduledEmailRepository scheduledRepo = mock(ScheduledEmailRepository.class);
        PendingEmailService pendingEmailService = mock(PendingEmailService.class);
        ReadReceiptService readReceiptService = mock(ReadReceiptService.class);

        when(mailboxService.resolveMailboxEmail("sender@bnxmail.com")).thenReturn("sender@bnxmail.com");
        when(sessionService.getPasswordFromSession("jwt-token")).thenReturn("secret");
        MailAccount account = new MailAccount();
        account.setId(10L);
        account.setEmail("sender@bnxmail.com");
        account.setActive(true);
        when(mailboxService.getMailAccountByEmail("sender@bnxmail.com")).thenReturn(account);
        User user = new User();
        user.setId(5L);
        when(userService.getUserByEmailOrUsername("sender@bnxmail.com")).thenReturn(user);

        MailSendController controller = new MailSendController(
                mailSendService,
                sessionService,
                mailboxService,
                userService,
                scheduledRepo,
                new ObjectMapper(),
                pendingEmailService,
                readReceiptService
        );
        var auth = new UsernamePasswordAuthenticationToken("sender@bnxmail.com", null, List.of());

        PendingEmail queued = PendingEmail.builder()
                .sendId("send-123")
                .status("PENDING_UNDO")
                .undoDeadline(LocalDateTime.now().plusSeconds(5))
                .build();
        when(pendingEmailService.queuePendingEmail(eq("sender@bnxmail.com"), eq(5L), eq(10L), eq("secret"), any(), eq(5)))
                .thenReturn(queued);
        when(pendingEmailService.parseAttachments(any())).thenReturn(List.of());

        SendMailRequest validReq = new SendMailRequest();
        validReq.setTo("alice@bnxmail.com; \"Dr. External\" <external@gmail.com>");
        validReq.setCc("");
        validReq.setBcc("   ");
        validReq.setSubject("Hello");
        validReq.setBody("<p>Body</p>");
        validReq.setUndoDelay(5);

        var okResp = controller.sendMail(validReq, "Bearer jwt-token", auth);
        assertEquals(200, okResp.getStatusCode().value());
        assertNotNull(okResp.getBody());
        assertTrue(okResp.getBody().isSuccess());

        SendMailRequest invalidReq = new SendMailRequest();
        invalidReq.setTo("not-an-email");
        invalidReq.setSubject("Hello");
        invalidReq.setBody("<p>Body</p>");
        invalidReq.setUndoDelay(5);

        var badResp = controller.sendMail(invalidReq, "Bearer jwt-token", auth);
        assertEquals(400, badResp.getStatusCode().value());
        assertNotNull(badResp.getBody());
        assertFalse(badResp.getBody().isSuccess());
        verify(pendingEmailService, times(1)).queuePendingEmail(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void describeSmtpFailureUnwrapsSendFailedAndNestedSmtpReturnCode() throws Exception {
        class StubSmtpAddressFailedException extends MessagingException {
            StubSmtpAddressFailedException() {
                super("550 5.1.1 <missing@bnxmail.com>: Recipient address rejected: User unknown in virtual mailbox table");
            }
            public int getReturnCode() { return 550; }
            public String getCommand() { return "RCPT TO:<missing@bnxmail.com>"; }
            public String getAddress() { return "missing@bnxmail.com"; }
        }

        SendFailedException sfe = new SendFailedException(
                "Invalid Addresses",
                new StubSmtpAddressFailedException(),
                new Address[]{new InternetAddress("accepted@bnxmail.com")},
                new Address[0],
                new Address[]{new InternetAddress("missing@bnxmail.com")}
        );

        String described = mailSendService.describeSmtpFailure(sfe);
        assertTrue(described.contains("Invalid Addresses"));
        assertTrue(described.contains("invalid=missing@bnxmail.com"));
        assertTrue(described.contains("validSent=accepted@bnxmail.com"));
        assertTrue(described.contains("SMTP 550"));
        assertTrue(described.contains("cmd=RCPT TO:<missing@bnxmail.com>"));
        assertTrue(described.contains("User unknown in virtual mailbox table"));
    }

    @Test
    void dispatchWithLocalIpv4FallbackDoesNotRetryOnSendFailedException() throws Exception {
        List<String> attemptedHosts = new ArrayList<>();
        doAnswer(invocation -> {
            Session s = invocation.getArgument(0);
            attemptedHosts.add(s.getProperty("mail.smtp.host"));
            throw new SendFailedException("Invalid Addresses");
        }).when(mailSendService).sendViaTransport(any(Session.class), any(MimeMessage.class));

        Session primarySession = mailSendService.createSmtpSession("localhost", "sender@bnxmail.com");
        assertEquals("sender@bnxmail.com", primarySession.getProperty("mail.smtp.from"));
        assertEquals("sender@bnxmail.com", mailSendService.normalizeEnvelopeSender("  \"Sender\" <sender@bnxmail.com> "));

        MimeMessage msg = new MimeMessage(primarySession);
        msg.setRecipients(MimeMessage.RecipientType.TO, InternetAddress.parse("alice@bnxmail.com"));

        assertThrows(SendFailedException.class, () ->
                mailSendService.dispatchWithLocalIpv4Fallback(primarySession, "localhost", "sender@bnxmail.com", msg));
        assertEquals(List.of("localhost"), attemptedHosts);
    }
}
