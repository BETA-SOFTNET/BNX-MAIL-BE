package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.EmailDTO;
import com.btctech.mailapp.dto.ReadReceiptRecipientInfo;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.ReadReceipt;
import com.btctech.mailapp.entity.ReadReceiptResponse;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.ReadReceiptRepository;
import com.btctech.mailapp.repository.ReadReceiptResponseRepository;
import com.btctech.mailapp.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

@Slf4j
@Service
public class ReadReceiptService {

    private final ReadReceiptRepository readReceiptRepository;
    private final UserRepository userRepository;
    private final ReadReceiptResponseRepository readReceiptResponseRepository;
    private final MailAccountRepository mailAccountRepository;

    @Autowired
    public ReadReceiptService(
            ReadReceiptRepository readReceiptRepository,
            UserRepository userRepository,
            ReadReceiptResponseRepository readReceiptResponseRepository,
            MailAccountRepository mailAccountRepository) {
        this.readReceiptRepository = readReceiptRepository;
        this.userRepository = userRepository;
        this.readReceiptResponseRepository = readReceiptResponseRepository;
        this.mailAccountRepository = mailAccountRepository;
    }

    public ReadReceiptService(ReadReceiptRepository readReceiptRepository, UserRepository userRepository) {
        this(readReceiptRepository, userRepository, null, null);
    }

    private static final class ResolvedIdentity {
        final String primaryEmail;
        final Long userId;
        final String displayName;
        final Set<String> ownedEmails;

        ResolvedIdentity(String primaryEmail, Long userId, String displayName, Set<String> ownedEmails) {
            this.primaryEmail = primaryEmail;
            this.userId = userId;
            this.displayName = displayName;
            this.ownedEmails = ownedEmails;
        }
    }

    public String normalizeEmail(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.contains("<") && trimmed.contains(">")) {
            int start = trimmed.lastIndexOf('<');
            int end = trimmed.indexOf('>', start);
            if (end > start) {
                trimmed = trimmed.substring(start + 1, end).trim();
            }
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    public String cleanMessageId(String messageId) {
        if (messageId == null) return null;
        String clean = messageId.trim();
        if (clean.startsWith("<") && clean.endsWith(">")) {
            clean = clean.substring(1, clean.length() - 1).trim();
        }
        return clean.isEmpty() ? null : clean;
    }

    public List<String> extractNormalizedEmails(String... rawHeaders) {
        Set<String> unique = new LinkedHashSet<>();
        if (rawHeaders == null) return Collections.emptyList();
        for (String header : rawHeaders) {
            if (header == null || header.trim().isEmpty()) continue;
            for (String part : header.split("[,;]")) {
                String clean = normalizeEmail(part);
                if (!clean.isEmpty() && clean.contains("@")) {
                    unique.add(clean);
                }
            }
        }
        return new ArrayList<>(unique);
    }

    private Optional<User> findUserByIdentifier(String identifier) {
        if (identifier == null || identifier.trim().isEmpty()) return Optional.empty();
        String clean = identifier.trim();
        Optional<User> userOpt = userRepository.findByEmail(clean);
        if (userOpt.isEmpty()) {
            userOpt = userRepository.findByMailAccountEmailIgnoreCase(clean);
        }
        if (userOpt.isEmpty()) {
            userOpt = userRepository.findFirstByEmailIgnoreCase(clean);
        }
        if (userOpt.isEmpty()) {
            userOpt = userRepository.findByUsernameIgnoreCase(clean);
        }
        return userOpt;
    }

    private ResolvedIdentity resolveAuthenticatedIdentity(String authIdentifier) {
        String cleanAuth = normalizeEmail(authIdentifier);
        Set<String> owned = new LinkedHashSet<>();
        Long userId = null;
        String displayName = null;
        String primaryEmail = cleanAuth;

        Optional<User> userOpt = findUserByIdentifier(authIdentifier != null ? authIdentifier.trim() : null);
        if (userOpt.isPresent()) {
            User user = userOpt.get();
            userId = user.getId();

            String first = user.getFirstName() != null ? user.getFirstName().trim() : "";
            String last = user.getLastName() != null ? user.getLastName().trim() : "";
            String fullName = (first + " " + last).trim();
            if (!fullName.isEmpty()) {
                displayName = fullName;
            }

            if (mailAccountRepository != null && userId != null) {
                List<MailAccount> accounts = mailAccountRepository.findByUserId(userId);
                if (accounts != null) {
                    String activePrimary = null;
                    String firstActive = null;
                    for (MailAccount acc : accounts) {
                        if (acc == null || Boolean.FALSE.equals(acc.getActive()) || acc.getEmail() == null) continue;
                        String accEmail = normalizeEmail(acc.getEmail());
                        if (!accEmail.isEmpty()) {
                            owned.add(accEmail);
                            if (Boolean.TRUE.equals(acc.getIsPrimary()) && activePrimary == null) {
                                activePrimary = accEmail;
                            }
                            if (firstActive == null) {
                                firstActive = accEmail;
                            }
                        }
                    }
                    if (cleanAuth.contains("@") && owned.contains(cleanAuth)) {
                        primaryEmail = cleanAuth;
                    } else if (activePrimary != null) {
                        primaryEmail = activePrimary;
                    } else if (firstActive != null) {
                        primaryEmail = firstActive;
                    }
                }
            }

            if (user.getEmail() != null && !user.getEmail().trim().isEmpty()) {
                String uEmail = normalizeEmail(user.getEmail());
                owned.add(uEmail);
                if (!primaryEmail.contains("@")) {
                    primaryEmail = uEmail;
                }
            }
        }

        if (cleanAuth.contains("@")) {
            owned.add(cleanAuth);
            if (!primaryEmail.contains("@")) {
                primaryEmail = cleanAuth;
            }
        }

        return new ResolvedIdentity(primaryEmail, userId, displayName, owned);
    }

    /**
     * Identifies whether the given user email belongs to a Business Account.
     * Enforces AccountType.BUSINESS, organization link, or business role.
     * Reuses existing account-type architecture.
     */
    public boolean isBusinessAccount(String email) {
        if (email == null || email.trim().isEmpty()) {
            return false;
        }
        Optional<User> userOpt = findUserByIdentifier(email.trim());
        if (userOpt.isEmpty()) {
            return false;
        }

        User user = userOpt.get();

        // 1. Explicit AccountType enum check
        if (AccountType.BUSINESS.equals(user.getAccountType())) {
            return true;
        }

        // 2. Organization or business role linkage
        if (user.getOrganization() != null) {
            return true;
        }

        if (user.getRole() != null) {
            String roleUpper = user.getRole().trim().toUpperCase();
            if (roleUpper.contains("BUSINESS") || roleUpper.contains("ORGANIZATION_ADMIN")) {
                return true;
            }
        }

        return false;
    }

    /**
     * Creates a new ReadReceipt tracking request for an outgoing email (To only).
     * Strictly validates sender's Business Account eligibility.
     */
    @Transactional
    public ReadReceipt createReceiptRequest(String senderEmail, Long senderUserId, String recipientEmail, String subject, String sendId) {
        return createReceiptRequest(senderEmail, senderUserId, recipientEmail, null, null, subject, sendId);
    }

    /**
     * Creates a new ReadReceipt tracking request for an outgoing email including To, Cc, and Bcc recipients.
     */
    @Transactional
    public ReadReceipt createReceiptRequest(
            String senderEmail,
            Long senderUserId,
            String toRecipients,
            String ccRecipients,
            String bccRecipients,
            String subject,
            String sendId) {
        if (!isBusinessAccount(senderEmail)) {
            throw new MailException("Read receipt feature is only available to Business Accounts");
        }

        String normalizedSender = normalizeEmail(senderEmail);
        List<String> intendedList = extractNormalizedEmails(toRecipients, ccRecipients, bccRecipients);
        String joinedIntended = String.join(", ", intendedList);
        String initialRecipient = !joinedIntended.isEmpty()
                ? joinedIntended
                : (toRecipients != null ? toRecipients.trim() : "");

        String trackingId = "rr-" + UUID.randomUUID().toString();

        ReadReceipt receipt = ReadReceipt.builder()
                .receiptId(trackingId)
                .senderEmail(normalizedSender.isEmpty() ? senderEmail : normalizedSender)
                .senderUserId(senderUserId)
                .recipientEmail(initialRecipient)
                .intendedRecipients(!joinedIntended.isEmpty() ? joinedIntended : null)
                .subject(subject)
                .sendId(sendId)
                .status("PENDING")
                .requestedAt(LocalDateTime.now())
                .build();

        log.info("Created Read Receipt request {} for sender {} to {}", trackingId, normalizedSender, initialRecipient);
        return readReceiptRepository.save(receipt);
    }

    /**
     * Responds to a Read Receipt request (ACCEPT or DECLINE) using the authenticated responder's identity.
     * Enforces authorization, prevents sender self-forging and duplicate submissions, and tracks per-recipient responses.
     */
    @Transactional
    public ReadReceipt respondToReceipt(String receiptId, String authenticatedIdentifier, String action, String userAgent, String reason) {
        if (receiptId == null || receiptId.trim().isEmpty()) {
            throw new MailException("Invalid receipt ID");
        }
        if (authenticatedIdentifier == null || authenticatedIdentifier.trim().isEmpty()
                || "recipient".equalsIgnoreCase(authenticatedIdentifier.trim())) {
            throw new MailException("Authenticated recipient identity is required to respond to a read receipt");
        }

        String cleanReceiptId = receiptId.trim();
        ReadReceipt receipt = readReceiptRepository.findByReceiptId(cleanReceiptId)
                .orElseThrow(() -> new MailException("Read receipt not found for ID: " + receiptId));

        ResolvedIdentity responder = resolveAuthenticatedIdentity(authenticatedIdentifier);
        if (responder.primaryEmail == null || responder.primaryEmail.isEmpty() || !responder.primaryEmail.contains("@")) {
            throw new MailException("Could not resolve authenticated recipient email address");
        }

        String normalizedSender = normalizeEmail(receipt.getSenderEmail());
        String intendedRaw = receipt.getIntendedRecipients() != null && !receipt.getIntendedRecipients().trim().isEmpty()
                ? receipt.getIntendedRecipients()
                : receipt.getRecipientEmail();
        List<String> intendedList = extractNormalizedEmails(intendedRaw);

        // Determine the exact canonical email matching an intended recipient for this authenticated user
        String matchedRecipientEmail = null;
        if (!intendedList.isEmpty()) {
            for (String candidate : responder.ownedEmails) {
                if (intendedList.contains(candidate)) {
                    matchedRecipientEmail = candidate;
                    break;
                }
            }
            if (matchedRecipientEmail == null) {
                log.warn("Rejected read receipt {} response: authenticated user {} ({}) is not in intended recipients {}",
                        cleanReceiptId, authenticatedIdentifier, responder.ownedEmails, intendedList);
                throw new MailException("You are not an intended recipient of this read receipt request");
            }
        } else {
            matchedRecipientEmail = responder.primaryEmail;
        }

        // Prevent original sender from responding to their own receipt unless explicitly self-addressed
        boolean isSelfAddressed = !intendedList.isEmpty() && intendedList.contains(normalizedSender)
                && responder.ownedEmails.contains(normalizedSender);
        if (!isSelfAddressed && !normalizedSender.isEmpty() && responder.ownedEmails.contains(normalizedSender)) {
            log.warn("Rejected read receipt {} response: sender {} attempted to respond to own receipt",
                    cleanReceiptId, normalizedSender);
            throw new MailException("Sender cannot respond to their own read receipt request");
        }

        boolean isMultiRecipient = intendedList.size() > 1;
        LocalDateTime now = LocalDateTime.now();
        String actUpper = action != null ? action.trim().toUpperCase(Locale.ROOT) : "ACCEPT";
        boolean isDecline = "DECLINE".equals(actUpper) || "DECLINED".equals(actUpper);

        // Prevent duplicate submissions per (receiptId, responder)
        if (readReceiptResponseRepository != null) {
            Optional<ReadReceiptResponse> existingResp =
                    readReceiptResponseRepository.findByReceiptIdAndRecipientEmailIgnoreCase(cleanReceiptId, matchedRecipientEmail);
            if (existingResp.isPresent()) {
                throw new MailException("Read receipt has already been processed with status: " + existingResp.get().getStatus());
            }
        }
        if (!isMultiRecipient && !"PENDING".equalsIgnoreCase(receipt.getStatus())) {
            throw new MailException("Read receipt has already been processed with status: " + receipt.getStatus());
        }

        String responseStatus = isDecline ? "DECLINED" : "READ";
        String declinedMsg = isDecline ? (reason != null ? reason : "Recipient declined to send read receipt") : null;

        if (readReceiptResponseRepository != null) {
            ReadReceiptResponse responseEntity = ReadReceiptResponse.builder()
                    .receiptId(cleanReceiptId)
                    .messageId(receipt.getMessageId())
                    .senderEmail(normalizedSender)
                    .senderUserId(receipt.getSenderUserId())
                    .recipientEmail(matchedRecipientEmail)
                    .recipientUserId(responder.userId)
                    .recipientName(responder.displayName)
                    .status(responseStatus)
                    .respondedAt(now)
                    .recipientUserAgent(isDecline ? null : userAgent)
                    .declinedReason(declinedMsg)
                    .build();
            readReceiptResponseRepository.save(responseEntity);
        }

        if (isDecline) {
            List<ReadReceiptResponse> acceptedSoFar = readReceiptResponseRepository != null
                    ? readReceiptResponseRepository.findByReceiptIdAndStatusOrderByRespondedAtAsc(cleanReceiptId, "READ")
                    : Collections.emptyList();
            if (acceptedSoFar.isEmpty()) {
                if (!isMultiRecipient) {
                    receipt.setStatus("DECLINED");
                    receipt.setRecipientEmail(matchedRecipientEmail);
                    receipt.setDeclinedReason(declinedMsg);
                    receipt.setRespondedAt(now);
                } else if (readReceiptResponseRepository != null) {
                    long totalResponses = readReceiptResponseRepository.findByReceiptIdOrderByRespondedAtAsc(cleanReceiptId).size();
                    if (totalResponses >= intendedList.size()) {
                        receipt.setStatus("DECLINED");
                        receipt.setDeclinedReason(declinedMsg);
                        receipt.setRespondedAt(now);
                    }
                }
            }
            log.info("Read receipt {} DECLINED by authenticated recipient {} (userId={})",
                    cleanReceiptId, matchedRecipientEmail, responder.userId);
        } else {
            receipt.setStatus("READ");
            receipt.setRespondedAt(now);
            receipt.setRecipientUserAgent(userAgent);
            if (readReceiptResponseRepository != null) {
                List<ReadReceiptResponse> acceptedAll =
                        readReceiptResponseRepository.findByReceiptIdAndStatusOrderByRespondedAtAsc(cleanReceiptId, "READ");
                List<ReadReceiptRecipientInfo> acceptedInfos = toRecipientInfoList(acceptedAll);
                receipt.setAcceptedRecipients(acceptedInfos);
                if (!acceptedInfos.isEmpty()) {
                    receipt.setRecipientEmail(joinAcceptedEmails(acceptedInfos));
                } else {
                    receipt.setRecipientEmail(matchedRecipientEmail);
                }
            } else {
                receipt.setRecipientEmail(matchedRecipientEmail);
            }
            log.info("Read receipt {} ACCEPTED (status READ) by authenticated recipient {} (userId={})",
                    cleanReceiptId, matchedRecipientEmail, responder.userId);
        }

        return readReceiptRepository.save(receipt);
    }

    /**
     * Updates receipt status for unsupported client or processing failure.
     */
    @Transactional
    public ReadReceipt updateReceiptStatus(String receiptId, String newStatus, String reason) {
        ReadReceipt receipt = readReceiptRepository.findByReceiptId(receiptId)
                .orElseThrow(() -> new MailException("Read receipt not found for ID: " + receiptId));

        if (!"PENDING".equalsIgnoreCase(receipt.getStatus())) {
            throw new MailException("Read receipt has already been processed with status: " + receipt.getStatus());
        }

        String statusUpper = newStatus != null ? newStatus.trim().toUpperCase(Locale.ROOT) : "FAILED";
        if (!"UNSUPPORTED".equals(statusUpper) && !"FAILED".equals(statusUpper) && !"READ".equals(statusUpper) && !"DECLINED".equals(statusUpper)) {
            throw new MailException("Invalid status update: " + newStatus);
        }

        receipt.setStatus(statusUpper);
        receipt.setRespondedAt(LocalDateTime.now());
        if (reason != null) {
            receipt.setDeclinedReason(reason);
        }

        return readReceiptRepository.save(receipt);
    }

    /**
     * Retrieves receipt status for a business account sender.
     * Enforces ownership and business account eligibility.
     */
    public ReadReceipt getReceiptForSender(String receiptId, String senderIdentifier) {
        ResolvedIdentity sender = resolveAuthenticatedIdentity(senderIdentifier);
        if (!isBusinessAccount(senderIdentifier) && !isBusinessAccount(sender.primaryEmail)) {
            throw new MailException("Read receipt feature is only available to Business Accounts");
        }

        ReadReceipt receipt = readReceiptRepository.findByReceiptId(receiptId)
                .orElseThrow(() -> new MailException("Read receipt not found"));

        if (!isOwnedBySender(receipt, sender)) {
            throw new MailException("You are not authorized to view this read receipt");
        }

        populateAcceptedRecipientsOnReceipt(receipt);
        return receipt;
    }

    /**
     * Queries a receipt for a business sender by receiptId, sendId, or messageId (checking both clean and bracketed Message-ID).
     */
    public Optional<ReadReceipt> findReceiptForSender(String senderIdentifier, String receiptId, String sendId, String messageId) {
        ResolvedIdentity sender = resolveAuthenticatedIdentity(senderIdentifier);
        Optional<ReadReceipt> receiptOpt = Optional.empty();

        if (receiptId != null && !receiptId.trim().isEmpty()) {
            receiptOpt = readReceiptRepository.findByReceiptId(receiptId.trim())
                    .filter(r -> isOwnedBySender(r, sender));
        }

        if (receiptOpt.isEmpty() && sendId != null && !sendId.trim().isEmpty()) {
            for (String sEmail : sender.ownedEmails) {
                receiptOpt = readReceiptRepository.findFirstBySendIdAndSenderEmailIgnoreCase(sendId.trim(), sEmail);
                if (receiptOpt.isPresent()) break;
            }
            if (receiptOpt.isEmpty()) {
                receiptOpt = readReceiptRepository.findBySendId(sendId.trim())
                        .filter(r -> isOwnedBySender(r, sender));
            }
        }

        if (receiptOpt.isEmpty() && messageId != null && !messageId.trim().isEmpty()) {
            receiptOpt = findBySenderAndMessageId(sender, messageId);
        }

        receiptOpt.ifPresent(this::populateAcceptedRecipientsOnReceipt);
        return receiptOpt;
    }

    /**
     * Links messageId and sentUid after email is delivered via SMTP / IMAP.
     */
    @Transactional
    public void associateSentDetails(String receiptId, String messageId, String sentUid) {
        if (receiptId == null) return;
        readReceiptRepository.findByReceiptId(receiptId).ifPresent(receipt -> {
            if (messageId != null && !messageId.trim().isEmpty()) {
                receipt.setMessageId(messageId.trim());
            }
            if (sentUid != null && !sentUid.trim().isEmpty()) {
                receipt.setSentUid(sentUid.trim());
            }
            readReceiptRepository.save(receipt);
        });
    }

    /**
     * Enriches recipient's Inbox EmailDTO with receipt status scoped strictly to THIS recipient.
     */
    public void enrichEmailDtoWithReceipt(EmailDTO dto, String userEmail) {
        if (dto == null) return;
        String rId = dto.getReadReceiptId();
        if (rId == null || rId.trim().isEmpty()) return;

        readReceiptRepository.findByReceiptId(rId.trim()).ifPresent(receipt -> {
            dto.setReadReceiptRequested(true);
            dto.setReadReceiptSender(receipt.getSenderEmail());

            ResolvedIdentity recipientIdentity = resolveAuthenticatedIdentity(userEmail);

            // Check per-recipient response first so multi-recipient emails preserve each recipient's independent state
            ReadReceiptResponse myResponse = findResponseForIdentity(receipt.getReceiptId(), recipientIdentity);
            if (myResponse != null) {
                dto.setReadReceiptStatus(myResponse.getStatus());
                dto.setReadReceiptRecipient(myResponse.getRecipientEmail());
                dto.setReadReceiptRecipientName(myResponse.getRecipientName());
                if (myResponse.getRespondedAt() != null) {
                    dto.setReadReceiptRespondedAt(Date.from(myResponse.getRespondedAt().atZone(ZoneId.systemDefault()).toInstant()));
                }
                return;
            }

            List<String> intendedList = extractNormalizedEmails(
                    receipt.getIntendedRecipients() != null ? receipt.getIntendedRecipients() : receipt.getRecipientEmail());
            if (intendedList.size() > 1) {
                // Other recipients may have responded, but THIS recipient has not responded yet
                dto.setReadReceiptStatus("PENDING");
                dto.setReadReceiptRecipient(recipientIdentity.primaryEmail);
            } else {
                dto.setReadReceiptStatus(receipt.getStatus());
                dto.setReadReceiptRecipient(receipt.getRecipientEmail());
                if (receipt.getRespondedAt() != null) {
                    dto.setReadReceiptRespondedAt(Date.from(receipt.getRespondedAt().atZone(ZoneId.systemDefault()).toInstant()));
                }
            }
        });
    }

    /**
     * Enriches sender's Sent EmailDTO with receipt status strictly matched to this exact email & sender.
     * Never matches another sender's sentUid and never falls back to subject matching.
     */
    public void enrichSentEmailDtoWithReceipt(EmailDTO dto, String userEmail) {
        if (dto == null || userEmail == null || userEmail.trim().isEmpty()) return;

        ResolvedIdentity senderIdentity = resolveAuthenticatedIdentity(userEmail);
        if (!isBusinessAccount(userEmail) && !isBusinessAccount(senderIdentity.primaryEmail)) return;

        Optional<ReadReceipt> receiptOpt = Optional.empty();

        // 1. Primary authoritative match: X-BNX-Read-Receipt-Id header extracted from Sent MIME message
        if (dto.getReadReceiptId() != null && !dto.getReadReceiptId().trim().isEmpty()) {
            receiptOpt = readReceiptRepository.findByReceiptId(dto.getReadReceiptId().trim())
                    .filter(r -> isOwnedBySender(r, senderIdentity));
        }

        // 2. Secondary match: Message-ID (checking both clean and <...> forms) scoped to sender
        if (receiptOpt.isEmpty() && dto.getMessageId() != null && !dto.getMessageId().trim().isEmpty()) {
            receiptOpt = findBySenderAndMessageId(senderIdentity, dto.getMessageId());
        }

        // 3. Tertiary match: Sent IMAP UID strictly scoped to this sender
        if (receiptOpt.isEmpty() && dto.getUid() != null && !dto.getUid().trim().isEmpty()) {
            for (String sEmail : senderIdentity.ownedEmails) {
                receiptOpt = readReceiptRepository.findFirstBySenderEmailIgnoreCaseAndSentUidOrderByRequestedAtDesc(
                        sEmail, dto.getUid().trim());
                if (receiptOpt.isPresent()) break;
            }
        }

        // NOTE: Never fall back to subject matching — subject is non-unique and leaks unrelated recipients.
        receiptOpt.ifPresent(receipt -> applySenderReceiptToDto(dto, receipt));
    }

    private void applySenderReceiptToDto(EmailDTO dto, ReadReceipt receipt) {
        dto.setReadReceiptRequested(true);
        dto.setReadReceiptId(receipt.getReceiptId());
        dto.setReadReceiptSender(receipt.getSenderEmail());

        List<ReadReceiptResponse> acceptedResponses = readReceiptResponseRepository != null
                ? readReceiptResponseRepository.findByReceiptIdAndStatusOrderByRespondedAtAsc(receipt.getReceiptId(), "READ")
                : Collections.emptyList();

        if (!acceptedResponses.isEmpty()) {
            List<ReadReceiptRecipientInfo> infos = toRecipientInfoList(acceptedResponses);
            dto.setReadReceiptStatus("READ");
            dto.setReadReceiptAcceptedRecipients(infos);
            dto.setReadReceiptRecipient(joinAcceptedEmails(infos));
            dto.setReadReceiptRecipientName(joinAcceptedDisplayNames(infos));
            ReadReceiptResponse latest = acceptedResponses.get(acceptedResponses.size() - 1);
            if (latest.getRespondedAt() != null) {
                dto.setReadReceiptRespondedAt(Date.from(latest.getRespondedAt().atZone(ZoneId.systemDefault()).toInstant()));
            }
            return;
        }

        if ("READ".equalsIgnoreCase(receipt.getStatus())) {
            // Legacy single-recipient record without ReadReceiptResponse child row
            dto.setReadReceiptStatus("READ");
            dto.setReadReceiptRecipient(receipt.getRecipientEmail());
            if (receipt.getRespondedAt() != null) {
                dto.setReadReceiptRespondedAt(Date.from(receipt.getRespondedAt().atZone(ZoneId.systemDefault()).toInstant()));
            }
            return;
        }

        // PENDING, DECLINED, UNSUPPORTED, or FAILED: never expose a successful Read recipient email
        dto.setReadReceiptStatus(receipt.getStatus());
        dto.setReadReceiptRecipient(null);
        dto.setReadReceiptRecipientName(null);
        dto.setReadReceiptAcceptedRecipients(Collections.emptyList());
        if (receipt.getRespondedAt() != null && !"PENDING".equalsIgnoreCase(receipt.getStatus())) {
            dto.setReadReceiptRespondedAt(Date.from(receipt.getRespondedAt().atZone(ZoneId.systemDefault()).toInstant()));
        } else {
            dto.setReadReceiptRespondedAt(null);
        }
    }

    private void populateAcceptedRecipientsOnReceipt(ReadReceipt receipt) {
        if (receipt == null) return;
        if (readReceiptResponseRepository != null) {
            List<ReadReceiptResponse> accepted =
                    readReceiptResponseRepository.findByReceiptIdAndStatusOrderByRespondedAtAsc(receipt.getReceiptId(), "READ");
            if (!accepted.isEmpty()) {
                List<ReadReceiptRecipientInfo> infos = toRecipientInfoList(accepted);
                receipt.setAcceptedRecipients(infos);
                receipt.setRecipientEmail(joinAcceptedEmails(infos));
                receipt.setStatus("READ");
                ReadReceiptResponse latest = accepted.get(accepted.size() - 1);
                if (latest.getRespondedAt() != null) {
                    receipt.setRespondedAt(latest.getRespondedAt());
                }
                return;
            }
        }
        if ("DECLINED".equalsIgnoreCase(receipt.getStatus()) || "PENDING".equalsIgnoreCase(receipt.getStatus())) {
            receipt.setAcceptedRecipients(Collections.emptyList());
        }
    }

    private ReadReceiptResponse findResponseForIdentity(String receiptId, ResolvedIdentity identity) {
        if (readReceiptResponseRepository == null || receiptId == null || identity == null) return null;
        for (String email : identity.ownedEmails) {
            Optional<ReadReceiptResponse> resp =
                    readReceiptResponseRepository.findByReceiptIdAndRecipientEmailIgnoreCase(receiptId, email);
            if (resp.isPresent()) {
                return resp.get();
            }
        }
        return null;
    }

    private Optional<ReadReceipt> findBySenderAndMessageId(ResolvedIdentity sender, String rawMessageId) {
        String clean = cleanMessageId(rawMessageId);
        if (clean == null) return Optional.empty();
        String bracketed = "<" + clean + ">";

        for (String sEmail : sender.ownedEmails) {
            Optional<ReadReceipt> byClean =
                    readReceiptRepository.findFirstBySenderEmailIgnoreCaseAndMessageIdIgnoreCaseOrderByRequestedAtDesc(sEmail, clean);
            if (byClean.isPresent()) return byClean;

            Optional<ReadReceipt> byBracketed =
                    readReceiptRepository.findFirstBySenderEmailIgnoreCaseAndMessageIdIgnoreCaseOrderByRequestedAtDesc(sEmail, bracketed);
            if (byBracketed.isPresent()) return byBracketed;
        }
        return Optional.empty();
    }

    private boolean isOwnedBySender(ReadReceipt receipt, ResolvedIdentity sender) {
        if (receipt == null || sender == null) return false;
        String receiptSender = normalizeEmail(receipt.getSenderEmail());
        if (!receiptSender.isEmpty() && sender.ownedEmails.contains(receiptSender)) {
            return true;
        }
        return sender.userId != null && receipt.getSenderUserId() != null
                && sender.userId.equals(receipt.getSenderUserId());
    }

    private List<ReadReceiptRecipientInfo> toRecipientInfoList(List<ReadReceiptResponse> responses) {
        if (responses == null || responses.isEmpty()) return Collections.emptyList();
        List<ReadReceiptRecipientInfo> list = new ArrayList<>(responses.size());
        for (ReadReceiptResponse r : responses) {
            Date respondedDate = r.getRespondedAt() != null
                    ? Date.from(r.getRespondedAt().atZone(ZoneId.systemDefault()).toInstant())
                    : null;
            list.add(ReadReceiptRecipientInfo.builder()
                    .email(r.getRecipientEmail())
                    .name(r.getRecipientName())
                    .respondedAt(respondedDate)
                    .build());
        }
        return list;
    }

    private String joinAcceptedEmails(List<ReadReceiptRecipientInfo> infos) {
        List<String> emails = new ArrayList<>();
        for (ReadReceiptRecipientInfo info : infos) {
            if (info.getEmail() != null && !info.getEmail().isEmpty()) {
                emails.add(info.getEmail());
            }
        }
        return String.join(", ", emails);
    }

    private String joinAcceptedDisplayNames(List<ReadReceiptRecipientInfo> infos) {
        List<String> names = new ArrayList<>();
        for (ReadReceiptRecipientInfo info : infos) {
            if (info.getName() != null && !info.getName().trim().isEmpty()) {
                names.add(info.getName().trim());
            } else if (info.getEmail() != null && !info.getEmail().isEmpty()) {
                names.add(info.getEmail());
            }
        }
        return String.join(", ", names);
    }

    public Optional<ReadReceipt> findReceiptBySendId(String sendId) {
        if (sendId == null) return Optional.empty();
        return readReceiptRepository.findBySendId(sendId);
    }

    public Optional<ReadReceipt> findReceiptByMessageId(String messageId) {
        String clean = cleanMessageId(messageId);
        if (clean == null) return Optional.empty();
        return readReceiptRepository.findByMessageId(clean)
                .or(() -> readReceiptRepository.findByMessageId("<" + clean + ">"));
    }

    public Optional<ReadReceipt> findReceiptById(String receiptId) {
        if (receiptId == null) return Optional.empty();
        return readReceiptRepository.findByReceiptId(receiptId);
    }
}
