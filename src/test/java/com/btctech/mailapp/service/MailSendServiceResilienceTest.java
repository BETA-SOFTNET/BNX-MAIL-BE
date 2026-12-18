package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.AttachmentInfo;
import com.btctech.mailapp.dto.SendMailRequest;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.StarredEmailRepository;
import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.ConnectException;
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
}
