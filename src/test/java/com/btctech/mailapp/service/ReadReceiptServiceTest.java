package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.EmailDTO;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.Organization;
import com.btctech.mailapp.entity.ReadReceipt;
import com.btctech.mailapp.entity.ReadReceiptResponse;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.ReadReceiptRepository;
import com.btctech.mailapp.repository.ReadReceiptResponseRepository;
import com.btctech.mailapp.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReadReceiptServiceTest {

    private ReadReceiptRepository readReceiptRepository;
    private UserRepository userRepository;
    private ReadReceiptResponseRepository readReceiptResponseRepository;
    private MailAccountRepository mailAccountRepository;
    private ReadReceiptService readReceiptService;

    @BeforeEach
    void setUp() {
        readReceiptRepository = mock(ReadReceiptRepository.class);
        userRepository = mock(UserRepository.class);
        readReceiptResponseRepository = mock(ReadReceiptResponseRepository.class);
        mailAccountRepository = mock(MailAccountRepository.class);
        readReceiptService = new ReadReceiptService(
                readReceiptRepository, userRepository, readReceiptResponseRepository, mailAccountRepository);
    }

    @Test
    @DisplayName("Scenario 1: Business Account can request read receipt")
    void testBusinessAccountCanRequestReadReceipt() {
        User businessUser = new User();
        businessUser.setId(1L);
        businessUser.setEmail("ceo@businesscorp.com");
        businessUser.setAccountType(AccountType.BUSINESS);
        when(userRepository.findByEmail("ceo@businesscorp.com")).thenReturn(Optional.of(businessUser));

        when(readReceiptRepository.save(any(ReadReceipt.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ReadReceipt receipt = readReceiptService.createReceiptRequest(
                "ceo@businesscorp.com", 1L, "client@partner.com", "Project Proposal", "send-123"
        );

        assertNotNull(receipt);
        assertTrue(receipt.getReceiptId().startsWith("rr-"));
        assertEquals("ceo@businesscorp.com", receipt.getSenderEmail());
        assertEquals("client@partner.com", receipt.getRecipientEmail());
        assertEquals("PENDING", receipt.getStatus());
        assertEquals("send-123", receipt.getSendId());
    }

    @Test
    @DisplayName("Scenario 2: Personal Account cannot request read receipt (throws MailException)")
    void testPersonalAccountCannotRequestReadReceipt() {
        User personalUser = new User();
        personalUser.setId(2L);
        personalUser.setEmail("john.doe@bnxmail.com");
        personalUser.setAccountType(AccountType.PUBLIC);
        when(userRepository.findByEmail("john.doe@bnxmail.com")).thenReturn(Optional.of(personalUser));

        MailException exception = assertThrows(MailException.class, () ->
                readReceiptService.createReceiptRequest(
                        "john.doe@bnxmail.com", 2L, "someone@external.com", "Hello", "send-456"
                )
        );

        assertTrue(exception.getMessage().contains("only available to Business Accounts"));
        verify(readReceiptRepository, never()).save(any());
    }

    @Test
    @DisplayName("Scenario 3: Header tracking - associate sent details links messageId and sentUid")
    void testAssociateSentDetailsLinksHeaders() {
        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-abc-123")
                .senderEmail("business@corp.com")
                .status("PENDING")
                .build();
        when(readReceiptRepository.findByReceiptId("rr-abc-123")).thenReturn(Optional.of(receipt));

        readReceiptService.associateSentDetails("rr-abc-123", "<msg-999@mail.bnxmail.com>", "UID-888");

        assertEquals("<msg-999@mail.bnxmail.com>", receipt.getMessageId());
        assertEquals("UID-888", receipt.getSentUid());
        verify(readReceiptRepository).save(receipt);
    }

    @Test
    @DisplayName("Scenario 4: Delivery does NOT trigger a read receipt (status remains PENDING)")
    void testDeliveryDoesNotTriggerReadReceipt() {
        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-xyz-789")
                .senderEmail("biz@corp.com")
                .status("PENDING")
                .build();
        when(readReceiptRepository.findByReceiptId("rr-xyz-789")).thenReturn(Optional.of(receipt));

        // Delivery only associates sent details
        readReceiptService.associateSentDetails("rr-xyz-789", "<msg-id>", "101");

        assertEquals("PENDING", receipt.getStatus(), "Delivery must NOT transition status to READ");
        assertNull(receipt.getRespondedAt());
    }

    @Test
    @DisplayName("Scenario 5: Recipient accepts -> Read status recorded with timestamp")
    void testRecipientAcceptsReceipt() {
        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-target-1")
                .senderEmail("boss@company.com")
                .recipientEmail("employee@company.com")
                .status("PENDING")
                .build();
        when(readReceiptRepository.findByReceiptId("rr-target-1")).thenReturn(Optional.of(receipt));
        when(readReceiptRepository.save(any(ReadReceipt.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ReadReceipt updated = readReceiptService.respondToReceipt(
                "rr-target-1", "employee@company.com", "ACCEPT", "Mozilla/5.0 BNXmail Client", null
        );

        assertEquals("READ", updated.getStatus());
        assertNotNull(updated.getRespondedAt());
        assertEquals("Mozilla/5.0 BNXmail Client", updated.getRecipientUserAgent());
    }

    @Test
    @DisplayName("Scenario 6: Recipient declines -> Declined status recorded with reason")
    void testRecipientDeclinesReceipt() {
        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-target-2")
                .senderEmail("boss@company.com")
                .recipientEmail("client@client.com")
                .status("PENDING")
                .build();
        when(readReceiptRepository.findByReceiptId("rr-target-2")).thenReturn(Optional.of(receipt));
        when(readReceiptRepository.save(any(ReadReceipt.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ReadReceipt updated = readReceiptService.respondToReceipt(
                "rr-target-2", "client@client.com", "DECLINE", null, "Recipient declined read receipt request"
        );

        assertEquals("DECLINED", updated.getStatus());
        assertNotNull(updated.getRespondedAt());
        assertEquals("Recipient declined read receipt request", updated.getDeclinedReason());
    }

    @Test
    @DisplayName("Scenario 7: Client unsupported -> Unsupported status recorded")
    void testClientUnsupportedStatusRecorded() {
        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-target-3")
                .senderEmail("biz@corp.com")
                .status("PENDING")
                .build();
        when(readReceiptRepository.findByReceiptId("rr-target-3")).thenReturn(Optional.of(receipt));
        when(readReceiptRepository.save(any(ReadReceipt.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ReadReceipt updated = readReceiptService.updateReceiptStatus(
                "rr-target-3", "UNSUPPORTED", "Client does not support disposition notifications"
        );

        assertEquals("UNSUPPORTED", updated.getStatus());
        assertNotNull(updated.getRespondedAt());
        assertEquals("Client does not support disposition notifications", updated.getDeclinedReason());
    }

    @Test
    @DisplayName("Scenario 8: Duplicate receipt submission prevented")
    void testDuplicateReceiptSubmissionPrevented() {
        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-target-4")
                .senderEmail("boss@corp.com")
                .status("READ")
                .respondedAt(LocalDateTime.now().minusMinutes(5))
                .build();
        when(readReceiptRepository.findByReceiptId("rr-target-4")).thenReturn(Optional.of(receipt));

        MailException exception = assertThrows(MailException.class, () ->
                readReceiptService.respondToReceipt("rr-target-4", "other@corp.com", "ACCEPT", "Chrome", null)
        );

        assertTrue(exception.getMessage().contains("already been processed"));
    }

    @Test
    @DisplayName("Scenario 9: Sent email details show accurate read status (DTO enrichment)")
    void testSentEmailDtoEnrichmentWithReadStatus() {
        User businessUser = new User();
        businessUser.setId(10L);
        businessUser.setEmail("vendor@supply.com");
        businessUser.setAccountType(AccountType.BUSINESS);
        when(userRepository.findByEmail("vendor@supply.com")).thenReturn(Optional.of(businessUser));

        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-enriched-1")
                .senderEmail("vendor@supply.com")
                .recipientEmail("buyer@store.com")
                .sentUid("555")
                .status("READ")
                .respondedAt(LocalDateTime.now())
                .build();
        when(readReceiptRepository.findFirstBySenderEmailIgnoreCaseAndSentUidOrderByRequestedAtDesc("vendor@supply.com", "555"))
                .thenReturn(Optional.of(receipt));

        EmailDTO dto = new EmailDTO();
        dto.setUid("555");
        dto.setSubject("Invoice #101");

        readReceiptService.enrichSentEmailDtoWithReceipt(dto, "vendor@supply.com");

        assertTrue(Boolean.TRUE.equals(dto.getReadReceiptRequested()));
        assertEquals("rr-enriched-1", dto.getReadReceiptId());
        assertEquals("READ", dto.getReadReceiptStatus());
        assertEquals("vendor@supply.com", dto.getReadReceiptSender());
        assertEquals("buyer@store.com", dto.getReadReceiptRecipient());
        assertNotNull(dto.getReadReceiptRespondedAt());
    }

    @Test
    @DisplayName("Scenario 10: Personal Accounts cannot call read receipt APIs")
    void testPersonalAccountCannotAccessReadReceiptApi() {
        User personalUser = new User();
        personalUser.setId(99L);
        personalUser.setEmail("regular.user@bnxmail.com");
        personalUser.setAccountType(AccountType.PUBLIC);
        when(userRepository.findByEmail("regular.user@bnxmail.com")).thenReturn(Optional.of(personalUser));

        MailException exception = assertThrows(MailException.class, () ->
                readReceiptService.getReceiptForSender("rr-test", "regular.user@bnxmail.com")
        );

        assertTrue(exception.getMessage().contains("only available to Business Accounts"));
    }

    @Test
    @DisplayName("Scenario 11: Unrelated user (Account C) cannot respond to receipt meant for Account B")
    void testUnrelatedUserCannotRespondToReceipt() {
        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-auth-1")
                .senderEmail("accounta@corp.com")
                .recipientEmail("accountb@bnxmail.com")
                .intendedRecipients("accountb@bnxmail.com")
                .status("PENDING")
                .build();
        when(readReceiptRepository.findByReceiptId("rr-auth-1")).thenReturn(Optional.of(receipt));

        MailException ex = assertThrows(MailException.class, () ->
                readReceiptService.respondToReceipt("rr-auth-1", "accountc@bnxmail.com", "ACCEPT", "Chrome", null)
        );

        assertTrue(ex.getMessage().contains("not an intended recipient"));
        verify(readReceiptResponseRepository, never()).save(any());
    }

    @Test
    @DisplayName("Scenario 12: Sender cannot respond to their own read receipt request")
    void testSenderCannotRespondToOwnReceipt() {
        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-self-1")
                .senderEmail("accounta@corp.com")
                .recipientEmail("accountb@bnxmail.com")
                .intendedRecipients("accountb@bnxmail.com")
                .status("PENDING")
                .build();
        when(readReceiptRepository.findByReceiptId("rr-self-1")).thenReturn(Optional.of(receipt));

        MailException ex = assertThrows(MailException.class, () ->
                readReceiptService.respondToReceipt("rr-self-1", "accounta@corp.com", "ACCEPT", "Chrome", null)
        );

        assertNotNull(ex.getMessage());
        verify(readReceiptResponseRepository, never()).save(any());
    }

    @Test
    @DisplayName("Scenario 13: Multi-recipient displays ONLY recipients who individually accepted and prevents duplicates")
    void testMultiRecipientTracksOnlyAcceptedResponders() {
        User senderUser = new User();
        senderUser.setId(1L);
        senderUser.setEmail("accounta@corp.com");
        senderUser.setAccountType(AccountType.BUSINESS);
        when(userRepository.findByEmail("accounta@corp.com")).thenReturn(Optional.of(senderUser));

        User userB = new User();
        userB.setId(2L);
        userB.setEmail("accountb@bnxmail.com");
        userB.setFirstName("Account");
        userB.setLastName("B");
        when(userRepository.findByEmail("accountb@bnxmail.com")).thenReturn(Optional.of(userB));

        User userC = new User();
        userC.setId(3L);
        userC.setEmail("accountc@bnxmail.com");
        userC.setFirstName("Account");
        userC.setLastName("C");
        when(userRepository.findByEmail("accountc@bnxmail.com")).thenReturn(Optional.of(userC));

        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-multi-1")
                .senderEmail("accounta@corp.com")
                .senderUserId(1L)
                .recipientEmail("accountb@bnxmail.com, accountc@bnxmail.com")
                .intendedRecipients("accountb@bnxmail.com, accountc@bnxmail.com")
                .status("PENDING")
                .build();

        List<ReadReceiptResponse> storedResponses = new ArrayList<>();
        when(readReceiptRepository.findByReceiptId("rr-multi-1")).thenReturn(Optional.of(receipt));
        when(readReceiptRepository.save(any(ReadReceipt.class))).thenAnswer(inv -> inv.getArgument(0));
        when(readReceiptResponseRepository.findByReceiptIdAndRecipientEmailIgnoreCase(eq("rr-multi-1"), anyString()))
                .thenAnswer(inv -> {
                    String target = inv.getArgument(1);
                    return storedResponses.stream()
                            .filter(r -> r.getRecipientEmail().equalsIgnoreCase(target))
                            .findFirst();
                });
        when(readReceiptResponseRepository.save(any(ReadReceiptResponse.class)))
                .thenAnswer(inv -> {
                    ReadReceiptResponse r = inv.getArgument(0);
                    storedResponses.add(r);
                    return r;
                });
        when(readReceiptResponseRepository.findByReceiptIdAndStatusOrderByRespondedAtAsc("rr-multi-1", "READ"))
                .thenAnswer(inv -> storedResponses.stream().filter(r -> "READ".equals(r.getStatus())).toList());
        when(readReceiptResponseRepository.findByReceiptIdOrderByRespondedAtAsc("rr-multi-1"))
                .thenAnswer(inv -> new ArrayList<>(storedResponses));

        // Account B accepts
        ReadReceipt afterB = readReceiptService.respondToReceipt("rr-multi-1", "accountb@bnxmail.com", "ACCEPT", "Chrome", null);
        assertEquals("READ", afterB.getStatus());
        assertEquals("accountb@bnxmail.com", afterB.getRecipientEmail());

        // Account C declines -> Account C must NOT appear in accepted list
        readReceiptService.respondToReceipt("rr-multi-1", "accountc@bnxmail.com", "DECLINE", "Chrome", "No");

        EmailDTO sentDto = new EmailDTO();
        sentDto.setReadReceiptId("rr-multi-1");
        readReceiptService.enrichSentEmailDtoWithReceipt(sentDto, "accounta@corp.com");

        assertEquals("READ", sentDto.getReadReceiptStatus());
        assertEquals("accountb@bnxmail.com", sentDto.getReadReceiptRecipient());
        assertNotNull(sentDto.getReadReceiptAcceptedRecipients());
        assertEquals(1, sentDto.getReadReceiptAcceptedRecipients().size());
        assertEquals("accountb@bnxmail.com", sentDto.getReadReceiptAcceptedRecipients().get(0).getEmail());
        assertEquals("Account B", sentDto.getReadReceiptAcceptedRecipients().get(0).getName());

        // Account B duplicate accept must be rejected
        assertThrows(MailException.class, () ->
                readReceiptService.respondToReceipt("rr-multi-1", "accountb@bnxmail.com", "ACCEPT", "Chrome", null)
        );
    }

    @Test
    @DisplayName("Scenario 14: Same sentUid or subject on another sender's receipt never leaks across emails/accounts")
    void testNoCrossAccountSentUidOrSubjectLeakage() {
        User senderA = new User();
        senderA.setId(10L);
        senderA.setEmail("accounta@corp.com");
        senderA.setAccountType(AccountType.BUSINESS);
        when(userRepository.findByEmail("accounta@corp.com")).thenReturn(Optional.of(senderA));

        when(readReceiptRepository.findFirstBySenderEmailIgnoreCaseAndSentUidOrderByRequestedAtDesc("accounta@corp.com", "555"))
                .thenReturn(Optional.empty());

        EmailDTO unrelatedEmail = new EmailDTO();
        unrelatedEmail.setUid("555");
        unrelatedEmail.setSubject("Weekly Update");
        readReceiptService.enrichSentEmailDtoWithReceipt(unrelatedEmail, "accounta@corp.com");

        assertNull(unrelatedEmail.getReadReceiptStatus());
        assertNull(unrelatedEmail.getReadReceiptRecipient());
        verify(readReceiptRepository, never()).findBySentUid(anyString());
        verify(readReceiptRepository, never()).findFirstBySenderEmailAndSubjectOrderByRequestedAtDesc(anyString(), anyString());
    }

    @Test
    @DisplayName("Scenario 15: Message-ID matches even when bracketed vs unbracketed")
    void testMessageIdMatchesCleanAndBracketed() {
        User senderA = new User();
        senderA.setId(10L);
        senderA.setEmail("accounta@corp.com");
        senderA.setAccountType(AccountType.BUSINESS);
        when(userRepository.findByEmail("accounta@corp.com")).thenReturn(Optional.of(senderA));

        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId("rr-msg-1")
                .senderEmail("accounta@corp.com")
                .recipientEmail("accountb@bnxmail.com")
                .messageId("<uuid-123@mail.bnxmail.com>")
                .status("READ")
                .respondedAt(LocalDateTime.now())
                .build();

        when(readReceiptRepository.findFirstBySenderEmailIgnoreCaseAndMessageIdIgnoreCaseOrderByRequestedAtDesc("accounta@corp.com", "uuid-123@mail.bnxmail.com"))
                .thenReturn(Optional.empty());
        when(readReceiptRepository.findFirstBySenderEmailIgnoreCaseAndMessageIdIgnoreCaseOrderByRequestedAtDesc("accounta@corp.com", "<uuid-123@mail.bnxmail.com>"))
                .thenReturn(Optional.of(receipt));

        EmailDTO sentDto = new EmailDTO();
        sentDto.setMessageId("uuid-123@mail.bnxmail.com");
        readReceiptService.enrichSentEmailDtoWithReceipt(sentDto, "accounta@corp.com");

        assertEquals("READ", sentDto.getReadReceiptStatus());
        assertEquals("accountb@bnxmail.com", sentDto.getReadReceiptRecipient());
    }
}
