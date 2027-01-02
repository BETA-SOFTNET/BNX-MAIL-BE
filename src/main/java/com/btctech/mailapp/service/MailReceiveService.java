package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.StarredEmail;
import com.btctech.mailapp.entity.ImportantEmail;
import com.btctech.mailapp.entity.SnoozedEmail;
import com.btctech.mailapp.repository.StarredEmailRepository;
import com.btctech.mailapp.repository.ImportantEmailRepository;
import com.btctech.mailapp.repository.SnoozedEmailRepository;
import com.btctech.mailapp.repository.MailLabelMappingRepository;
import com.btctech.mailapp.entity.MailLabelMapping;


import com.btctech.mailapp.entity.BlockedContact;
import com.btctech.mailapp.repository.BlockedContactRepository;
import com.btctech.mailapp.entity.ProcessedEmail;
import com.btctech.mailapp.repository.ProcessedEmailRepository;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.HashSet;


import com.btctech.mailapp.dto.EmailDTO;
import com.btctech.mailapp.dto.FolderResult;
import com.btctech.mailapp.dto.SpamClassificationResult;
import com.btctech.mailapp.dto.StorageQuotaDTO;
import com.btctech.mailapp.exception.ImapConnectionLimitException;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.SenderReputationRepository;
import jakarta.mail.*;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import com.btctech.mailapp.dto.SendMailRequest;
import org.springframework.transaction.annotation.Transactional;
import jakarta.mail.internet.MimeMultipart;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.Collections;
import java.util.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

@Slf4j
@Service
@RequiredArgsConstructor
public class MailReceiveService {

    @Value("${mail.imap.host:localhost}")
    private String imapHost;

    @Value("${mail.imap.port:143}")
    private int imapPort;

    @Value("${mail.imap.protocol:imap}")
    private String imapProtocol;

    @Value("${mail.imap.ssl.enable:false}")
    private boolean imapSslEnable;

    @Value("${mail.imap.debug:false}")
    private boolean imapDebug;

    @Value("${mail.imap.max-connections-per-user:3}")
    private int maxConnectionsPerUser;

    @Value("${mail.imap.max-global-connections:24}")
    private int maxGlobalConnections;

    @Value("${mail.imap.acquire-timeout-ms:12000}")
    private long acquireTimeoutMs;

    private final StarredEmailRepository starredEmailRepository;
    private final ImportantEmailRepository importantEmailRepository;
    private final SmartImportanceService smartImportanceService;
    private final SnoozedEmailRepository snoozedEmailRepository;
    private final MailLabelMappingRepository labelMappingRepository;
    private final BlockedContactRepository blockedContactRepository;
    private final ProcessedEmailRepository processedEmailRepository;
    private final SpamClassifierService spamClassifierService;
    private final SenderReputationRepository senderReputationRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProfilePictureService profilePictureService;
    private final ReadReceiptService readReceiptService;
    private final Map<String, Long> lastProcessedUserTime = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<String> spamProcessingInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Semaphore> userImapSemaphores =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> userConnectionLimitCooldownUntil =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> activeConnectionsPerUser =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> peakConnectionsPerUser =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger activeImapConnections =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicInteger peakImapConnections =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Semaphore> globalImapSemaphoreRef =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * Bounded, AutoCloseable IMAP store lease enforcing per-user and global concurrency limits
     * strictly below Dovecot's mail_max_userip_connections=10 and guaranteeing closure of Store & Folders.
     */
    public static final class ManagedImapSession implements AutoCloseable {
        private final Store store;
        private final Runnable releaseAction;
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean(false);

        private ManagedImapSession(Store store, Runnable releaseAction) {
            this.store = store;
            this.releaseAction = releaseAction;
        }

        public Store getStore() {
            return store;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                if (store != null) {
                    try { store.close(); } catch (Exception ignored) {}
                }
            } finally {
                if (releaseAction != null) {
                    releaseAction.run();
                }
            }
        }
    }

    private java.util.concurrent.Semaphore getGlobalImapSemaphore() {
        java.util.concurrent.Semaphore current = globalImapSemaphoreRef.get();
        if (current == null) {
            int cap = Math.max(4, maxGlobalConnections > 0 ? maxGlobalConnections : 24);
            java.util.concurrent.Semaphore created = new java.util.concurrent.Semaphore(cap, true);
            if (globalImapSemaphoreRef.compareAndSet(null, created)) {
                return created;
            }
            return globalImapSemaphoreRef.get();
        }
        return current;
    }

    private int effectiveMaxConnectionsPerUser() {
        return Math.max(1, maxConnectionsPerUser > 0 ? maxConnectionsPerUser : 3);
    }

    private long effectiveAcquireTimeoutMs() {
        return Math.max(500L, acquireTimeoutMs > 0 ? acquireTimeoutMs : 12000L);
    }

    private static String normalizeUserKey(String email) {
        return email == null ? "_anonymous_" : email.trim().toLowerCase();
    }

    public int getActiveConnectionCount() {
        return activeImapConnections.get();
    }

    public int getPeakConnectionCount() {
        return peakImapConnections.get();
    }

    public int getActiveUserConnectionCount(String email) {
        var counter = activeConnectionsPerUser.get(normalizeUserKey(email));
        return counter != null ? counter.get() : 0;
    }

    public int getPeakUserConnectionCount(String email) {
        var counter = peakConnectionsPerUser.get(normalizeUserKey(email));
        return counter != null ? counter.get() : 0;
    }

    public void resetConnectionStatsForTest() {
        activeImapConnections.set(0);
        peakImapConnections.set(0);
        activeConnectionsPerUser.clear();
        peakConnectionsPerUser.clear();
        userConnectionLimitCooldownUntil.clear();
        userImapSemaphores.clear();
        globalImapSemaphoreRef.set(null);
        spamProcessingInFlight.clear();
        lastProcessedUserTime.clear();
    }

    private static boolean isConnectionLimitThrowable(Throwable t) {
        if (t == null) return false;
        if (t instanceof ImapConnectionLimitException) return true;
        String msg = t.getMessage() != null ? t.getMessage().toLowerCase() : "";
        if (msg.contains("mail_max_userip_connections")
                || msg.contains("maximum number of connections")
                || msg.contains("too many simultaneous connections")
                || msg.contains("too many connections")
                || msg.contains("imap_connection_limit")
                || (msg.contains("[unavailable]") && msg.contains("connection"))) {
            return true;
        }
        return t.getCause() != null && isConnectionLimitThrowable(t.getCause());
    }

    private MailException wrapMailException(String contextMessage, Throwable cause) {
        if (cause instanceof ImapConnectionLimitException limitEx) {
            return limitEx;
        }
        if (isConnectionLimitThrowable(cause)) {
            return new ImapConnectionLimitException(
                    contextMessage + ": " + (cause.getMessage() != null ? cause.getMessage() : "IMAP connection limit exceeded"),
                    cause);
        }
        String detail = cause != null && cause.getMessage() != null ? cause.getMessage() : "";
        if (contextMessage != null && !contextMessage.isEmpty() && !detail.isEmpty() && !contextMessage.endsWith(":")) {
            return new MailException(contextMessage + ": " + detail, cause);
        }
        return new MailException(contextMessage + (detail.isEmpty() ? "" : " " + detail), cause);
    }

    public ManagedImapSession openManagedSession(String email, String password) throws MessagingException {
        return openManagedSession(email, password, effectiveAcquireTimeoutMs());
    }

    public ManagedImapSession tryOpenBackgroundSession(String email, String password) throws MessagingException {
        // Background tasks should yield quickly if interactive traffic already occupies slots
        return openManagedSession(email, password, 300L);
    }

    private ManagedImapSession openManagedSession(String email, String password, long waitMs) throws MessagingException {
        String userKey = normalizeUserKey(email);
        long now = System.currentTimeMillis();
        Long cooldownUntil = userConnectionLimitCooldownUntil.get(userKey);
        if (cooldownUntil != null && now < cooldownUntil) {
            throw new ImapConnectionLimitException(
                    "[UNAVAILABLE] Mailbox connection limit cooldown active for " + userKey + ". Please retry shortly.");
        }

        java.util.concurrent.Semaphore globalSem = getGlobalImapSemaphore();
        java.util.concurrent.Semaphore userSem = userImapSemaphores.computeIfAbsent(
                userKey, k -> new java.util.concurrent.Semaphore(effectiveMaxConnectionsPerUser(), true));

        boolean acquiredGlobal = false;
        boolean acquiredUser = false;
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(50L, waitMs));

        try {
            long remGlobalMs = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            acquiredGlobal = globalSem.tryAcquire(remGlobalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!acquiredGlobal) {
                throw new ImapConnectionLimitException("Global IMAP connection pool saturated; please retry shortly.");
            }

            long remUserMs = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            acquiredUser = userSem.tryAcquire(remUserMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!acquiredUser) {
                throw new ImapConnectionLimitException(
                        "Per-account IMAP connection concurrency limit reached for " + userKey + "; please retry shortly.");
            }

            int globalCurrent = activeImapConnections.incrementAndGet();
            peakImapConnections.accumulateAndGet(globalCurrent, Math::max);
            int userCurrent = activeConnectionsPerUser
                    .computeIfAbsent(userKey, k -> new java.util.concurrent.atomic.AtomicInteger(0))
                    .incrementAndGet();
            peakConnectionsPerUser
                    .computeIfAbsent(userKey, k -> new java.util.concurrent.atomic.AtomicInteger(0))
                    .accumulateAndGet(userCurrent, Math::max);

            Store store = null;
            try {
                store = connect(email, password);
            } catch (Throwable connectErr) {
                activeImapConnections.decrementAndGet();
                activeConnectionsPerUser.get(userKey).decrementAndGet();
                if (store != null) {
                    try { store.close(); } catch (Exception ignored) {}
                }
                if (isConnectionLimitThrowable(connectErr)) {
                    // Brief 4-second server cooldown prevents slamming Dovecot immediately on mail_max_userip_connections
                    userConnectionLimitCooldownUntil.put(userKey, System.currentTimeMillis() + 4000L);
                    throw new ImapConnectionLimitException(connectErr.getMessage(), connectErr);
                }
                if (connectErr instanceof MessagingException me) {
                    throw me;
                }
                throw new MessagingException("IMAP connection failed: " + connectErr.getMessage(),
                        connectErr instanceof Exception ex ? ex : null);
            }

            userConnectionLimitCooldownUntil.remove(userKey);
            final java.util.concurrent.Semaphore userSemFinal = userSem;
            final java.util.concurrent.Semaphore globalSemFinal = globalSem;
            final String userKeyFinal = userKey;
            return new ManagedImapSession(store, () -> {
                try {
                    activeImapConnections.decrementAndGet();
                    var uc = activeConnectionsPerUser.get(userKeyFinal);
                    if (uc != null) {
                        uc.decrementAndGet();
                    }
                } finally {
                    userSemFinal.release();
                    globalSemFinal.release();
                }
            });
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (acquiredUser) userSem.release();
            if (acquiredGlobal) globalSem.release();
            throw new ImapConnectionLimitException("Interrupted while waiting for an IMAP connection slot.", ie);
        } catch (RuntimeException | MessagingException ex) {
            if (acquiredUser) {
                // Counter was not incremented if exception occurred before incrementAndGet; if connectErr block ran, it already decremented
                userSem.release();
            }
            if (acquiredGlobal) {
                globalSem.release();
            }
            throw ex;
        }
    }

    /**
     * Note: The release lambda only runs once inside ManagedImapSession.close(). If openRawStore fails BEFORE creating
     * ManagedImapSession, release permits in catch cleanly WITHOUT double-releasing after session creation!
     */
    private final java.util.concurrent.ExecutorService spamProcessingExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(2, new java.util.concurrent.ThreadFactory() {
                private final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger(1);
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "spam-processor-" + count.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });

    /**
     * Trigger asynchronous spam and inbox classification without blocking synchronous HTTP requests
     * or stacking duplicate background IMAP connections per user.
     */
    private void triggerAsyncSpamProcessing(String email, String password) {
        if (email == null || email.trim().isEmpty() || password == null || password.trim().isEmpty()) {
            return;
        }
        String cleanUser = email.trim().toLowerCase();
        Long cooldownUntil = userConnectionLimitCooldownUntil.get(cleanUser);
        if (cooldownUntil != null && System.currentTimeMillis() < cooldownUntil) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        Long lastRun = lastProcessedUserTime.get(cleanUser);
        // Throttle spam processing to at most once every 60 seconds per user
        if (lastRun != null && (nowMs - lastRun) < 60000L) {
            return;
        }
        if (!spamProcessingInFlight.add(cleanUser)) {
            return;
        }

        try {
            spamProcessingExecutor.submit(() -> {
                try (ManagedImapSession bgSession = tryOpenBackgroundSession(email, password)) {
                    processIncomingAndSpamEmails(bgSession.getStore(), email);
                } catch (Exception ex) {
                    log.debug("Async spam processing note for {}: {}", email, ex.getMessage());
                } finally {
                    spamProcessingInFlight.remove(cleanUser);
                }
            });
        } catch (Exception submitEx) {
            spamProcessingInFlight.remove(cleanUser);
        }
    }

    /**
     * Common method to fetch emails from a specific folder
     */
    private FolderResult getEmailsFromFolder(String email, String password, String folderName, int page, int limit) {
        log.info("Fetching messages from folder '{}' for: {}", folderName, email);

        int safePage = Math.max(1, page);
        int safeLimit = Math.max(1, limit);
        ManagedImapSession imapSession = null;
        Folder folder = null;

        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();

            Map<String, LocalDateTime> blockedMap = new HashMap<>();
            if ("INBOX".equalsIgnoreCase(folderName)) {
                blockedContactRepository.findByUserEmail(email).forEach(c ->
                    blockedMap.put(c.getBlockedEmail().toLowerCase(), c.getBlockedAt())
                );
            }

            String canonicalRole = resolveCanonicalRole(folderName);
            if (canonicalRole != null && !"INBOX".equalsIgnoreCase(canonicalRole)) {
                List<String> roleCandidates = resolveAllFoldersForRole(store, canonicalRole);
                List<String> nonEmptyFolders = inspectNonEmptyFolders(store, roleCandidates);
                if (nonEmptyFolders.isEmpty()) {
                    return new FolderResult(new ArrayList<>(), 0, 0);
                }

                // Multi-folder merge (or Spam deduplication across copies) ensures empty primary folders
                // or legacy prefixed folders (e.g. INBOX.Drafts / INBOX.Trash / INBOX.Archive) never hide old mail.
                if (nonEmptyFolders.size() > 1 || "Spam".equalsIgnoreCase(canonicalRole)) {
                    return fetchMergedFolderResult(store, email, canonicalRole, nonEmptyFolders, safePage, safeLimit, blockedMap);
                }

                folder = store.getFolder(nonEmptyFolders.get(0));
            } else {
                folder = store.getFolder(folderName);
            }

            log.info("Attempting to open folder: '{}' (Requested: '{}')", folder.getFullName(), folderName);
            
            if (!folder.exists()) {
                log.warn("⚠ FOLDER MISSING: '{}' does not exist for user {}. Returning empty list.", folder.getFullName(), email);
                return new FolderResult(new ArrayList<>(), 0);
            }
            
            folder.open(Folder.READ_ONLY);
            int messageCount = folder.getMessageCount();
            int unreadCount = 0;
            try {
                unreadCount = folder.getUnreadMessageCount();
            } catch (Exception ex) {
                log.debug("Could not get unread count for {}: {}", folder.getFullName(), ex.getMessage());
            }
            log.info("Successfully opened '{}'. Message count: {} (unread: {})", folder.getFullName(), messageCount, unreadCount);

            if (!(folder instanceof UIDFolder)) {
                log.error("Folder {} does not support UIDs, falling back to message numbers (NOT RECOMMENDED)", folder.getFullName());
            }

            UIDFolder uidFolder = (folder instanceof UIDFolder) ? (UIDFolder) folder : null;

            if (messageCount == 0) return new FolderResult(new ArrayList<>(), 0, unreadCount);

            int endIndex = messageCount - (safePage - 1) * safeLimit;
            int startIndex = Math.max(1, endIndex - safeLimit + 1);

            if (endIndex < 1) {
                return new FolderResult(new ArrayList<>(), messageCount, unreadCount);
            }

            List<EmailDTO> emails = fetchFolderMessages(folder, uidFolder, canonicalRole != null ? canonicalRole : folderName, email, startIndex, endIndex, blockedMap);

            if ("Drafts".equalsIgnoreCase(canonicalRole != null ? canonicalRole : folderName)) {
                emails = deduplicateDrafts(emails);
            }

            sortEmailsDescending(emails);

            return new FolderResult(emails, messageCount, unreadCount);

        } catch (MessagingException e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            // If the folder is missing or not found on the IMAP store (common for new accounts without Sent/Trash/Spam), return an empty list gracefully
            if (e instanceof FolderNotFoundException || msg.contains("does not exist") || msg.contains("Mailbox doesn't exist")) {
                log.warn("Folder '{}' does not exist for user {}: {}. Returning empty result.", folderName, email, msg);
                return new FolderResult(new ArrayList<>(), 0);
            }
            log.error("Failed to fetch folder {}: {}", folderName, e.getMessage(), e);
            throw wrapMailException("Failed to fetch " + folderName, e);
        } finally {
            cleanupManaged(imapSession, folder);
            // Trigger background spam classification only AFTER releasing our IMAP slot
            if ("INBOX".equalsIgnoreCase(folderName) || "Spam".equalsIgnoreCase(folderName)) {
                triggerAsyncSpamProcessing(email, password);
            }
        }
    }

    private String resolveCanonicalRole(String folderName) {
        if (folderName == null) return null;
        String trim = folderName.trim();
        if ("INBOX".equalsIgnoreCase(trim)) return "INBOX";
        if ("Sent".equalsIgnoreCase(trim)) return "Sent";
        if ("Trash".equalsIgnoreCase(trim)) return "Trash";
        if ("Spam".equalsIgnoreCase(trim)) return "Spam";
        if ("Snoozed".equalsIgnoreCase(trim)) return "Snoozed";
        if ("Archive".equalsIgnoreCase(trim)) return "Archive";
        if ("Drafts".equalsIgnoreCase(trim) || "Draft".equalsIgnoreCase(trim)) return "Drafts";
        return null;
    }

    private List<String> inspectNonEmptyFolders(Store store, List<String> candidateNames) {
        List<String> nonEmptyFolders = new ArrayList<>();
        if (store == null || candidateNames == null) return nonEmptyFolders;
        for (String candidateName : candidateNames) {
            try {
                Folder cand = store.getFolder(candidateName);
                if (cand != null && cand.exists() && cand.getMessageCount() > 0) {
                    nonEmptyFolders.add(candidateName);
                }
            } catch (Exception ex) {
                log.debug("Could not inspect folder '{}': {}", candidateName, ex.getMessage());
            }
        }
        return nonEmptyFolders;
    }

    private FolderResult fetchMergedFolderResult(
            Store store,
            String email,
            String canonicalRole,
            List<String> folderNames,
            int safePage,
            int safeLimit,
            Map<String, LocalDateTime> blockedMap) {
        boolean isSpam = "Spam".equalsIgnoreCase(canonicalRole);
        boolean isDrafts = "Drafts".equalsIgnoreCase(canonicalRole);

        List<EmailDTO> combined = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        int unreadCount = 0;

        for (String folderName : folderNames) {
            Folder f = null;
            try {
                f = store.getFolder(folderName);
                if (f == null || !f.exists()) continue;
                f.open(Folder.READ_ONLY);
                int count = f.getMessageCount();
                if (count <= 0) continue;

                UIDFolder uidFolder = (f instanceof UIDFolder) ? (UIDFolder) f : null;
                Message[] rawMsgs = f.getMessages(1, count);
                try {
                    FetchProfile fp = new FetchProfile();
                    fp.add(FetchProfile.Item.ENVELOPE);
                    fp.add(FetchProfile.Item.FLAGS);
                    fp.add(FetchProfile.Item.CONTENT_INFO);
                    if (uidFolder != null) fp.add(UIDFolder.FetchProfileItem.UID);
                    fp.add("Message-ID");
                    fp.add("Date");
                    f.fetch(rawMsgs, fp);
                } catch (Exception fetchEx) {
                    log.debug("FetchProfile prefetch note for {}: {}", folderName, fetchEx.getMessage());
                }

                for (int i = rawMsgs.length - 1; i >= 0; i--) {
                    try {
                        Message msg = rawMsgs[i];
                        if (msg.isExpunged() || msg.isSet(Flags.Flag.DELETED)) continue;
                        String subject = msg.getSubject();
                        if (subject != null && subject.toLowerCase().contains("[colab#")) continue;

                        if (isSpam) {
                            String spamKey = getMessageIdentifier(msg, email);
                            if (spamKey != null && !seenKeys.add("spam:" + spamKey)) {
                                continue;
                            }
                        } else {
                            String rawMsgId = extractMessageId(msg);
                            if (rawMsgId != null && !rawMsgId.isBlank() && !seenKeys.add("msg:" + rawMsgId.trim())) {
                                continue;
                            }
                        }

                        EmailDTO dto = convertToDTO(msg, uidFolder, email);
                        if (dto.getMessageId() != null && !dto.getMessageId().isBlank() && !"Spam".equalsIgnoreCase(canonicalRole)) {
                            // Ensure fallback non-Message-ID entries still remain distinct across folders by UID
                            if (extractMessageId(msg) == null) {
                                String locKey = "loc:" + folderName + ":" + dto.getUid();
                                if (!seenKeys.add(locKey)) continue;
                            }
                        }
                        if (!dto.isRead()) {
                            unreadCount++;
                        }
                        combined.add(dto);
                    } catch (Exception msgEx) {
                        log.warn("Failed to parse message in '{}': {}", folderName, msgEx.getMessage());
                    }
                }
            } catch (Exception ex) {
                log.warn("Failed to read {} folder '{}' for {}: {}", canonicalRole, folderName, email, ex.getMessage());
            } finally {
                if (f != null && f.isOpen()) {
                    try { f.close(false); } catch (Exception ignored) {}
                }
            }
        }

        if (isDrafts) {
            combined = deduplicateDrafts(combined);
            unreadCount = (int) combined.stream().filter(d -> !d.isRead()).count();
        }

        if (!isSpam) {
            sortEmailsDescending(combined);
        }

        int totalCount = combined.size();
        int startIdx = (safePage - 1) * safeLimit;
        if (startIdx >= totalCount) {
            return new FolderResult(new ArrayList<>(), totalCount, unreadCount);
        }
        int endIdx = Math.min(startIdx + safeLimit, totalCount);
        return new FolderResult(new ArrayList<>(combined.subList(startIdx, endIdx)), totalCount, unreadCount);
    }

    /**
     * Fetches and converts an inclusive IMAP sequence range [startIndex, endIndex] newest-first.
     */
    private List<EmailDTO> fetchFolderMessages(
            Folder folder,
            UIDFolder uidFolder,
            String folderName,
            String email,
            int startIndex,
            int endIndex,
            Map<String, LocalDateTime> blockedMap) throws MessagingException {
        Message[] messages = folder.getMessages(startIndex, endIndex);

        try {
            FetchProfile fp = new FetchProfile();
            fp.add(FetchProfile.Item.ENVELOPE);
            fp.add(FetchProfile.Item.FLAGS);
            fp.add(FetchProfile.Item.CONTENT_INFO);
            if (uidFolder != null) {
                fp.add(UIDFolder.FetchProfileItem.UID);
            }
            fp.add("Message-ID");
            fp.add("Date");
            folder.fetch(messages, fp);
        } catch (Exception fetchEx) {
            log.debug("FetchProfile prefetch note for {}: {}", folderName, fetchEx.getMessage());
        }

        List<EmailDTO> emails = new ArrayList<>();
        for (int i = messages.length - 1; i >= 0; i--) {
            try {
                Message msg = messages[i];
                if (msg.isExpunged() || msg.isSet(Flags.Flag.DELETED)) {
                    continue;
                }
                String subject = msg.getSubject();
                if (subject != null && subject.toLowerCase().contains("[colab#")) {
                    continue;
                }
                if ("INBOX".equalsIgnoreCase(folderName) && blockedMap != null && !blockedMap.isEmpty()) {
                    String fromRaw = safeExtractFromRaw(msg);
                    String cleanFrom = fromRaw != null ? extractEmailAddress(fromRaw) : null;
                    if (cleanFrom != null) {
                        String cleanLower = cleanFrom.toLowerCase();
                        if (blockedMap.containsKey(cleanLower)) {
                            LocalDateTime blockedAt = blockedMap.get(cleanLower);
                            java.util.Date sentDate = safeExtractSentDate(msg);
                            LocalDateTime msgTime = (sentDate != null) ?
                                    sentDate.toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime() :
                                    LocalDateTime.now();
                            if (!msgTime.isBefore(blockedAt)) {
                                continue;
                            }
                        }
                    }
                }
                emails.add(convertToDTO(msg, uidFolder, email));
            } catch (Exception e) {
                log.warn("Failed to parse message in {}: {}", folderName, e.getMessage());
            }
        }
        return emails;
    }

    /**
     * Sorts EmailDTOs chronologically descending (newest first), using UID as tiebreaker.
     */
    private void sortEmailsDescending(List<EmailDTO> emails) {
        if (emails == null || emails.size() <= 1) return;
        emails.sort((a, b) -> {
            java.util.Date dateA = a.getReceivedDate() != null ? a.getReceivedDate() : a.getSentDate();
            java.util.Date dateB = b.getReceivedDate() != null ? b.getReceivedDate() : b.getSentDate();
            if (dateA == null && dateB == null) return 0;
            if (dateA == null) return 1;
            if (dateB == null) return -1;
            int cmp = dateB.compareTo(dateA);
            if (cmp != 0) return cmp;
            if (a.getUid() != null && b.getUid() != null) {
                try {
                    long uidA = Long.parseLong(a.getUid());
                    long uidB = Long.parseLong(b.getUid());
                    return Long.compare(uidB, uidA);
                } catch (Exception ignored) {}
            }
            return 0;
        });
    }

    public FolderResult getInbox(String email, String password, int page, int limit) {
        return getEmailsFromFolder(email, password, "INBOX", page, limit);
    }

    public FolderResult getDrafts(String email, String password, int page, int limit) {
        return getEmailsFromFolder(email, password, "Drafts", page, limit);
    }

    private List<EmailDTO> deduplicateDrafts(List<EmailDTO> draftList) {
        if (draftList == null || draftList.size() <= 1) return draftList;
        List<EmailDTO> unique = new ArrayList<>();

        for (EmailDTO d : draftList) {
            String to = d.getTo() != null ? d.getTo().trim().toLowerCase() : "";
            String subj = d.getSubject() != null ? d.getSubject().trim().toLowerCase() : "";
            String bodySnippet = d.getBody() != null ? (d.getBody().length() > 100 ? d.getBody().substring(0, 100) : d.getBody()) : "";

            boolean isDuplicate = false;
            for (EmailDTO existing : unique) {
                String exTo = existing.getTo() != null ? existing.getTo().trim().toLowerCase() : "";
                String exSubj = existing.getSubject() != null ? existing.getSubject().trim().toLowerCase() : "";
                String exBodySnippet = existing.getBody() != null ? (existing.getBody().length() > 100 ? existing.getBody().substring(0, 100) : existing.getBody()) : "";
                if (to.equals(exTo) && subj.equals(exSubj) && bodySnippet.equals(exBodySnippet)) {
                    Date date1 = d.getSentDate() != null ? d.getSentDate() : d.getReceivedDate();
                    Date date2 = existing.getSentDate() != null ? existing.getSentDate() : existing.getReceivedDate();
                    if (date1 != null && date2 != null) {
                        long diffMs = Math.abs(date1.getTime() - date2.getTime());
                        if (diffMs < 300000L) { // within 5 minutes
                            isDuplicate = true;
                            if (d.isStarred() && !existing.isStarred()) {
                                existing.setStarred(true);
                            }
                            if (d.getLabels() != null && !d.getLabels().isEmpty()) {
                                if (existing.getLabels() == null) existing.setLabels(new ArrayList<>());
                                for (var lbl : d.getLabels()) {
                                    if (!existing.getLabels().contains(lbl)) existing.getLabels().add(lbl);
                                }
                            }
                            break;
                        }
                    } else {
                        isDuplicate = true;
                        break;
                    }
                }
            }

            if (!isDuplicate) {
                unique.add(d);
            }
        }
        return unique;
    }

    /**
     * Get user storage quota directly via doveadm command or IMAP quota
     */
    public StorageQuotaDTO getStorageQuota(String email, String password) {
        log.info("Fetching storage quota for user: {}", email);
        long usedBytes = 0;
        long limitBytes = 5368709120L; // 5 GB default

        try {
            // First try executing doveadm command with bounded timeout since backend runs on the same mail server
            ProcessBuilder pb = new ProcessBuilder("doveadm", "quota", "get", "-u", email);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream()));
            String line;
            boolean foundStorage = false;
            while ((line = reader.readLine()) != null) {
                // Example line: User quota STORAGE   689 5242880                                                                                     0
                if (line.contains("STORAGE")) {
                    String[] parts = line.trim().split("\\s+");
                    // parts: [User, quota, STORAGE, 689, 5242880, 0]
                    for (int i = 0; i < parts.length; i++) {
                        if ("STORAGE".equalsIgnoreCase(parts[i]) && i + 2 < parts.length) {
                            usedBytes = Long.parseLong(parts[i+1]) * 1024L; // doveadm returns KB
                            
                            // If limit is not "-", parse it
                            if (!"-".equals(parts[i+2])) {
                                limitBytes = Long.parseLong(parts[i+2]) * 1024L;
                            }
                            foundStorage = true;
                            break;
                        }
                    }
                }
            }
            boolean finished = process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                log.warn("doveadm command timed out after 3 seconds for user: {}", email);
            }

            if (!foundStorage) {
                // Fallback to IMAP QUOTA if doveadm fails or is not available
                try (ManagedImapSession imapSession = openManagedSession(email, password)) {
                    Store store = imapSession.getStore();
                    if (store instanceof com.sun.mail.imap.IMAPStore) {
                        com.sun.mail.imap.IMAPStore imapStore = (com.sun.mail.imap.IMAPStore) store;
                        Quota[] quotas = imapStore.getQuota("");
                        if (quotas != null) {
                            for (Quota q : quotas) {
                                if (q.resources != null) {
                                    for (Quota.Resource r : q.resources) {
                                        if ("STORAGE".equalsIgnoreCase(r.name)) {
                                            usedBytes = r.usage * 1024L;
                                            limitBytes = r.limit * 1024L;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (ImapConnectionLimitException limitEx) {
            throw limitEx;
        } catch (Exception e) {
            if (isConnectionLimitThrowable(e)) {
                throw wrapMailException("Failed to fetch storage quota", e);
            }
            log.error("Failed to fetch storage quota for {}: {}", email, e.getMessage());
        }

        double percentage = (limitBytes > 0) ? ((double) usedBytes / limitBytes) * 100.0 : 0;
        return StorageQuotaDTO.builder()
                .email(email)
                .storageUsed(usedBytes)
                .storageLimit(limitBytes)
                .storagePercentage(percentage)
                .build();
    }

    public EmailDTO saveDraftToIMAP(String email, String password, SendMailRequest request) {
        log.info("Saving draft to IMAP Drafts folder for {}", email);
        ManagedImapSession imapSession = null;
        Folder draftsFolder = null;

        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            String actualDraftsFolder = resolveDraftsFolderName(store);
            draftsFolder = store.getFolder(actualDraftsFolder);
            if (!draftsFolder.exists()) {
                draftsFolder.create(Folder.HOLDS_MESSAGES);
            }

            draftsFolder.open(Folder.READ_WRITE);

            Session session = Session.getInstance(new Properties());
            MimeMessage message = new MimeMessage(session);
            message.setFrom(new InternetAddress(email));

            if (request.getTo() != null && !request.getTo().trim().isEmpty()) {
                try {
                    message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(request.getTo().trim(), false));
                } catch (Exception ex) {
                    log.warn("Draft TO recipient non-standard: {}", request.getTo());
                }
            }
            if (request.getCc() != null && !request.getCc().trim().isEmpty()) {
                try {
                    message.setRecipients(Message.RecipientType.CC, InternetAddress.parse(request.getCc().trim(), false));
                } catch (Exception ex) {
                    log.warn("Draft CC recipient non-standard: {}", request.getCc());
                }
            }
            if (request.getBcc() != null && !request.getBcc().trim().isEmpty()) {
                try {
                    message.setRecipients(Message.RecipientType.BCC, InternetAddress.parse(request.getBcc().trim(), false));
                } catch (Exception ex) {
                    log.warn("Draft BCC recipient non-standard: {}", request.getBcc());
                }
            }

            message.setSubject(request.getSubject() != null ? request.getSubject() : "");

            if (request.getIsHtml() != null && request.getIsHtml()) {
                message.setContent(request.getBody(), "text/html; charset=utf-8");
            } else {
                message.setText(request.getBody() != null ? request.getBody() : "", "utf-8");
            }

            // Mark as Draft and Seen
            message.setFlag(Flags.Flag.DRAFT, true);
            message.setFlag(Flags.Flag.SEEN, true);
            message.saveChanges();

            draftsFolder.appendMessages(new Message[]{message});

            String newUidStr = null;
            EmailDTO dto = null;
            if (draftsFolder instanceof UIDFolder uidFolder) {
                int totalCount = draftsFolder.getMessageCount();
                if (totalCount > 0) {
                    Message lastMsg = draftsFolder.getMessage(totalCount);
                    newUidStr = String.valueOf(uidFolder.getUID(lastMsg));
                    dto = convertToDTO(lastMsg, uidFolder, email);
                }
            }

            // If updating an existing draft, migrate stars and labels and remove old message
            String existingUid = request.getUid();
            if (existingUid != null && !existingUid.trim().isEmpty() && !existingUid.equals(newUidStr)) {
                try {
                    long oldNumUid = Long.parseLong(existingUid.trim());
                    if (draftsFolder instanceof UIDFolder uidFolder) {
                        Message oldMsg = uidFolder.getMessageByUID(oldNumUid);
                        if (oldMsg != null) {
                            oldMsg.setFlag(Flags.Flag.DELETED, true);
                            log.info("Cleanly flagged previous draft UID {} as DELETED in {}", existingUid, actualDraftsFolder);
                        }
                    }

                    // Preserve starred status
                    List<StarredEmail> stars = starredEmailRepository.findByUserEmailAndUid(email, existingUid);
                    if (!stars.isEmpty() && newUidStr != null) {
                        for (StarredEmail star : stars) {
                            star.setUid(newUidStr);
                            star.setFolderName("Drafts");
                            starredEmailRepository.save(star);
                        }
                        if (dto != null) dto.setStarred(true);
                        log.info("Preserved STAR status from draft UID {} to new UID {}", existingUid, newUidStr);
                    }

                    // Preserve labels
                    List<MailLabelMapping> labels = labelMappingRepository.findByUserEmailAndEmailUid(email, existingUid);
                    if (!labels.isEmpty() && newUidStr != null) {
                        for (MailLabelMapping label : labels) {
                            label.setEmailUid(newUidStr);
                            label.setFolderName("Drafts");
                            labelMappingRepository.save(label);
                        }
                        if (dto != null) {
                            dto.setLabels(labels.stream().map(MailLabelMapping::getLabel).distinct().collect(java.util.stream.Collectors.toList()));
                        }
                        log.info("Preserved {} labels from draft UID {} to new UID {}", labels.size(), existingUid, newUidStr);
                    }
                } catch (Exception ex) {
                    log.warn("Error migrating old draft UID {}: {}", existingUid, ex.getMessage());
                }
            }

            // Expunge deleted old draft copies cleanly
            try {
                draftsFolder.expunge();
            } catch (Exception ex) {
                log.debug("Drafts expunge notice: {}", ex.getMessage());
            }

            log.info("✓ Draft message successfully saved to IMAP '{}' folder for {} (UID: {})", actualDraftsFolder, email, newUidStr);
            return dto != null ? dto : new EmailDTO();

        } catch (Exception e) {
            log.error("Failed to save draft to IMAP: {}", e.getMessage(), e);
            throw wrapMailException("Failed to save draft", e);
        } finally {
            cleanupManaged(imapSession, draftsFolder);
        }
    }

    public FolderResult getSent(String email, String password, int page, int limit) {
        log.info("Fetching messages from Sent folders for: {}", email);
        int safePage = Math.max(1, page);
        int safeLimit = Math.max(1, limit);
        ManagedImapSession imapSession = null;

        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            List<String> sentFolderNames = resolveAllSentFolderNames(store);
            List<String> nonEmptyFolders = inspectNonEmptyFolders(store, sentFolderNames);

            if (nonEmptyFolders.isEmpty()) {
                return new FolderResult(new ArrayList<>(), 0, 0);
            }

            // Fast path: single non-empty Sent folder uses direct IMAP range pagination
            if (nonEmptyFolders.size() == 1) {
                Folder single = null;
                try {
                    String singleName = nonEmptyFolders.get(0);
                    single = store.getFolder(singleName);
                    single.open(Folder.READ_ONLY);
                    int messageCount = single.getMessageCount();
                    if (messageCount == 0) {
                        return new FolderResult(new ArrayList<>(), 0, 0);
                    }
                    int endIndex = messageCount - (safePage - 1) * safeLimit;
                    int startIndex = Math.max(1, endIndex - safeLimit + 1);
                    if (endIndex < 1) {
                        return new FolderResult(new ArrayList<>(), messageCount, 0);
                    }
                    UIDFolder uidFolder = (single instanceof UIDFolder) ? (UIDFolder) single : null;
                    List<EmailDTO> emails = fetchFolderMessages(single, uidFolder, "Sent", email, startIndex, endIndex, null);
                    sortEmailsDescending(emails);
                    return new FolderResult(emails, messageCount, 0);
                } finally {
                    if (single != null && single.isOpen()) {
                        try { single.close(false); } catch (Exception ignored) {}
                    }
                }
            }

            // Multi-folder path: merge old and new Sent emails across legacy/primary Sent folders without duplicates
            FolderResult merged = fetchMergedFolderResult(store, email, "Sent", nonEmptyFolders, safePage, safeLimit, null);
            return new FolderResult(merged.getEmails(), merged.getTotalCount(), 0);
        } catch (MessagingException e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (e instanceof FolderNotFoundException || msg.contains("does not exist") || msg.contains("Mailbox doesn't exist")) {
                log.warn("Sent folder does not exist for user {}: {}. Returning empty result.", email, msg);
                return new FolderResult(new ArrayList<>(), 0);
            }
            log.error("Failed to fetch Sent folder for {}: {}", email, e.getMessage(), e);
            throw wrapMailException("Failed to fetch Sent", e);
        } finally {
            cleanupManaged(imapSession, null);
        }
    }

    public FolderResult getTrash(String email, String password, int page, int limit) {
        return getEmailsFromFolder(email, password, "Trash", page, limit);
    }

    public FolderResult getSpam(String email, String password, int page, int limit) {
        return getEmailsFromFolder(email, password, "Spam", page, limit);
    }

    public FolderResult getSnoozed(String email, String password, int page, int limit) {
        return getEmailsFromFolder(email, password, "Snoozed", page, limit);
    }

    public FolderResult getArchive(String email, String password, int page, int limit) {
        return getEmailsFromFolder(email, password, "Archive", page, limit);
    }

    /**
     * Retrieves all retained non-Trash, non-Spam emails across INBOX, Sent, Drafts, Archive, and Snoozed
     * (including legacy/prefixed variants) without duplicates and sorted newest-first.
     */
    public FolderResult getAllMail(String email, String password, int page, int limit) {
        log.info("Fetching All Mail across all retained folders for: {}", email);
        int safePage = Math.max(1, page);
        int safeLimit = Math.max(1, limit);
        ManagedImapSession imapSession = null;

        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            List<String> targetFolders = new ArrayList<>();
            Set<String> seenLower = new HashSet<>();

            if (seenLower.add("inbox")) {
                Folder inbox = store.getFolder("INBOX");
                if (inbox != null && inbox.exists() && inbox.getMessageCount() > 0) {
                    targetFolders.add("INBOX");
                }
            }
            for (String role : new String[]{"Sent", "Drafts", "Archive", "Snoozed"}) {
                for (String cand : resolveAllFoldersForRole(store, role)) {
                    if (seenLower.add(cand.toLowerCase())) {
                        try {
                            Folder f = store.getFolder(cand);
                            if (f != null && f.exists() && f.getMessageCount() > 0) {
                                targetFolders.add(cand);
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }

            if (targetFolders.isEmpty()) {
                return new FolderResult(new ArrayList<>(), 0, 0);
            }
            return fetchMergedFolderResult(store, email, "ALL_MAIL", targetFolders, safePage, safeLimit, null);
        } catch (MessagingException e) {
            log.error("Failed to fetch All Mail for {}: {}", email, e.getMessage(), e);
            throw wrapMailException("Failed to fetch All Mail", e);
        } finally {
            cleanupManaged(imapSession, null);
        }
    }

    public FolderResult getEmailsByCategory(String email, String password, String category, int page, int limit) {
        log.info("Fetching all historical emails for category '{}' for: {}", category, email);
        int safePage = Math.max(1, page);
        int safeLimit = Math.max(1, limit);
        ManagedImapSession imapSession = null;
        Folder inbox = null;

        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            inbox = store.getFolder("INBOX");
            if (inbox == null || !inbox.exists()) {
                return new FolderResult(new ArrayList<>(), 0, 0);
            }
            inbox.open(Folder.READ_ONLY);
            int messageCount = inbox.getMessageCount();
            if (messageCount <= 0) {
                return new FolderResult(new ArrayList<>(), 0, 0);
            }

            UIDFolder uidFolder = (inbox instanceof UIDFolder) ? (UIDFolder) inbox : null;
            Map<String, LocalDateTime> blockedMap = new HashMap<>();
            blockedContactRepository.findByUserEmail(email).forEach(c ->
                blockedMap.put(c.getBlockedEmail().toLowerCase(), c.getBlockedAt())
            );

            Message[] allMsgs = inbox.getMessages(1, messageCount);
            try {
                FetchProfile fp = new FetchProfile();
                fp.add(FetchProfile.Item.ENVELOPE);
                fp.add(FetchProfile.Item.FLAGS);
                fp.add(FetchProfile.Item.CONTENT_INFO);
                if (uidFolder != null) fp.add(UIDFolder.FetchProfileItem.UID);
                fp.add("Message-ID");
                fp.add("Date");
                inbox.fetch(allMsgs, fp);
            } catch (Exception fetchEx) {
                log.debug("FetchProfile prefetch note in category '{}': {}", category, fetchEx.getMessage());
            }

            List<EmailDTO> matching = new ArrayList<>();
            int unreadMatching = 0;
            boolean wantUnread = "UNREAD".equalsIgnoreCase(category);

            for (int i = allMsgs.length - 1; i >= 0; i--) {
                try {
                    Message msg = allMsgs[i];
                    if (msg.isExpunged() || msg.isSet(Flags.Flag.DELETED)) continue;
                    String subject = msg.getSubject();
                    if (subject != null && subject.toLowerCase().contains("[colab#")) continue;

                    if (blockedMap != null && !blockedMap.isEmpty()) {
                        String fromRaw = safeExtractFromRaw(msg);
                        String cleanFrom = fromRaw != null ? extractEmailAddress(fromRaw) : null;
                        if (cleanFrom != null && blockedMap.containsKey(cleanFrom.toLowerCase())) {
                            LocalDateTime blockedAt = blockedMap.get(cleanFrom.toLowerCase());
                            java.util.Date sentDate = safeExtractSentDate(msg);
                            LocalDateTime msgTime = (sentDate != null)
                                ? sentDate.toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime()
                                : LocalDateTime.now();
                            if (!msgTime.isBefore(blockedAt)) continue;
                        }
                    }

                    if (wantUnread) {
                        if (msg.isSet(Flags.Flag.SEEN)) continue;
                    } else {
                        String msgCat = categorizeEmail(msg, email);
                        if (!category.equalsIgnoreCase(msgCat)) continue;
                    }

                    EmailDTO dto = convertToDTO(msg, uidFolder, email);
                    if (!dto.isRead()) unreadMatching++;
                    matching.add(dto);
                } catch (Exception msgEx) {
                    log.debug("Skipped message while scanning category '{}': {}", category, msgEx.getMessage());
                }
            }

            sortEmailsDescending(matching);
            int totalCount = matching.size();
            int startIndex = (safePage - 1) * safeLimit;
            if (startIndex >= totalCount) {
                return new FolderResult(new ArrayList<>(), totalCount, unreadMatching);
            }
            int endIndex = Math.min(startIndex + safeLimit, totalCount);
            return new FolderResult(new ArrayList<>(matching.subList(startIndex, endIndex)), totalCount, unreadMatching);
        } catch (MessagingException e) {
            log.error("Failed to fetch category '{}' for {}: {}", category, email, e.getMessage(), e);
            throw wrapMailException("Failed to fetch category " + category, e);
        } finally {
            cleanupManaged(imapSession, inbox);
        }
    }

    private List<String> buildLookupFolderCandidates(Store store, String recordedFolder) throws MessagingException {
        List<String> candidates = new ArrayList<>();
        Set<String> seenLower = new HashSet<>();

        String normRecorded = getStaticNormalizedFolderName(recordedFolder);
        if (recordedFolder != null && !recordedFolder.isBlank()) {
            String upper = recordedFolder.toUpperCase();
            if (!upper.contains("STARRED") && !upper.contains("IMPORTANT") && !upper.contains("ALLMAIL") && !upper.contains("ALL-MAIL") && !upper.contains("LABEL")) {
                if (!"INBOX".equalsIgnoreCase(normRecorded)) {
                    for (String roleVariant : resolveAllFoldersForRole(store, normRecorded)) {
                        if (seenLower.add(roleVariant.toLowerCase())) {
                            candidates.add(roleVariant);
                        }
                    }
                }
                if (seenLower.add(recordedFolder.toLowerCase())) {
                    candidates.add(recordedFolder);
                }
            }
        }

        if (seenLower.add("inbox")) {
            candidates.add("INBOX");
        }
        for (String role : new String[]{"Sent", "Drafts", "Archive", "Snoozed"}) {
            for (String fName : resolveAllFoldersForRole(store, role)) {
                if (seenLower.add(fName.toLowerCase())) {
                    candidates.add(fName);
                }
            }
        }
        return candidates;
    }

    private Message findMessageAcrossCandidates(
            Store store,
            Map<String, Folder> openFolders,
            long numericUid,
            List<String> candidates) {
        for (String candidate : candidates) {
            if (candidate == null) continue;
            String upper = candidate.toUpperCase();
            if (upper.contains("STARRED") || upper.contains("IMPORTANT") || upper.contains("ALLMAIL") || upper.contains("ALL-MAIL") || upper.contains("LABEL")) {
                continue;
            }
            try {
                Folder f = openFolders.get(candidate);
                if (f == null && !openFolders.containsKey(candidate)) {
                    Folder raw = store.getFolder(candidate);
                    if (raw != null && raw.exists()) {
                        if (!raw.isOpen()) raw.open(Folder.READ_ONLY);
                        f = raw;
                    }
                    openFolders.put(candidate, f);
                }
                if (f instanceof UIDFolder uidFolder) {
                    Message msg = uidFolder.getMessageByUID(numericUid);
                    if (msg != null && !msg.isExpunged() && !msg.isSet(Flags.Flag.DELETED)) {
                        return msg;
                    }
                }
            } catch (Exception e) {
                log.debug("Failed candidate {} for email UID {}: {}", candidate, numericUid, e.getMessage());
            }
        }
        return null;
    }

    private void closeCachedFolders(Map<String, Folder> openFolders) {
        if (openFolders == null) return;
        for (Folder f : openFolders.values()) {
            if (f != null && f.isOpen()) {
                try { f.close(false); } catch (Exception ignored) {}
            }
        }
    }

    public FolderResult getEmailsByLabel(String email, String password, Long labelId, int page, int limit) {
        log.info("Fetching emails for label ID {} for: {}", labelId, email);
        int safePage = Math.max(1, page);
        int safeLimit = Math.max(1, limit);

        List<MailLabelMapping> mappings = labelMappingRepository.findByUserEmailAndLabelId(email, labelId);
        if (mappings.isEmpty()) return new FolderResult(new ArrayList<>(), 0);

        // Deduplicate by normalized folder + UID so identically numbered UIDs in different folders are preserved
        Map<String, MailLabelMapping> uniqueMappings = new java.util.LinkedHashMap<>();
        mappings.sort((a, b) -> Long.compare(
                b.getId() != null ? b.getId() : 0L,
                a.getId() != null ? a.getId() : 0L));
        for (MailLabelMapping m : mappings) {
            if (m.getEmailUid() == null) continue;
            String key = getStaticNormalizedFolderName(m.getFolderName()) + ":" + m.getEmailUid();
            uniqueMappings.putIfAbsent(key, m);
        }

        ManagedImapSession imapSession = null;
        Map<String, Folder> openFolders = new HashMap<>();
        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            List<EmailDTO> labeledEmails = new ArrayList<>();
            Set<String> seenFolderUids = new HashSet<>();

            for (MailLabelMapping mapping : uniqueMappings.values()) {
                try {
                    long numericUid = Long.parseLong(mapping.getEmailUid().trim());
                    List<String> candidates = buildLookupFolderCandidates(store, mapping.getFolderName());
                    Message msg = findMessageAcrossCandidates(store, openFolders, numericUid, candidates);
                    if (msg != null) {
                        Folder msgFolder = msg.getFolder();
                        UIDFolder uidFolder = (msgFolder instanceof UIDFolder) ? (UIDFolder) msgFolder : null;
                        String folderKey = getStaticNormalizedFolderName(msgFolder != null ? msgFolder.getFullName() : mapping.getFolderName()) + ":" + numericUid;
                        if (seenFolderUids.add(folderKey)) {
                            labeledEmails.add(convertToDTO(msg, uidFolder, email));
                        }
                    }
                } catch (Exception e) {
                    log.warn("Failed to fetch labeled email for UID {}: {}", mapping.getEmailUid(), e.getMessage());
                }
            }

            sortEmailsDescending(labeledEmails);
            int totalCount = labeledEmails.size();
            int startIndex = (safePage - 1) * safeLimit;
            if (startIndex >= totalCount) {
                return new FolderResult(new ArrayList<>(), totalCount);
            }
            int endIndex = Math.min(startIndex + safeLimit, totalCount);
            return new FolderResult(new ArrayList<>(labeledEmails.subList(startIndex, endIndex)), totalCount);
        } catch (jakarta.mail.MessagingException e) {
            log.error("Failed to connect for labeled emails: {}", e.getMessage());
            throw wrapMailException("Failed to fetch labeled emails", e);
        } finally {
            closeCachedFolders(openFolders);
            cleanupManaged(imapSession, null);
        }
    }

    public FolderResult getStarred(String email, String password, int page, int limit) {
        log.info("Fetching starred emails for: {}", email);
        int safePage = Math.max(1, page);
        int safeLimit = Math.max(1, limit);

        List<StarredEmail> starredMappings = starredEmailRepository.findByUserEmail(email);
        if (starredMappings.isEmpty()) return new FolderResult(new ArrayList<>(), 0);

        starredMappings.sort((a, b) -> {
            if (a.getStarredAt() != null && b.getStarredAt() != null) {
                int cmp = b.getStarredAt().compareTo(a.getStarredAt());
                if (cmp != 0) return cmp;
            } else if (a.getStarredAt() != null) {
                return -1;
            } else if (b.getStarredAt() != null) {
                return 1;
            }
            if (a.getId() != null && b.getId() != null) {
                return b.getId().compareTo(a.getId());
            }
            return 0;
        });

        Map<String, StarredEmail> uniqueMappings = new java.util.LinkedHashMap<>();
        for (StarredEmail s : starredMappings) {
            if (s.getUid() == null) continue;
            String key = getStaticNormalizedFolderName(s.getFolderName()) + ":" + s.getUid();
            uniqueMappings.putIfAbsent(key, s);
        }

        ManagedImapSession imapSession = null;
        Map<String, Folder> openFolders = new HashMap<>();
        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            List<EmailDTO> starredEmails = new ArrayList<>();
            Set<String> seenFolderUids = new HashSet<>();

            for (StarredEmail mapping : uniqueMappings.values()) {
                try {
                    long numericUid = Long.parseLong(mapping.getUid().trim());
                    List<String> candidates = buildLookupFolderCandidates(store, mapping.getFolderName());
                    Message msg = findMessageAcrossCandidates(store, openFolders, numericUid, candidates);
                    if (msg != null) {
                        Folder msgFolder = msg.getFolder();
                        UIDFolder uidFolder = (msgFolder instanceof UIDFolder) ? (UIDFolder) msgFolder : null;
                        String folderKey = getStaticNormalizedFolderName(msgFolder != null ? msgFolder.getFullName() : mapping.getFolderName()) + ":" + numericUid;
                        if (seenFolderUids.add(folderKey)) {
                            EmailDTO dto = convertToDTO(msg, uidFolder, email);
                            dto.setStarred(true);
                            starredEmails.add(dto);
                        }
                    }
                } catch (Exception e) {
                    log.warn("Failed to fetch starred email for UID {}: {}", mapping.getUid(), e.getMessage());
                }
            }

            sortEmailsDescending(starredEmails);
            int totalCount = starredEmails.size();
            int startIndex = (safePage - 1) * safeLimit;
            if (startIndex >= totalCount) {
                return new FolderResult(new ArrayList<>(), totalCount);
            }
            int endIndex = Math.min(startIndex + safeLimit, totalCount);
            return new FolderResult(new ArrayList<>(starredEmails.subList(startIndex, endIndex)), totalCount);
        } catch (MessagingException e) {
            log.error("Failed to connect for starred emails: {}", e.getMessage());
            throw wrapMailException("Failed to fetch starred emails", e);
        } finally {
            closeCachedFolders(openFolders);
            cleanupManaged(imapSession, null);
        }
    }

    @Transactional
    public void toggleStar(String email, String password, String folderName, String uid) {
        log.info("Toggling star for email UID {} in folder {} from local DB mapping", uid, folderName);
        String resolvedFolder = getStaticNormalizedFolderName(folderName);
        if (resolvedFolder.toUpperCase().contains("STARRED") || resolvedFolder.toUpperCase().contains("ALLMAIL") || resolvedFolder.toUpperCase().contains("ALL-MAIL") || resolvedFolder.toUpperCase().contains("LABEL")) {
            resolvedFolder = "INBOX";
        }

        List<StarredEmail> allWithUid = starredEmailRepository.findByUserEmailAndUid(email, uid);
        List<StarredEmail> matchingFolderStars = new ArrayList<>();
        for (StarredEmail s : allWithUid) {
            if (s.getFolderName() == null || getStaticNormalizedFolderName(s.getFolderName()).equalsIgnoreCase(resolvedFolder)) {
                matchingFolderStars.add(s);
            }
        }

        if (!matchingFolderStars.isEmpty()) {
            starredEmailRepository.deleteAll(matchingFolderStars);
            log.info("Successfully UNSTARRED UID {} in {}", uid, resolvedFolder);
        } else {
            StarredEmail star = StarredEmail.builder()
                .userEmail(email)
                .uid(uid)
                .folderName(resolvedFolder)
                .starredAt(java.time.LocalDateTime.now())
                .build();
            starredEmailRepository.save(star);
            log.info("Successfully STARRED UID {} in {}", uid, resolvedFolder);
        }
    }

    public FolderResult getImportant(String email, String password, int page, int limit) {
        log.info("Fetching important emails for: {}", email);
        int safePage = Math.max(1, page);
        int safeLimit = Math.max(1, limit);

        List<ImportantEmail> importantMappings = importantEmailRepository.findByUserEmailAndIsImportantTrue(email);
        if (importantMappings.isEmpty()) return new FolderResult(new ArrayList<>(), 0);

        // Deduplicate mappings by (normalizedFolder + UID) so identically numbered UIDs in different folders are preserved
        java.util.Map<String, ImportantEmail> uniqueMappingsByFolderUid = new java.util.LinkedHashMap<>();
        importantMappings.sort((a, b) -> {
            LocalDateTime timeA = a.getUpdatedAt() != null ? a.getUpdatedAt() : a.getCreatedAt();
            LocalDateTime timeB = b.getUpdatedAt() != null ? b.getUpdatedAt() : b.getCreatedAt();
            if (timeA != null && timeB != null) {
                int cmp = timeB.compareTo(timeA);
                if (cmp != 0) return cmp;
            } else if (timeA != null) {
                return -1;
            } else if (timeB != null) {
                return 1;
            }
            if (a.getId() != null && b.getId() != null) {
                return b.getId().compareTo(a.getId());
            }
            return 0;
        });

        for (ImportantEmail m : importantMappings) {
            if (m.getUid() == null) continue;
            String key = getStaticNormalizedFolderName(m.getFolderName()) + ":" + m.getUid();
            uniqueMappingsByFolderUid.putIfAbsent(key, m);
        }

        ManagedImapSession imapSession = null;
        Map<String, Folder> openFolders = new HashMap<>();
        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            List<EmailDTO> importantEmails = new ArrayList<>();
            Set<String> seenFolderUids = new HashSet<>();

            for (ImportantEmail mapping : uniqueMappingsByFolderUid.values()) {
                try {
                    long numericUid = Long.parseLong(mapping.getUid().trim());
                    List<String> candidates = buildLookupFolderCandidates(store, mapping.getFolderName());
                    Message msg = findMessageAcrossCandidates(store, openFolders, numericUid, candidates);
                    if (msg != null) {
                        Folder msgFolder = msg.getFolder();
                        UIDFolder uidFolder = (msgFolder instanceof UIDFolder) ? (UIDFolder) msgFolder : null;
                        String folderKey = getStaticNormalizedFolderName(msgFolder != null ? msgFolder.getFullName() : mapping.getFolderName()) + ":" + numericUid;
                        if (seenFolderUids.add(folderKey)) {
                            EmailDTO dto = convertToDTO(msg, uidFolder, email);
                            dto.setImportant(true);
                            if (mapping.getScore() != null) {
                                dto.setImportanceScore(mapping.getScore());
                            }
                            importantEmails.add(dto);
                        }
                    }
                } catch (Exception e) {
                    log.warn("Failed to fetch important email for UID {}: {}", mapping.getUid(), e.getMessage());
                }
            }

            sortEmailsDescending(importantEmails);
            int totalCount = importantEmails.size();
            int startIndex = (safePage - 1) * safeLimit;
            if (startIndex >= totalCount) {
                return new FolderResult(new ArrayList<>(), totalCount);
            }
            int endIndex = Math.min(startIndex + safeLimit, totalCount);
            return new FolderResult(new ArrayList<>(importantEmails.subList(startIndex, endIndex)), totalCount);
        } catch (MessagingException e) {
            log.error("Failed to connect for important emails: {}", e.getMessage());
            throw wrapMailException("Failed to fetch important emails", e);
        } finally {
            closeCachedFolders(openFolders);
            cleanupManaged(imapSession, null);
        }
    }

    @Transactional
    public boolean toggleImportant(String email, String password, String folderName, String uid, Boolean requestedStatus) {
        log.info("Toggling important for email UID {} in folder {} for {}. Requested status: {}", uid, folderName, email, requestedStatus);
        if (requestedStatus != null) {
            return smartImportanceService.setManualImportance(email, uid, folderName, requestedStatus);
        } else {
            return smartImportanceService.toggleManualImportance(email, uid, folderName);
        }
    }

    public void moveToTrash(String email, String password, String sourceFolderName, String uid) {
        log.info("Moving email UID {} from {} to Trash for {}", uid, sourceFolderName, email);
        moveMessage(email, password, sourceFolderName, uid, "Trash");
    }

    public void markAsSpam(String email, String password, String sourceFolderName, String uid) {
        log.info("Marking email UID {} from {} as SPAM for {}", uid, sourceFolderName, email);
        moveMessage(email, password, sourceFolderName, uid, "Spam");
    }

    public void archiveEmail(String email, String password, String sourceFolder, String uid) {
        log.info("Archiving email UID {} from {} to Archive for {}", uid, sourceFolder, email);
        moveMessage(email, password, sourceFolder, uid, "Archive");
    }

    public void unarchiveEmail(String email, String password, String uid) {
        log.info("Unarchiving email UID {} from Archive to Inbox for {}", uid, email);
        restoreFromFolder(email, password, uid, "Archive");
    }

    private String resolveActualSourceFolderForMove(String email, String sourceFolder, String uid) {
        if (sourceFolder == null || sourceFolder.isBlank()) {
            return "INBOX";
        }
        String upper = sourceFolder.trim().toUpperCase();
        if (upper.contains("STARRED")) {
            var list = starredEmailRepository.findByUserEmailAndUid(email, uid);
            if (!list.isEmpty() && list.get(0).getFolderName() != null && !list.get(0).getFolderName().isBlank()) {
                return getStaticNormalizedFolderName(list.get(0).getFolderName());
            }
            return "INBOX";
        }
        if (upper.contains("IMPORTANT")) {
            var list = importantEmailRepository.findByUserEmailAndUid(email, uid);
            if (!list.isEmpty() && list.get(0).getFolderName() != null && !list.get(0).getFolderName().isBlank()) {
                return getStaticNormalizedFolderName(list.get(0).getFolderName());
            }
            return "INBOX";
        }
        if (upper.contains("ALLMAIL") || upper.contains("ALL-MAIL")) {
            return "INBOX";
        }
        if (upper.contains("LABEL")) {
            var list = labelMappingRepository.findByUserEmailAndEmailUid(email, uid);
            if (!list.isEmpty() && list.get(0).getFolderName() != null && !list.get(0).getFolderName().isBlank()) {
                return getStaticNormalizedFolderName(list.get(0).getFolderName());
            }
            return "INBOX";
        }
        return getStaticNormalizedFolderName(sourceFolder);
    }

    @Transactional
    public void snoozeEmail(String email, String password, String sourceFolder, String uid, java.time.LocalDateTime wakeUpAt) {
        log.info("Snoozing email UID {} from {} until {} UTC", uid, sourceFolder, wakeUpAt);

        String normalizedSource = getStaticNormalizedFolderName(sourceFolder);
        if ("Snoozed".equalsIgnoreCase(normalizedSource)) {
            List<SnoozedEmail> existing = snoozedEmailRepository.findByUserEmailAndUid(email, uid);
            String originalFolder = existing.stream()
                    .map(SnoozedEmail::getOriginalFolderName)
                    .filter(f -> f != null && !f.isBlank()
                            && !"Snoozed".equalsIgnoreCase(getStaticNormalizedFolderName(f))
                            && !f.toUpperCase().contains("STARRED"))
                    .findFirst()
                    .orElse("INBOX");
            if (!existing.isEmpty()) {
                SnoozedEmail record = existing.get(0);
                record.setWakeUpAt(wakeUpAt);
                record.setOriginalFolderName(originalFolder);
                record.setProcessed(false);
                snoozedEmailRepository.save(record);
                if (existing.size() > 1) {
                    snoozedEmailRepository.deleteAll(existing.subList(1, existing.size()));
                }
                snoozedEmailRepository.flush();
                return;
            }
            sourceFolder = originalFolder;
        }

        String actualOriginalFolder = resolveActualSourceFolderForMove(email, sourceFolder, uid);
        String newUid = moveMessage(email, password, actualOriginalFolder, uid, "Snoozed");

        List<SnoozedEmail> staleNew = snoozedEmailRepository.findByUserEmailAndUid(email, newUid);
        if (!staleNew.isEmpty()) {
            snoozedEmailRepository.deleteAll(staleNew);
        }
        if (!newUid.equals(uid)) {
            List<SnoozedEmail> staleOld = snoozedEmailRepository.findByUserEmailAndUid(email, uid);
            if (!staleOld.isEmpty()) {
                snoozedEmailRepository.deleteAll(staleOld);
            }
        }

        SnoozedEmail snooze = SnoozedEmail.builder()
            .userEmail(email)
            .uid(newUid)
            .originalFolderName(actualOriginalFolder)
            .wakeUpAt(wakeUpAt)
            .processed(false)
            .build();

        snoozedEmailRepository.saveAndFlush(snooze);
    }

    @Transactional
    public void unsnoozeEmail(String email, String password, String uid) {
        log.info("Unsnoozing email UID {} for {}", uid, email);

        List<SnoozedEmail> snoozedRecords = snoozedEmailRepository.findByUserEmailAndUid(email, uid);
        String originalFolder = snoozedRecords.stream()
                .map(SnoozedEmail::getOriginalFolderName)
                .filter(f -> f != null && !f.isBlank()
                        && !"Snoozed".equalsIgnoreCase(getStaticNormalizedFolderName(f))
                        && !f.toUpperCase().contains("STARRED")
                        && !f.toUpperCase().contains("ALLMAIL")
                        && !f.toUpperCase().contains("ALL-MAIL")
                        && !f.toUpperCase().contains("LABEL"))
                .findFirst()
                .orElse(null);

        if (originalFolder != null && !"INBOX".equalsIgnoreCase(originalFolder)) {
            moveMessage(email, password, "Snoozed", uid, originalFolder);
        } else {
            restoreFromFolder(email, password, uid, "Snoozed", originalFolder != null);
        }

        if (!snoozedRecords.isEmpty()) {
            snoozedEmailRepository.deleteAll(snoozedRecords);
            snoozedEmailRepository.flush();
            log.info("Cleared {} snooze record(s) from database for UID {} ({})", snoozedRecords.size(), uid, email);
        } else {
            log.debug("No snoozed_emails DB record found for UID {} ({}) during unsnooze", uid, email);
        }
    }


    public String moveMessage(String email, String password, String sourceFolderName, String uid, String targetFolderAlias) {
        synchronized (email.intern()) {
            ManagedImapSession imapSession = null;
            Folder source = null;
            Folder target = null;
            String resultingUid = uid;

            try {
                imapSession = openManagedSession(email, password);
                Store store = imapSession.getStore();

                String resolvedTargetFolderName;
                if ("Trash".equalsIgnoreCase(targetFolderAlias)) {
                    resolvedTargetFolderName = resolveTrashFolderName(store);
                } else if ("Spam".equalsIgnoreCase(targetFolderAlias)) {
                    resolvedTargetFolderName = resolveSpamFolderName(store);
                } else if ("Snoozed".equalsIgnoreCase(targetFolderAlias)) {
                    resolvedTargetFolderName = resolveSnoozedFolderName(store);
                } else if ("Archive".equalsIgnoreCase(targetFolderAlias)) {
                    resolvedTargetFolderName = resolveArchiveFolderName(store);
                } else {
                    resolvedTargetFolderName = targetFolderAlias;
                }

                target = store.getFolder(resolvedTargetFolderName);
                if (!target.exists()) target.create(Folder.HOLDS_MESSAGES);

                String resolvedSourceFolderName = sourceFolderName;
                if (sourceFolderName != null) {
                    String upper = sourceFolderName.toUpperCase();
                    if (upper.contains("STARRED")) {
                        var list = starredEmailRepository.findByUserEmailAndUid(email, uid);
                        if (!list.isEmpty()) resolvedSourceFolderName = list.get(0).getFolderName();
                        else resolvedSourceFolderName = "INBOX";
                    } else if (upper.contains("ALLMAIL") || upper.contains("ALL-MAIL")) {
                        resolvedSourceFolderName = "INBOX";
                    } else if (upper.contains("LABEL")) {
                        var list = labelMappingRepository.findByUserEmailAndEmailUid(email, uid);
                        if (!list.isEmpty()) resolvedSourceFolderName = list.get(0).getFolderName();
                        else resolvedSourceFolderName = "INBOX";
                    }

                    if ("Sent".equalsIgnoreCase(resolvedSourceFolderName)) {
                        resolvedSourceFolderName = resolveSentFolderName(store);
                    } else if ("Trash".equalsIgnoreCase(resolvedSourceFolderName)) {
                        resolvedSourceFolderName = resolveTrashFolderName(store);
                    } else if ("Spam".equalsIgnoreCase(resolvedSourceFolderName)) {
                        resolvedSourceFolderName = resolveSpamFolderName(store);
                    } else if ("Snoozed".equalsIgnoreCase(resolvedSourceFolderName)) {
                        resolvedSourceFolderName = resolveSnoozedFolderName(store);
                    } else if ("Archive".equalsIgnoreCase(resolvedSourceFolderName)) {
                        resolvedSourceFolderName = resolveArchiveFolderName(store);
                    } else if ("Drafts".equalsIgnoreCase(resolvedSourceFolderName) || "Draft".equalsIgnoreCase(resolvedSourceFolderName)) {
                        resolvedSourceFolderName = resolveDraftsFolderName(store);
                    }
                }

                long numericUid;
                try {
                    numericUid = Long.parseLong(uid);
                } catch (NumberFormatException nfe) {
                    log.warn("Invalid non-numeric UID '{}' passed to moveMessage for {}", uid, email);
                    return uid;
                }

                List<String> candidateList = new ArrayList<>();
                Set<String> seenCandLower = new HashSet<>();
                if (resolvedSourceFolderName != null && !resolvedSourceFolderName.isBlank()) {
                    if (seenCandLower.add(resolvedSourceFolderName.toLowerCase())) {
                        candidateList.add(resolvedSourceFolderName);
                    }
                    String srcRole = getStaticNormalizedFolderName(resolvedSourceFolderName);
                    if (!"INBOX".equalsIgnoreCase(srcRole)) {
                        for (String v : resolveAllFoldersForRole(store, srcRole)) {
                            if (seenCandLower.add(v.toLowerCase())) {
                                candidateList.add(v);
                            }
                        }
                    }
                }
                if (seenCandLower.add("inbox")) {
                    candidateList.add("INBOX");
                }

                Message message = null;
                for (String candidate : candidateList) {
                    if (candidate == null || candidate.toUpperCase().contains("STARRED") || candidate.toUpperCase().contains("ALL") || candidate.toUpperCase().contains("LABEL")) continue;
                    Folder temp = null;
                    boolean assignedAsSource = false;
                    try {
                        temp = store.getFolder(candidate);
                        if (temp != null && temp.exists()) {
                            temp.open(Folder.READ_WRITE);
                            if (temp instanceof UIDFolder) {
                                Message m = ((UIDFolder) temp).getMessageByUID(numericUid);
                                if (m != null) {
                                    source = temp;
                                    message = m;
                                    assignedAsSource = true;
                                    break;
                                }
                            }
                        }
                    } catch (Exception e) {
                        log.debug("Could not find message in candidate folder {}: {}", candidate, e.getMessage());
                    } finally {
                        if (!assignedAsSource && temp != null && temp.isOpen()) {
                            try { temp.close(false); } catch (Exception ignored) {}
                        }
                    }
                }

                if (message == null || source == null) {
                    log.info("Email with UID {} was not found in folder '{}' or candidates for user {}. It may have already been moved or deleted.", uid, resolvedSourceFolderName, email);
                    return uid;
                }

                // If moving from Spam (e.g. user selected "Not Spam"), learn preference and whitelist sender
                if ("Spam".equalsIgnoreCase(resolvedSourceFolderName)) {
                    try {
                        Address[] fromAddrs = message.getFrom();
                        if (fromAddrs != null && fromAddrs.length > 0) {
                            String cleanSender = extractEmailAddress(fromAddrs[0].toString());
                            if (cleanSender != null && !cleanSender.isEmpty()) {
                                spamClassifierService.markSenderAsNotSpam(email, cleanSender);
                                log.info("✓ Sender {} marked as NOT SPAM for user {}", cleanSender, email);
                            }
                        }
                    } catch (Exception ex) {
                        log.warn("Could not extract sender for not-spam update: {}", ex.getMessage());
                    }
                    try {
                        String msgId = getMessageIdentifier(message, email);
                        if (msgId != null) {
                            processedEmailRepository.findByUserEmailAndMessageIdentifier(email, msgId).ifPresent(pe -> {
                                pe.setFolder("INBOX");
                                pe.setProcessedAt(LocalDateTime.now());
                                processedEmailRepository.save(pe);
                            });
                        }
                    } catch (Exception ex) {
                        log.warn("Notice updating processed email to INBOX: {}", ex.getMessage());
                    }
                    try {
                        String msgId = extractMessageId(message);
                        if (msgId != null && !msgId.isEmpty()) {
                            Message[] allInSource = source.getMessages();
                            for (Message otherMsg : allInSource) {
                                if (otherMsg != message && !otherMsg.isSet(Flags.Flag.DELETED)) {
                                    String otherId = extractMessageId(otherMsg);
                                    if (msgId.equals(otherId)) {
                                        otherMsg.setFlag(Flags.Flag.DELETED, true);
                                        log.info("Marking duplicate copy of [{}] as DELETED in Spam", msgId);
                                    }
                                }
                            }
                        }
                    } catch (Exception dupEx) {
                        log.debug("Spam duplicate cleanup notice: {}", dupEx.getMessage());
                    }
                }

                // If moving to Spam (e.g. user manually marked email as Spam), record preference
                if ("Spam".equalsIgnoreCase(resolvedTargetFolderName)) {
                    try {
                        Address[] fromAddrs = message.getFrom();
                        if (fromAddrs != null && fromAddrs.length > 0) {
                            String cleanSender = extractEmailAddress(fromAddrs[0].toString());
                            if (cleanSender != null && !cleanSender.isEmpty()) {
                                spamClassifierService.recordSenderReputation(email, cleanSender, "REPORTED_SPAM", "User manually moved email to Spam");
                                log.info("✓ Sender {} marked as REPORTED_SPAM for user {}", cleanSender, email);
                            }
                        }
                    } catch (Exception ex) {
                        log.warn("Could not extract sender for spam update: {}", ex.getMessage());
                    }
                    try {
                        String msgId = getMessageIdentifier(message, email);
                        if (msgId != null) {
                            ProcessedEmail pe = processedEmailRepository.findByUserEmailAndMessageIdentifier(email, msgId)
                                    .orElseGet(() -> ProcessedEmail.builder()
                                            .userEmail(email)
                                            .messageIdentifier(msgId)
                                            .build());
                            pe.setFolder("SPAM");
                            pe.setProcessedAt(LocalDateTime.now());
                            processedEmailRepository.save(pe);
                        }
                    } catch (Exception ex) {
                        log.warn("Notice updating processed email to SPAM: {}", ex.getMessage());
                    }
                }

                source.copyMessages(new Message[]{message}, target);

                String actualSourceNorm = getStaticNormalizedFolderName(source.getFullName());
                String targetNorm = getStaticNormalizedFolderName(resolvedTargetFolderName);
                List<StarredEmail> stars = filterStarsForSourceFolder(starredEmailRepository.findByUserEmailAndUid(email, uid), actualSourceNorm);
                List<MailLabelMapping> labels = filterLabelsForSourceFolder(labelMappingRepository.findByUserEmailAndEmailUid(email, uid), actualSourceNorm);
                List<ImportantEmail> importants = filterImportantForSourceFolder(importantEmailRepository.findByUserEmailAndUid(email, uid), actualSourceNorm);

                try {
                    target.open(Folder.READ_WRITE);
                    if (target instanceof UIDFolder) {
                        int count = target.getMessageCount();
                        if (count > 0) {
                            Message newMsg = target.getMessage(count);
                            String newUidStr = String.valueOf(((UIDFolder) target).getUID(newMsg));
                            resultingUid = newUidStr;
                            if (!stars.isEmpty() || !labels.isEmpty() || !importants.isEmpty()) {
                                migrateMappingsAfterMove(email, newUidStr, targetNorm, stars, labels, importants);
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.warn("Failed to update UID mapping after copy: {}", ex.getMessage());
                } finally {
                    try { if (target != null && target.isOpen()) target.close(false); } catch (Exception ignored) {}
                }

                message.setFlag(Flags.Flag.DELETED, true);
                try {
                    source.expunge();
                } catch (Exception expEx) {
                    log.debug("Expunge notice for {}: {}", resolvedSourceFolderName, expEx.getMessage());
                }

                log.info("Successfully moved message {} to {}", uid, resolvedTargetFolderName);
                return resultingUid;

            } catch (Exception e) {
                log.error("Failed to move message to {}: {}", targetFolderAlias, e.getMessage(), e);
                throw wrapMailException("Failed to move message", e);
            } finally {
                cleanupManaged(imapSession, source, target);
            }
        }
    }


    private List<StarredEmail> filterStarsForSourceFolder(List<StarredEmail> list, String sourceNormFolder) {
        if (list == null || list.isEmpty()) return Collections.emptyList();
        List<StarredEmail> matched = new ArrayList<>();
        for (StarredEmail s : list) {
            if (s.getFolderName() == null || getStaticNormalizedFolderName(s.getFolderName()).equalsIgnoreCase(sourceNormFolder)) {
                matched.add(s);
            }
        }
        return matched.isEmpty() && list.size() == 1 ? list : matched;
    }

    private List<MailLabelMapping> filterLabelsForSourceFolder(List<MailLabelMapping> list, String sourceNormFolder) {
        if (list == null || list.isEmpty()) return Collections.emptyList();
        List<MailLabelMapping> matched = new ArrayList<>();
        for (MailLabelMapping m : list) {
            if (m.getFolderName() == null || getStaticNormalizedFolderName(m.getFolderName()).equalsIgnoreCase(sourceNormFolder)) {
                matched.add(m);
            }
        }
        return matched.isEmpty() && list.size() == 1 ? list : matched;
    }

    private List<ImportantEmail> filterImportantForSourceFolder(List<ImportantEmail> list, String sourceNormFolder) {
        if (list == null || list.isEmpty()) return Collections.emptyList();
        List<ImportantEmail> matched = new ArrayList<>();
        for (ImportantEmail imp : list) {
            if (imp.getFolderName() == null || getStaticNormalizedFolderName(imp.getFolderName()).equalsIgnoreCase(sourceNormFolder)) {
                matched.add(imp);
            }
        }
        return matched.isEmpty() && list.size() == 1 ? list : matched;
    }

    private void migrateMappingsAfterMove(
            String email,
            String newUidStr,
            String targetNormFolder,
            List<StarredEmail> stars,
            List<MailLabelMapping> labels,
            List<ImportantEmail> importants) {
        if (newUidStr == null || newUidStr.isBlank()) return;

        for (StarredEmail star : stars) {
            if (!starredEmailRepository.existsByUserEmailAndUidAndFolderName(email, newUidStr, targetNormFolder)) {
                star.setUid(newUidStr);
                star.setFolderName(targetNormFolder);
                starredEmailRepository.save(star);
            }
        }

        for (MailLabelMapping label : labels) {
            Long lblId = label.getLabel() != null ? label.getLabel().getId() : null;
            if (lblId == null || labelMappingRepository.findByUserEmailAndEmailUidAndFolderNameAndLabelId(email, newUidStr, targetNormFolder, lblId).isEmpty()) {
                label.setEmailUid(newUidStr);
                label.setFolderName(targetNormFolder);
                labelMappingRepository.save(label);
            }
        }

        for (ImportantEmail imp : importants) {
            if (importantEmailRepository.findByUserEmailAndUidAndFolderName(email, newUidStr, targetNormFolder).isEmpty()) {
                imp.setUid(newUidStr);
                imp.setFolderName(targetNormFolder);
                imp.setUpdatedAt(LocalDateTime.now());
                importantEmailRepository.save(imp);
            }
        }
    }

    public void restoreFromTrash(String email, String password, String uid) {
        log.info("Restoring email UID {} from Trash to Inbox for {}", uid, email);
        restoreFromFolder(email, password, uid, "Trash");
    }

    public void restoreFromSpam(String email, String password, String uid) {
        log.info("Restoring email UID {} from Spam to Inbox for {}", uid, email);
        restoreFromFolder(email, password, uid, "Spam", true);
    }

    public void clearSpam(String email, String password) {
        synchronized (email.intern()) {
            log.info("Clearing all spam messages to Trash for {}", email);
            ManagedImapSession imapSession = null;
            Folder spam = null;
            Folder trash = null;

            try {
                imapSession = openManagedSession(email, password);
                Store store = imapSession.getStore();
                String trashName = resolveTrashFolderName(store);
                List<String> spamFolders = inspectNonEmptyFolders(store, resolveAllFoldersForRole(store, "Spam"));
                if (spamFolders.isEmpty()) {
                    log.info("Spam folder is empty or does not exist for {}", email);
                    return;
                }

                trash = store.getFolder(trashName);
                if (!trash.exists()) trash.create(Folder.HOLDS_MESSAGES);

                int totalCleared = 0;
                for (String spamName : spamFolders) {
                    try {
                        spam = store.getFolder(spamName);
                        if (spam == null || !spam.exists() || spam.getMessageCount() == 0) continue;
                        spam.open(Folder.READ_WRITE);
                        Message[] messages = spam.getMessages();
                        if (messages.length > 0) {
                            spam.copyMessages(messages, trash);
                            for (Message m : messages) {
                                try { m.setFlag(Flags.Flag.DELETED, true); } catch (Exception ignored) {}
                            }
                            try { spam.expunge(); } catch (Exception ignored) {}
                            totalCleared += messages.length;
                        }
                    } finally {
                        if (spam != null && spam.isOpen()) {
                            try { spam.close(false); } catch (Exception ignored) {}
                        }
                        spam = null;
                    }
                }
                log.info("Successfully cleared {} spam messages to Trash for {}", totalCleared, email);
            } catch (Exception e) {
                log.error("Failed to clear spam for {}: {}", email, e.getMessage(), e);
                throw wrapMailException("Failed to clear spam", e);
            } finally {
                cleanupManaged(imapSession, spam, trash);
            }
        }
    }

    private void restoreFromFolder(String email, String password, String uid, String sourceAlias) {
        restoreFromFolder(email, password, uid, sourceAlias, false);
    }

    private void restoreFromFolder(String email, String password, String uid, String sourceAlias, boolean forceInbox) {
        synchronized (email.intern()) {
            ManagedImapSession imapSession = null;
            Folder source = null;
            Folder inbox = null;

            try {
                imapSession = openManagedSession(email, password);
                Store store = imapSession.getStore();

                long numericUid;
                try {
                    numericUid = Long.parseLong(uid);
                } catch (NumberFormatException nfe) {
                    log.warn("Invalid UID for restore: {}", uid);
                    return;
                }

                List<String> sourceCandidates = resolveAllFoldersForRole(store, sourceAlias);
                if (sourceCandidates.isEmpty()) {
                    sourceCandidates = java.util.List.of(sourceAlias);
                }

                Message message = null;
                for (String cand : sourceCandidates) {
                    Folder f = null;
                    boolean assignedAsSource = false;
                    try {
                        f = store.getFolder(cand);
                        if (f != null && f.exists()) {
                            f.open(Folder.READ_WRITE);
                            if (f instanceof UIDFolder uidSrc) {
                                Message m = uidSrc.getMessageByUID(numericUid);
                                if (m != null) {
                                    source = f;
                                    message = m;
                                    assignedAsSource = true;
                                    break;
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (!assignedAsSource && f != null && f.isOpen()) {
                            try { f.close(false); } catch (Exception ignored) {}
                        }
                    }
                }

                if (message == null || source == null) {
                    log.info("Email with UID {} no longer exists in {}", uid, sourceAlias);
                    return;
                }

                boolean isDraft = message.isSet(Flags.Flag.DRAFT);
                boolean isSentMessage = false;

                if (!isDraft) {
                    Address[] fromAddresses = message.getFrom();
                    if (fromAddresses != null) {
                        for (Address address : fromAddresses) {
                            if (address instanceof InternetAddress) {
                                String fromEmail = ((InternetAddress) address).getAddress();
                                if (email.equalsIgnoreCase(fromEmail)) {
                                    isSentMessage = true;
                                    break;
                                }
                            }
                        }
                    }
                }

                String targetFolderName;
                if (forceInbox) {
                    targetFolderName = "INBOX";
                } else if (isDraft) {
                    targetFolderName = resolveDraftsFolderName(store);
                } else if (isSentMessage) {
                    targetFolderName = resolveSentFolderName(store);
                } else {
                    targetFolderName = "INBOX";
                }
                inbox = store.getFolder(targetFolderName);
                if (!inbox.exists()) inbox.create(Folder.HOLDS_MESSAGES);

                if ("Spam".equalsIgnoreCase(sourceAlias)) {
                    try {
                        Address[] fromAddrs = message.getFrom();
                        if (fromAddrs != null && fromAddrs.length > 0) {
                            String cleanSender = extractEmailAddress(fromAddrs[0].toString());
                            if (cleanSender != null && !cleanSender.isEmpty() && !email.equalsIgnoreCase(cleanSender)) {
                                spamClassifierService.markSenderAsNotSpam(email, cleanSender);
                                log.info("✓ Sender {} marked as NOT SPAM for user {}", cleanSender, email);
                            }
                        }
                    } catch (Exception ex) {
                        log.warn("Could not extract sender for not-spam update: {}", ex.getMessage());
                    }
                    try {
                        String msgId = getMessageIdentifier(message, email);
                        if (msgId != null) {
                            processedEmailRepository.findByUserEmailAndMessageIdentifier(email, msgId).ifPresent(pe -> {
                                pe.setFolder("INBOX");
                                pe.setProcessedAt(LocalDateTime.now());
                                processedEmailRepository.save(pe);
                            });
                        }
                    } catch (Exception ex) {
                        log.warn("Notice updating processed email to INBOX: {}", ex.getMessage());
                    }
                    try {
                        String msgId = extractMessageId(message);
                        if (msgId != null && !msgId.isEmpty()) {
                            Message[] allInSource = source.getMessages();
                            for (Message otherMsg : allInSource) {
                                if (otherMsg != message && !otherMsg.isSet(Flags.Flag.DELETED)) {
                                    String otherId = extractMessageId(otherMsg);
                                    if (msgId.equals(otherId)) {
                                        otherMsg.setFlag(Flags.Flag.DELETED, true);
                                        log.info("Marking duplicate copy of [{}] as DELETED in Spam", msgId);
                                    }
                                }
                            }
                        }
                    } catch (Exception dupEx) {
                        log.debug("Spam duplicate cleanup notice: {}", dupEx.getMessage());
                    }
                }

                source.copyMessages(new Message[]{message}, inbox);

                String actualSourceNorm = getStaticNormalizedFolderName(source.getFullName());
                String targetNorm = getStaticNormalizedFolderName(targetFolderName);
                List<StarredEmail> stars = filterStarsForSourceFolder(starredEmailRepository.findByUserEmailAndUid(email, uid), actualSourceNorm);
                List<MailLabelMapping> labels = filterLabelsForSourceFolder(labelMappingRepository.findByUserEmailAndEmailUid(email, uid), actualSourceNorm);
                List<ImportantEmail> importants = filterImportantForSourceFolder(importantEmailRepository.findByUserEmailAndUid(email, uid), actualSourceNorm);

                if (!stars.isEmpty() || !labels.isEmpty() || !importants.isEmpty()) {
                    try {
                        inbox.open(Folder.READ_WRITE);
                        if (inbox instanceof UIDFolder) {
                            int count = inbox.getMessageCount();
                            if (count > 0) {
                                Message newMsg = inbox.getMessage(count);
                                String newUidStr = String.valueOf(((UIDFolder) inbox).getUID(newMsg));
                                migrateMappingsAfterMove(email, newUidStr, targetNorm, stars, labels, importants);
                            }
                        }
                    } catch (Exception ex) {
                        log.warn("Failed to update UID mapping after restore: {}", ex.getMessage());
                    } finally {
                        try { if (inbox != null && inbox.isOpen()) inbox.close(false); } catch (Exception ignored) {}
                    }
                }

                message.setFlag(Flags.Flag.DELETED, true);
                try {
                    source.expunge();
                } catch (Exception expEx) {
                    log.debug("Expunge notice for {}: {}", source.getFullName(), expEx.getMessage());
                }

                log.info("Successfully restored message {} from {} to {}", uid, sourceAlias, targetFolderName);

            } catch (Exception e) {
                log.error("Failed to restore from {}: {}", sourceAlias, e.getMessage(), e);
                throw wrapMailException("Failed to restore from " + sourceAlias, e);
            } finally {
                cleanupManaged(imapSession, source, inbox);
            }
        }
    }

    public void deletePermanently(String email, String password, String uid) {
        synchronized (email.intern()) {
            log.info("Permanently deleting email UID {} from Trash for {}", uid, email);
            ManagedImapSession imapSession = null;
            Folder trash = null;

            try {
                imapSession = openManagedSession(email, password);
                Store store = imapSession.getStore();

                String trashName = resolveTrashFolderName(store);
                trash = store.getFolder(trashName);
                if (!trash.exists()) return;
                trash.open(Folder.READ_WRITE);

                if (!(trash instanceof UIDFolder)) {
                    throw new MailException("Trash folder does not support persistent UIDs.");
                }
                UIDFolder uidTrash = (UIDFolder) trash;

                long numericUid;
                try {
                    numericUid = Long.parseLong(uid);
                } catch (NumberFormatException nfe) {
                    log.warn("Invalid UID for permanent delete: {}", uid);
                    return;
                }
                Message message = uidTrash.getMessageByUID(numericUid);

                if (message == null) {
                    log.info("Email with UID {} no longer exists in Trash for recipient {}", uid, email);
                    return;
                }

                message.setFlag(Flags.Flag.DELETED, true);
                try {
                    trash.expunge();
                } catch (Exception expEx) {
                    log.debug("Expunge notice for Trash: {}", expEx.getMessage());
                }

                log.info("Successfully deleted message {} permanently", uid);

            } catch (Exception e) {
                log.error("Failed to delete permanently: {}", e.getMessage(), e);
                throw wrapMailException("Failed to delete permanently", e);
            } finally {
                cleanupManaged(imapSession, trash);
            }
        }
    }

    public void markAsRead(String email, String password, String uid) {
        setSeenFlag(email, password, uid, true);
    }

    public void markAsUnread(String email, String password, String uid) {
        setSeenFlag(email, password, uid, false);
    }

    private boolean isEligibleUnreadInboxMessage(Message msg, Map<String, LocalDateTime> blockedMap) {
        if (msg == null) return false;
        try {
            if (msg.isExpunged() || msg.isSet(Flags.Flag.DELETED) || msg.isSet(Flags.Flag.SEEN)) {
                return false;
            }
            String subject = msg.getSubject();
            if (subject != null && subject.toLowerCase().contains("[colab#")) {
                return false;
            }
            if (blockedMap != null && !blockedMap.isEmpty()) {
                Address[] from = msg.getFrom();
                if (from != null && from.length > 0) {
                    String cleanFrom = extractEmailAddress(from[0].toString());
                    if (cleanFrom != null) {
                        String cleanLower = cleanFrom.toLowerCase();
                        if (blockedMap.containsKey(cleanLower)) {
                            LocalDateTime blockedAt = blockedMap.get(cleanLower);
                            java.util.Date sentDate = msg.getSentDate();
                            LocalDateTime msgTime = (sentDate != null) ?
                                    sentDate.toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime() :
                                    LocalDateTime.now();
                            if (!msgTime.isBefore(blockedAt)) {
                                return false;
                            }
                        }
                    }
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("Failed to check if message is eligible unread: {}", e.getMessage());
            return false;
        }
    }

    private void setSeenFlag(String email, String password, String uid, boolean seen) {
        ManagedImapSession imapSession = null;
        jakarta.mail.Folder folder = null;
        try {
            imapSession = openManagedSession(email, password);
            jakarta.mail.Store store = imapSession.getStore();
            long numericUid = Long.parseLong(uid);

            List<String> candidates = new ArrayList<>();
            Set<String> seenCand = new HashSet<>();
            seenCand.add("inbox");
            candidates.add("INBOX");
            for (String role : new String[]{"Archive", "Sent", "Drafts", "Snoozed", "Trash", "Spam"}) {
                for (String v : resolveAllFoldersForRole(store, role)) {
                    if (seenCand.add(v.toLowerCase())) {
                        candidates.add(v);
                    }
                }
            }

            jakarta.mail.Message message = null;

            for (String cand : candidates) {
                jakarta.mail.Folder f = null;
                boolean assignedFolder = false;
                try {
                    f = store.getFolder(cand);
                    if (f != null && f.exists()) {
                        f.open(jakarta.mail.Folder.READ_WRITE);
                        if (f instanceof jakarta.mail.UIDFolder) {
                            jakarta.mail.Message m = ((jakarta.mail.UIDFolder) f).getMessageByUID(numericUid);
                            if (m != null && !m.isExpunged()) {
                                message = m;
                                folder = f;
                                assignedFolder = true;
                                break;
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (!assignedFolder && f != null && f.isOpen()) {
                        try { f.close(false); } catch (Exception ignored) {}
                    }
                }
            }

            // Fallback by message number in INBOX only if UID lookup missed across all folders
            if (message == null) {
                jakarta.mail.Folder inboxFallback = null;
                boolean assignedFallback = false;
                try {
                    inboxFallback = store.getFolder("INBOX");
                    if (inboxFallback != null && inboxFallback.exists()) {
                        inboxFallback.open(jakarta.mail.Folder.READ_WRITE);
                        if (numericUid > 0 && numericUid <= inboxFallback.getMessageCount()) {
                            jakarta.mail.Message msgByNum = inboxFallback.getMessage((int) numericUid);
                            if (msgByNum != null && !msgByNum.isExpunged()) {
                                message = msgByNum;
                                folder = inboxFallback;
                                assignedFallback = true;
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (!assignedFallback && inboxFallback != null && inboxFallback.isOpen()) {
                        try { inboxFallback.close(false); } catch (Exception ignored) {}
                    }
                }
            }

            if (message == null || folder == null || !folder.isOpen()) {
                throw new MailException("Email with UID " + uid + " not found");
            }

            message.setFlag(jakarta.mail.Flags.Flag.SEEN, seen);
            log.info("Marked message {} as {} in folder {} for {}", uid, seen ? "read" : "unread", folder.getName(), email);

            if (seen) {
                try {
                    Address[] fromAddrs = message.getFrom();
                    if (fromAddrs != null && fromAddrs.length > 0) {
                        smartImportanceService.recordEmailOpened(email, fromAddrs[0].toString());
                    }
                } catch (Exception recEx) {
                    log.debug("Could not record email open activity: {}", recEx.getMessage());
                }
            }
        } catch (MailException me) {
            throw me;
        } catch (Exception e) {
            log.error("Failed to set seen flag to {}: {}", seen, e.getMessage(), e);
            throw wrapMailException("Failed to update read status", e);
        } finally {
            cleanupManaged(imapSession, folder);
        }
    }

    public int getUnreadCount(String email, String password) {
        ManagedImapSession imapSession = null;
        Folder inbox = null;
        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();

            inbox = store.getFolder("INBOX");
            if (!inbox.exists()) {
                return 0;
            }
            inbox.open(Folder.READ_ONLY);

            Map<String, LocalDateTime> blockedMap = new HashMap<>();
            blockedContactRepository.findByUserEmail(email).forEach(c ->
                    blockedMap.put(c.getBlockedEmail().toLowerCase(), c.getBlockedAt())
            );

            jakarta.mail.search.SearchTerm searchFlag = new jakarta.mail.search.FlagTerm(new Flags(Flags.Flag.SEEN), false);
            Message[] messages = inbox.search(searchFlag);
            if (messages != null && messages.length > 0) {
                try {
                    FetchProfile fp = new FetchProfile();
                    fp.add(FetchProfile.Item.ENVELOPE);
                    fp.add(FetchProfile.Item.FLAGS);
                    fp.add("Date");
                    inbox.fetch(messages, fp);
                } catch (Exception ignored) {}
            }

            int unreadCount = 0;
            if (messages != null) {
                for (Message msg : messages) {
                    if (isEligibleUnreadInboxMessage(msg, blockedMap)) {
                        unreadCount++;
                    }
                }
            }
            return unreadCount;
        } catch (Exception e) {
            log.error("Failed to get unread count: {}", e.getMessage());
            return 0;
        } finally {
            cleanupManaged(imapSession, inbox);
            triggerAsyncSpamProcessing(email, password);
        }
    }

    public FolderResult getUnreadEmails(String email, String password, int page, int limit) {
        log.info("Fetching unread messages from INBOX for: {}", email);
        int safePage = Math.max(1, page);
        int safeLimit = Math.max(1, limit);

        ManagedImapSession imapSession = null;
        Folder folder = null;

        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            folder = store.getFolder("INBOX");
            
            if (!folder.exists()) {
                log.warn("⚠ INBOX folder missing for user {}. Returning empty list.", email);
                return new FolderResult(new ArrayList<>(), 0);
            }
            
            folder.open(Folder.READ_ONLY);
            log.info("Successfully opened INBOX for unread. Message count: {}", folder.getMessageCount());

            UIDFolder uidFolder = (folder instanceof UIDFolder) ? (UIDFolder) folder : null;

            Map<String, LocalDateTime> blockedMap = new HashMap<>();
            blockedContactRepository.findByUserEmail(email).forEach(c ->
                    blockedMap.put(c.getBlockedEmail().toLowerCase(), c.getBlockedAt())
            );

            // Search for unseen messages
            jakarta.mail.search.SearchTerm searchFlag = new jakarta.mail.search.FlagTerm(new Flags(Flags.Flag.SEEN), false);
            Message[] messages = folder.search(searchFlag);

            if (messages == null || messages.length == 0) {
                return new FolderResult(new ArrayList<>(), 0);
            }

            try {
                FetchProfile fp = new FetchProfile();
                fp.add(FetchProfile.Item.ENVELOPE);
                fp.add(FetchProfile.Item.FLAGS);
                fp.add("Date");
                folder.fetch(messages, fp);
            } catch (Exception ignored) {}

            // Filter out deleted, seen, blocked senders and Colab messages
            List<Message> filteredMessages = new ArrayList<>();
            for (Message msg : messages) {
                if (isEligibleUnreadInboxMessage(msg, blockedMap)) {
                    filteredMessages.add(msg);
                }
            }

            int totalCount = filteredMessages.size();
            if (totalCount == 0) {
                return new FolderResult(new ArrayList<>(), 0);
            }

            // Reverse order: newest first
            int endIndex = totalCount - (safePage - 1) * safeLimit;
            int startIndex = Math.max(0, endIndex - safeLimit);

            List<EmailDTO> emails = new ArrayList<>();
            if (endIndex > 0) {
                List<Message> pageMessages = new ArrayList<>();
                for (int i = endIndex - 1; i >= startIndex; i--) {
                    pageMessages.add(filteredMessages.get(i));
                }
                if (!pageMessages.isEmpty()) {
                    try {
                        FetchProfile fp = new FetchProfile();
                        fp.add(FetchProfile.Item.ENVELOPE);
                        fp.add(FetchProfile.Item.FLAGS);
                        fp.add(FetchProfile.Item.CONTENT_INFO);
                        if (folder instanceof UIDFolder) {
                            fp.add(UIDFolder.FetchProfileItem.UID);
                        }
                        fp.add("Message-ID");
                        fp.add("Date");
                        folder.fetch(pageMessages.toArray(new Message[0]), fp);
                    } catch (Exception fetchEx) {
                        log.debug("FetchProfile prefetch unread note: {}", fetchEx.getMessage());
                    }
                }
                for (Message msg : pageMessages) {
                    try {
                        EmailDTO dto = convertToDTO(msg, uidFolder, email);
                        dto.setRead(false);
                        emails.add(dto);
                    } catch (Exception e) {
                        log.warn("Failed to convert unread message to DTO: {}", e.getMessage());
                    }
                }
                sortEmailsDescending(emails);
            }

            return new FolderResult(emails, totalCount);

        } catch (MessagingException e) {
            log.error("Failed to fetch unread emails: {}", e.getMessage(), e);
            throw wrapMailException("Failed to fetch unread emails", e);
        } finally {
            cleanupManaged(imapSession, folder);
            triggerAsyncSpamProcessing(email, password);
        }
    }

    public EmailDTO getEmail(String email, String password, String uid) {
        log.info("Fetching single email details for UID: {}", uid);
        ManagedImapSession imapSession = null;
        Map<String, Folder> openFolders = new HashMap<>();
        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            long numericUid = Long.parseLong(uid);
            List<String> candidates = buildLookupFolderCandidates(store, null);
            for (String role : new String[]{"Trash", "Spam"}) {
                for (String v : resolveAllFoldersForRole(store, role)) {
                    if (!candidates.contains(v)) candidates.add(v);
                }
            }
            Message message = findMessageAcrossCandidates(store, openFolders, numericUid, candidates);
            if (message == null) {
                throw new MailException("Email with UID " + uid + " not found");
            }
            Folder msgFolder = message.getFolder();
            UIDFolder uidFolder = (msgFolder instanceof UIDFolder) ? (UIDFolder) msgFolder : null;
            return convertToDTO(message, uidFolder, email);
        } catch (MailException me) {
            throw me;
        } catch (Exception e) {
            log.error("Failed to fetch email details: {}", e.getMessage());
            throw wrapMailException("Failed to fetch email", e);
        } finally {
            closeCachedFolders(openFolders);
            cleanupManaged(imapSession, null);
        }
    }

    private List<String> resolveAllFoldersForRole(Store store, String role) throws MessagingException {
        List<String> existing = new ArrayList<>();
        Set<String> seenLower = new HashSet<>();
        if (store == null || role == null) return existing;

        String cleanRole = getStaticNormalizedFolderName(role);
        String[] candidates;
        if ("Sent".equalsIgnoreCase(cleanRole)) {
            candidates = new String[]{"Sent", "SENT", "Sent Messages", "Sent Items", "INBOX.Sent", "INBOX/Sent", "[Gmail]/Sent Mail", "Sent Mail", "SentMessages", "Sent messages"};
        } else if ("Drafts".equalsIgnoreCase(cleanRole)) {
            candidates = new String[]{"Drafts", "DRAFTS", "Draft", "Draft Messages", "INBOX.Drafts", "INBOX/Drafts", "[Gmail]/Drafts", "Drafts Items", "INBOX.Draft", "INBOX/Draft", "Drafts messages"};
        } else if ("Trash".equalsIgnoreCase(cleanRole)) {
            candidates = new String[]{"Trash", "TRASH", "Deleted Items", "Deleted", "Deleted Messages", "INBOX.Trash", "INBOX/Trash", "INBOX.Deleted", "INBOX/Deleted", "[Gmail]/Trash"};
        } else if ("Spam".equalsIgnoreCase(cleanRole)) {
            candidates = new String[]{"Spam", "SPAM", "Junk", "JUNK", "Junk Email", "INBOX.Spam", "INBOX/Spam", "INBOX.Junk", "INBOX/Junk", "[Gmail]/Spam"};
        } else if ("Archive".equalsIgnoreCase(cleanRole)) {
            candidates = new String[]{"Archive", "ARCHIVE", "INBOX.Archive", "INBOX/Archive", "Archived", "INBOX.Archived", "INBOX/Archived"};
        } else if ("Snoozed".equalsIgnoreCase(cleanRole)) {
            candidates = new String[]{"Snoozed", "SNOOZED", "INBOX.Snoozed", "INBOX/Snoozed", "Snooze", "INBOX.Snooze"};
        } else {
            return existing;
        }

        for (String name : candidates) {
            if (!seenLower.add(name.toLowerCase())) continue;
            try {
                Folder f = store.getFolder(name);
                if (f != null && f.exists()) {
                    existing.add(name);
                }
            } catch (Exception e) {
                log.trace("Folder candidate '{}' check failed: {}", name, e.getMessage());
            }
        }

        try {
            Folder defaultFolder = store.getDefaultFolder();
            if (defaultFolder != null) {
                Folder[] folders = defaultFolder.list("*");
                if (folders != null) {
                    for (Folder f : folders) {
                        addMatchingRoleFolder(f, cleanRole, seenLower, existing);
                        if ((f.getType() & Folder.HOLDS_FOLDERS) != 0) {
                            Folder[] subs = f.list("*");
                            if (subs != null) {
                                for (Folder s : subs) {
                                    addMatchingRoleFolder(s, cleanRole, seenLower, existing);
                                }
                            }
                        }
                    }
                }
            }

            Folder inbox = store.getFolder("INBOX");
            if (inbox != null && inbox.exists()) {
                Folder[] inboxSubs = inbox.list("*");
                if (inboxSubs != null) {
                    for (Folder f : inboxSubs) {
                        addMatchingRoleFolder(f, cleanRole, seenLower, existing);
                    }
                }
            }
        } catch (MessagingException e) {
            log.warn("Failed to list all folders for {} resolution: {}", cleanRole, e.getMessage());
        }

        return existing;
    }

    private void addMatchingRoleFolder(Folder f, String cleanRole, Set<String> seenLower, List<String> existing) {
        if (f == null) return;
        try {
            String name = f.getFullName();
            if (name == null || seenLower.contains(name.toLowerCase())) return;
            if (matchesRolePattern(name, cleanRole) && f.exists()) {
                seenLower.add(name.toLowerCase());
                existing.add(name);
            }
        } catch (Exception ignored) {}
    }

    private boolean matchesRolePattern(String folderName, String cleanRole) {
        if (folderName == null) return false;
        String upper = folderName.toUpperCase();
        if ("Sent".equalsIgnoreCase(cleanRole)) return upper.contains("SENT") && !upper.contains("OUTBOX");
        if ("Drafts".equalsIgnoreCase(cleanRole)) return upper.contains("DRAFT");
        if ("Trash".equalsIgnoreCase(cleanRole)) return upper.contains("TRASH") || upper.contains("DELETED");
        if ("Spam".equalsIgnoreCase(cleanRole)) return upper.contains("SPAM") || upper.contains("JUNK");
        if ("Archive".equalsIgnoreCase(cleanRole)) return upper.contains("ARCHIVE");
        if ("Snoozed".equalsIgnoreCase(cleanRole)) return upper.contains("SNOOZE");
        return false;
    }

    private String resolvePreferredFolderName(Store store, String role, String defaultFallback) throws MessagingException {
        List<String> existing = resolveAllFoldersForRole(store, role);
        for (String name : existing) {
            try {
                Folder f = store.getFolder(name);
                if (f != null && f.exists() && f.getMessageCount() > 0) {
                    return name;
                }
            } catch (Exception ignored) {}
        }
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        return defaultFallback;
    }

    private String resolveTrashFolderName(Store store) throws MessagingException {
        return resolvePreferredFolderName(store, "Trash", "Trash");
    }

    private String resolveSpamFolderName(Store store) throws MessagingException {
        return resolvePreferredFolderName(store, "Spam", "Spam");
    }

    private String resolveSnoozedFolderName(Store store) throws MessagingException {
        List<String> existing = resolveAllFoldersForRole(store, "Snoozed");
        for (String name : existing) {
            try {
                Folder f = store.getFolder(name);
                if (f != null && f.exists() && f.getMessageCount() > 0) {
                    return name;
                }
            } catch (Exception ignored) {}
        }
        if (!existing.isEmpty()) {
            return existing.get(0);
        }

        // If not found, try to create it. Prefer root then INBOX prefix
        log.info("Snoozed folder not found, attempting to create 'Snoozed'");
        try {
            Folder f = store.getFolder("Snoozed");
            if (!f.exists()) f.create(Folder.HOLDS_MESSAGES);
            return "Snoozed";
        } catch (MessagingException e) {
            log.warn("Failed to create 'Snoozed' at root, trying 'INBOX.Snoozed'");
            Folder f = store.getFolder("INBOX.Snoozed");
            if (!f.exists()) f.create(Folder.HOLDS_MESSAGES);
            return "INBOX.Snoozed";
        }
    }

    private String resolveArchiveFolderName(Store store) throws MessagingException {
        return resolvePreferredFolderName(store, "Archive", "Archive");
    }

    public String resolveDraftsFolderName(Store store) throws MessagingException {
        return resolvePreferredFolderName(store, "Drafts", "Drafts");
    }

    public List<String> resolveAllSentFolderNames(Store store) throws MessagingException {
        return resolveAllFoldersForRole(store, "Sent");
    }

    public String resolveSentFolderName(Store store) throws MessagingException {
        return resolvePreferredFolderName(store, "Sent", "Sent");
    }

    private String getStaticNormalizedFolderName(String folderName) {
        if (folderName == null) return "INBOX";
        String upper = folderName.toUpperCase();
        // Check subfolder names before INBOX because INBOX.Sent / INBOX.Trash contain "INBOX" as namespace prefix
        if (upper.contains("SENT")) return "Sent";
        if (upper.contains("DRAFT")) return "Drafts";
        if (upper.contains("TRASH") || upper.contains("DELETED")) return "Trash";
        if (upper.contains("SPAM") || upper.contains("JUNK")) return "Spam";
        if (upper.contains("SNOOZED")) return "Snoozed";
        if (upper.contains("ARCHIVE")) return "Archive";
        if (upper.contains("INBOX")) return "INBOX";
        return folderName;
    }


    private EmailDTO convertToDTO(Message message, UIDFolder uidFolder, String userEmail) throws MessagingException, IOException {
        EmailDTO dto = new EmailDTO();
        
        long uidVal = -1;
        if (uidFolder != null) {
            try {
                uidVal = uidFolder.getUID(message);
            } catch (Exception ignored) {}
        }
        if (uidVal <= 0) {
            uidVal = message.getMessageNumber();
        }
        String uidStr = String.valueOf(uidVal);
        dto.setUid(uidStr);

        dto.setFrom(safeExtractFromRaw(message));
        if (dto.getFrom() != null) {
            String cleanFrom = extractEmailAddress(dto.getFrom());
            if (cleanFrom != null && profilePictureService != null) {
                dto.setAvatarUrl(profilePictureService.resolveAvatarUrlForEmail(cleanFrom));
            }
        }

        dto.setTo(safeExtractAddresses(message, Message.RecipientType.TO, "To"));
        dto.setCc(safeExtractAddresses(message, Message.RecipientType.CC, "Cc"));
        dto.setBcc(safeExtractAddresses(message, Message.RecipientType.BCC, "Bcc"));

        // If the user's email is not in To, Cc, or From, assume they were BCC'd
        // Note: We only add it if it's not already in the BCC string
        if (userEmail != null && !userEmail.trim().isEmpty()) {
            String lowerEmail = userEmail.toLowerCase().trim();
            boolean inTo = dto.getTo() != null && dto.getTo().toLowerCase().contains(lowerEmail);
            boolean inCc = dto.getCc() != null && dto.getCc().toLowerCase().contains(lowerEmail);
            boolean inFrom = dto.getFrom() != null && dto.getFrom().toLowerCase().contains(lowerEmail);
            
            if (!inTo && !inCc && !inFrom) {
                String currentBcc = dto.getBcc();
                if (currentBcc == null || currentBcc.trim().isEmpty()) {
                    dto.setBcc(userEmail);
                } else if (!currentBcc.toLowerCase().contains(lowerEmail)) {
                    dto.setBcc(currentBcc + ", " + userEmail);
                }
            }
        }
        
        dto.setSubject(message.getSubject());
        dto.setSentDate(safeExtractSentDate(message));
        dto.setReceivedDate(safeExtractReceivedDate(message, dto.getSentDate()));
        dto.setRead(message.isSet(Flags.Flag.SEEN));
        
        // Use Database mapping for star status
        String actualFolderName = "INBOX";
        try {
            Folder f = message.getFolder();
            if (f != null) {
                actualFolderName = f.getFullName();
            } else if (uidFolder instanceof Folder uf) {
                actualFolderName = uf.getFullName();
            }
        } catch (Exception e) {
            log.debug("Could not determine folder for message: {}", e.getMessage());
        }
        
        String normFolder = getStaticNormalizedFolderName(actualFolderName);
        dto.setFolderName(normFolder);
        boolean isStarred = starredEmailRepository.findByUserEmailAndUid(userEmail, uidStr).stream()
                .anyMatch(s -> s.getFolderName() == null
                        || getStaticNormalizedFolderName(s.getFolderName()).equalsIgnoreCase(normFolder));
        dto.setStarred(isStarred);
        dto.setSize(message.getSize());
        
        try {
            String[] content = extractContent(message);
            dto.setBody(content[0]);
            dto.setHtmlBody(content[1]);
        } catch (Exception contentEx) {
            log.warn("Could not extract body for UID {} in {}: {}", uidStr, actualFolderName, contentEx.getMessage());
            dto.setBody("");
            dto.setHtmlBody("");
        }
        try {
            dto.setHasAttachments(hasAttachments(message));
            if (dto.isHasAttachments()) dto.setAttachments(extractAttachments(message));
        } catch (Exception attEx) {
            log.warn("Could not inspect attachments for UID {} in {}: {}", uidStr, actualFolderName, attEx.getMessage());
            dto.setHasAttachments(false);
        }
        
        String category = categorizeEmail(message, userEmail);
        
        // Override category based on actual folder location
        String upperFolder = actualFolderName.toUpperCase();
        if (upperFolder.contains("SENT")) category = "SENT";
        else if (upperFolder.contains("TRASH") || upperFolder.contains("DELETED")) category = "TRASH";
        else if (upperFolder.contains("SPAM") || upperFolder.contains("JUNK")) category = "SPAM";
        else if (upperFolder.contains("DRAFT")) category = "DRAFTS";
        
        dto.setCategory(category);
        // Labels (V3)
        dto.setLabels(labelMappingRepository.findByUserEmailAndEmailUid(userEmail, dto.getUid())
                .stream()
                .filter(m -> m.getFolderName() == null
                        || getStaticNormalizedFolderName(m.getFolderName()).equalsIgnoreCase(normFolder))
                .map(MailLabelMapping::getLabel)
                .distinct()
                .collect(java.util.stream.Collectors.toList()));

        String msgId = extractMessageId(message);
        if (msgId == null || msgId.trim().isEmpty()) {
            String recipientTarget = (dto.getTo() != null && !dto.getTo().trim().isEmpty()) ? dto.getTo() : userEmail;
            msgId = generateEmailFingerprint(dto.getFrom(), recipientTarget, dto.getSentDate(), dto.getReceivedDate(), dto.getSubject(), dto.getBody());
        }
        dto.setMessageId(msgId);

        try {
            smartImportanceService.enrichEmail(userEmail, dto, normFolder);
        } catch (Exception e) {
            log.debug("Failed to enrich importance for UID {}: {}", dto.getUid(), e.getMessage());
        }

        if ("Snoozed".equalsIgnoreCase(normFolder) && snoozedEmailRepository != null && userEmail != null) {
            try {
                snoozedEmailRepository.findByUserEmailAndProcessedFalse(userEmail).stream()
                        .filter(se -> uidStr.equals(se.getUid()))
                        .findFirst()
                        .ifPresent(se -> {
                            if (se.getWakeUpAt() != null) {
                                dto.setWakeUpAt(se.getWakeUpAt().atZone(java.time.ZoneOffset.UTC).toInstant().toString());
                            }
                            dto.setOriginalFolderName(se.getOriginalFolderName());
                        });
            } catch (Exception e) {
                log.debug("Failed to enrich snooze schedule for UID {}: {}", dto.getUid(), e.getMessage());
            }
        }

        // Read Receipt Inspection & Enrichment
        try {
            String[] receiptIdHeaders = message.getHeader("X-BNX-Read-Receipt-Id");
            if (receiptIdHeaders != null && receiptIdHeaders.length > 0 && receiptIdHeaders[0] != null && !receiptIdHeaders[0].trim().isEmpty()) {
                dto.setReadReceiptId(receiptIdHeaders[0].trim());
                dto.setReadReceiptRequested(true);
            }
            String[] dispHeaders = message.getHeader("Disposition-Notification-To");
            if (dispHeaders != null && dispHeaders.length > 0 && dispHeaders[0] != null && !dispHeaders[0].trim().isEmpty()) {
                dto.setReadReceiptRequested(true);
                if (dto.getReadReceiptSender() == null) {
                    dto.setReadReceiptSender(extractEmailAddress(dispHeaders[0]));
                }
            }

            if (readReceiptService != null) {
                if ("SENT".equalsIgnoreCase(dto.getCategory()) || "Sent".equalsIgnoreCase(normFolder)) {
                    readReceiptService.enrichSentEmailDtoWithReceipt(dto, userEmail);
                } else {
                    readReceiptService.enrichEmailDtoWithReceipt(dto, userEmail);
                }
            }
        } catch (Exception e) {
            log.debug("Failed to enrich read receipt for UID {}: {}", dto.getUid(), e.getMessage());
        }

        return dto;
    }

    public String extractMessageId(Message message) {
        if (message == null) return null;
        try {
            if (message instanceof MimeMessage mimeMsg) {
                String msgId = mimeMsg.getMessageID();
                if (msgId != null && !msgId.trim().isEmpty()) {
                    return cleanMessageId(msgId);
                }
            }
            String[] headers = message.getHeader("Message-ID");
            if (headers != null && headers.length > 0 && headers[0] != null && !headers[0].trim().isEmpty()) {
                return cleanMessageId(headers[0]);
            }
        } catch (Exception e) {
            log.debug("Could not extract Message-ID: {}", e.getMessage());
        }
        return null;
    }

    public String cleanMessageId(String messageId) {
        if (messageId == null) return null;
        String clean = messageId.trim();
        if (clean.startsWith("<") && clean.endsWith(">")) {
            clean = clean.substring(1, clean.length() - 1).trim();
        }
        return clean;
    }

    public String sha256Hex(String text) {
        if (text == null) return "";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (Exception e) {
            return String.valueOf(text.hashCode());
        }
    }

    public String generateEmailFingerprint(String sender, String recipient, java.util.Date sentDate, java.util.Date receivedDate, String subject, String body) {
        String cleanSender = sender != null ? sender.trim().toLowerCase() : "";
        String cleanRecipient = recipient != null ? recipient.trim().toLowerCase() : "";
        long timestamp = sentDate != null ? sentDate.getTime() : (receivedDate != null ? receivedDate.getTime() : 0L);
        String cleanSubject = subject != null ? subject.trim() : "";
        String cleanBodyHash = body != null ? sha256Hex(body.trim()) : "";

        return "fp:" + sha256Hex(cleanSender + "|" + cleanRecipient + "|" + timestamp + "|" + cleanSubject + "|" + cleanBodyHash);
    }

    public String getMessageIdentifier(Message message, String recipient) {
        String msgId = extractMessageId(message);
        if (msgId != null && !msgId.isEmpty()) {
            return msgId;
        }
        try {
            Address[] from = message.getFrom();
            String sender = from != null && from.length > 0 ? extractEmailAddress(from[0].toString()) : "";
            java.util.Date sentDate = message.getSentDate();
            java.util.Date receivedDate = message.getReceivedDate();
            String subject = message.getSubject();
            String[] content = extractContent(message);
            String body = content != null && content.length > 0 ? content[0] : "";
            return generateEmailFingerprint(sender, recipient, sentDate, receivedDate, subject, body);
        } catch (Exception e) {
            log.warn("Failed to generate fallback fingerprint: {}", e.getMessage());
            return "msg-fp-" + message.getMessageNumber();
        }
    }

    /**
     * Process incoming emails in INBOX:
     * Analyzes every message with SpamClassifierService.
     * Moves genuine spam, phishing, spoofed emails, malicious attachments,
     * blocked, and unsubscribed senders to Spam folder idempotently.
     * Keeps legitimate emails, promotional emails (unless unsubscribed),
     * and known contacts in INBOX.
     * Categorizes uncertain/suspicious first-time senders as REVIEW.
     */
    private void processIncomingAndSpamEmails(Store store, String userEmail) {
        if (store == null || userEmail == null || userEmail.trim().isEmpty()) return;

        String cleanUser = userEmail.trim().toLowerCase();
        long nowMs = System.currentTimeMillis();
        Long lastRun = lastProcessedUserTime.get(cleanUser);
        // Throttle full folder spam processing to at most once every 60 seconds per user
        // This prevents rapid or concurrent inbox requests from locking Dovecot mailboxes and timing out
        if (lastRun != null && (nowMs - lastRun) < 60000L) {
            return;
        }

        synchronized (userEmail.intern()) {
            // Re-check after acquiring monitor to prevent stampedes
            Long recheckLastRun = lastProcessedUserTime.get(cleanUser);
            if (recheckLastRun != null && (System.currentTimeMillis() - recheckLastRun) < 60000L) {
                return;
            }
            lastProcessedUserTime.put(cleanUser, System.currentTimeMillis());

            Folder inbox = null;
            Folder spamFolder = null;
            try {
                inbox = store.getFolder("INBOX");
                if (!inbox.exists() || inbox.getMessageCount() == 0) {
                    return;
                }

                inbox.open(Folder.READ_WRITE);

                String spamName = resolveSpamFolderName(store);
                spamFolder = store.getFolder(spamName);
                if (!spamFolder.exists()) {
                    spamFolder.create(Folder.HOLDS_MESSAGES);
                }
                if (!spamFolder.isOpen()) {
                    spamFolder.open(Folder.READ_WRITE);
                }

                // Preload existing message identifiers in Spam to prevent duplicates
                Set<String> existingSpamIdentifiers = new HashSet<>();
                try {
                    int spamCount = spamFolder.getMessageCount();
                    if (spamCount > 0) {
                        Message[] spamMsgs = spamFolder.getMessages();
                        FetchProfile fp = new FetchProfile();
                        fp.add(FetchProfile.Item.ENVELOPE);
                        fp.add("Message-ID");
                        spamFolder.fetch(spamMsgs, fp);
                        for (Message sm : spamMsgs) {
                            try {
                                String id = extractMessageId(sm);
                                if (id != null && !id.isEmpty()) {
                                    existingSpamIdentifiers.add(id);
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception e) {
                    log.warn("Could not preload spam identifiers: {}", e.getMessage());
                }

                Message[] messages = inbox.getMessages();
                boolean inboxModified = false;

                // Use FetchProfile for fast bulk header inspection
                FetchProfile fp = new FetchProfile();
                fp.add(FetchProfile.Item.ENVELOPE);
                fp.add(FetchProfile.Item.FLAGS);
                fp.add("Message-ID");
                fp.add("Authentication-Results");
                fp.add("Received-SPF");
                fp.add("DKIM-Signature");
                fp.add("List-Unsubscribe");
                fp.add("Precedence");
                inbox.fetch(messages, fp);

                for (Message msg : messages) {
                    try {
                        if (msg.isSet(Flags.Flag.DELETED) || msg.isExpunged()) {
                            continue;
                        }

                        String messageId = getMessageIdentifier(msg, userEmail);

                        // If already analyzed and classified in a previous run, leave message and flags completely untouched
                        if (messageId != null && processedEmailRepository.existsByUserEmailAndMessageIdentifier(userEmail, messageId)) {
                            continue;
                        }

                        // Capture the original SEEN state before classification & body extraction
                        boolean wasSeen = msg.isSet(Flags.Flag.SEEN);

                        Address[] from = msg.getFrom();
                        String senderLower = (from != null && from.length > 0) ?
                                extractEmailAddress(from[0].toString()).toLowerCase() : "";

                        // Classify message with the multi-signal classification engine
                        SpamClassificationResult classification = spamClassifierService.classify(msg, userEmail);

                        if (classification.getVerdict() == SpamClassificationResult.Verdict.SPAM) {
                            boolean alreadyProcessedInDb = messageId != null &&
                                    processedEmailRepository.existsByUserEmailAndMessageIdentifier(userEmail, messageId);
                            boolean alreadyInSpam = (messageId != null && existingSpamIdentifiers.contains(messageId));

                            if (alreadyProcessedInDb || alreadyInSpam) {
                                log.info("Message [{}] already processed/exists in Spam for recipient {}. Skipping duplicate insert.", messageId, userEmail);
                            } else {
                                // Preserve original read/unread flag when routing to Spam
                                if (!wasSeen && msg.isSet(Flags.Flag.SEEN)) {
                                    try { msg.setFlag(Flags.Flag.SEEN, false); } catch (Exception ignored) {}
                                }
                                inbox.copyMessages(new Message[]{msg}, spamFolder);
                                log.info("✓ Automatically routed spam message [{}] from {} to Spam for recipient {}. Reasons: {}",
                                        messageId, senderLower, userEmail, classification.getReasons());
                                if (messageId != null) {
                                    existingSpamIdentifiers.add(messageId);
                                }

                                try {
                                    ProcessedEmail pe = ProcessedEmail.builder()
                                            .userEmail(userEmail)
                                            .messageIdentifier(messageId != null ? messageId : ("msg-" + System.currentTimeMillis()))
                                            .senderEmail(senderLower)
                                            .subject(msg.getSubject())
                                            .folder("SPAM")
                                            .processedAt(LocalDateTime.now())
                                            .build();
                                    processedEmailRepository.save(pe);
                                } catch (Exception dbEx) {
                                    log.warn("Processed email save note: {}", dbEx.getMessage());
                                }
                            }

                            // Mark deleted in INBOX so it is removed from INBOX
                            msg.setFlag(Flags.Flag.DELETED, true);
                            inboxModified = true;
                        } else {
                            // Non-spam message (INBOX or REVIEW)
                            // Crucial: If message was originally unread, restore unread flag so background scanning never marks emails as Read
                            if (!wasSeen && msg.isSet(Flags.Flag.SEEN)) {
                                try { msg.setFlag(Flags.Flag.SEEN, false); } catch (Exception ignored) {}
                            }

                            try {
                                if (messageId != null && !processedEmailRepository.existsByUserEmailAndMessageIdentifier(userEmail, messageId)) {
                                    ProcessedEmail pe = ProcessedEmail.builder()
                                            .userEmail(userEmail)
                                            .messageIdentifier(messageId)
                                            .senderEmail(senderLower)
                                            .subject(msg.getSubject())
                                            .folder(classification.getVerdict() == SpamClassificationResult.Verdict.REVIEW ? "REVIEW" : "INBOX")
                                            .processedAt(LocalDateTime.now())
                                            .build();
                                    processedEmailRepository.save(pe);
                                }
                            } catch (Exception dbEx) {
                                log.debug("Processed email note: {}", dbEx.getMessage());
                            }
                        }
                    } catch (Exception ex) {
                        log.warn("Error processing inbox message for classification: {}", ex.getMessage());
                    }
                }

                if (inboxModified) {
                    inbox.expunge();
                }

            } catch (Exception e) {
                log.error("Failed to process incoming emails for user {}: {}", userEmail, e.getMessage(), e);
            } finally {
                try { if (spamFolder != null && spamFolder.isOpen()) spamFolder.close(false); } catch (Exception ignored) {}
                try { if (inbox != null && inbox.isOpen()) inbox.close(false); } catch (Exception ignored) {}
            }
        }
    }

    private void processUnsubscribedEmails(Store store, String userEmail) {
        processIncomingAndSpamEmails(store, userEmail);
    }

    private String extractEmailAddress(String fromHeader) {
        if (fromHeader == null) return null;
        if (fromHeader.contains("<") && fromHeader.contains(">")) {
            return fromHeader.substring(fromHeader.indexOf("<") + 1, fromHeader.indexOf(">")).trim();
        }
        return fromHeader.trim();
    }

    private String categorizeEmail(Message message, String userEmail) {
        if (message == null) return "PRIMARY";
        try {
            SpamClassificationResult res = spamClassifierService.classify(message, userEmail);
            return res.getCategory() != null ? res.getCategory() : "PRIMARY";
        } catch (Exception e) {
            log.warn("Failed to categorize email: {}", e.getMessage());
            return "PRIMARY";
        }
    }

    private String categorizeEmail(Message message) {
        return categorizeEmail(message, null);
    }

    private String safeExtractFromRaw(Message message) {
        try {
            Address[] from = message.getFrom();
            if (from != null && from.length > 0) {
                return from[0].toString();
            }
        } catch (Exception e) {
            log.debug("Fallback to raw From header: {}", e.getMessage());
        }
        try {
            String[] raw = message.getHeader("From");
            if (raw != null && raw.length > 0 && raw[0] != null) {
                return raw[0].trim();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String safeExtractAddresses(Message message, Message.RecipientType type, String headerName) {
        try {
            Address[] addrs = message.getRecipients(type);
            if (addrs != null && addrs.length > 0) {
                StringBuilder sb = new StringBuilder();
                for (Address addr : addrs) {
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(addr.toString());
                }
                return sb.toString();
            }
        } catch (Exception e) {
            log.debug("Fallback to raw {} header: {}", headerName, e.getMessage());
        }
        try {
            String[] raw = message.getHeader(headerName);
            if (raw != null && raw.length > 0) {
                return String.join(", ", raw).trim();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private Date safeExtractSentDate(Message message) {
        try {
            Date sent = message.getSentDate();
            if (sent != null) return sent;
        } catch (Exception ignored) {}
        try {
            String[] rawDates = message.getHeader("Date");
            if (rawDates != null && rawDates.length > 0 && rawDates[0] != null) {
                return new jakarta.mail.internet.MailDateFormat().parse(rawDates[0].trim());
            }
        } catch (Exception ignored) {}
        return null;
    }

    private Date safeExtractReceivedDate(Message message, Date fallbackSentDate) {
        try {
            Date rec = message.getReceivedDate();
            if (rec != null) return rec;
        } catch (Exception ignored) {}
        return fallbackSentDate;
    }

    private String[] extractContent(Message message) throws MessagingException, IOException {
        StringBuilder plainBuf = new StringBuilder();
        StringBuilder htmlBuf = new StringBuilder();
        extractContentFromPart(message, plainBuf, htmlBuf, 0);
        String plain = plainBuf.toString();
        String html = htmlBuf.toString();
        if (plain.isEmpty() && !html.isEmpty()) plain = html.replaceAll("<[^>]*>", "").trim();
        return new String[]{plain, html};
    }

    private void extractContentFromPart(Part part, StringBuilder plainBuf, StringBuilder htmlBuf, int depth) {
        if (part == null || depth > 8) return;
        try {
            if (!part.isMimeType("multipart/*") && Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) {
                return;
            }
            Object content = null;
            try {
                content = part.getContent();
            } catch (java.io.UnsupportedEncodingException | java.nio.charset.UnsupportedCharsetException encEx) {
                try (java.io.InputStream is = part.getInputStream()) {
                    content = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                } catch (Exception ignored) {}
            }

            if (content instanceof Multipart mp) {
                for (int i = 0; i < mp.getCount(); i++) {
                    extractContentFromPart(mp.getBodyPart(i), plainBuf, htmlBuf, depth + 1);
                }
            } else if (content instanceof Part nestedPart) {
                extractContentFromPart(nestedPart, plainBuf, htmlBuf, depth + 1);
            } else {
                String text = null;
                if (content instanceof String s) {
                    text = s;
                } else if (content instanceof java.io.InputStream is) {
                    try (is) {
                        text = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                    }
                }
                if (text != null) {
                    if (part.isMimeType("text/html") && htmlBuf.isEmpty()) {
                        htmlBuf.append(text);
                    } else if ((part.isMimeType("text/plain") || !part.isMimeType("text/html")) && plainBuf.isEmpty()) {
                        plainBuf.append(text);
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("Failed to extract MIME part at depth {}: {}", depth, ex.getMessage());
        }
    }

    private boolean hasAttachments(Part part) throws MessagingException, IOException {
        if (part.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) part.getContent();
            for (int i = 0; i < mp.getCount(); i++) {
                if (hasAttachments(mp.getBodyPart(i))) return true;
            }
        } else {
            String name = part.getFileName();
            if (name != null && !name.trim().isEmpty()) {
                return true;
            }
            String disp = part.getDisposition();
            if (disp != null && (disp.toLowerCase().contains(Part.ATTACHMENT.toLowerCase()) || disp.toLowerCase().contains(Part.INLINE.toLowerCase()))) {
                if (name != null && !name.trim().isEmpty()) return true;
            } else if (part.isMimeType("message/rfc822") || part.isMimeType("message/delivery-status") || part.isMimeType("text/rfc822-headers")) {
                return true;
            }
        }
        return false;
    }

    private List<String> extractAttachments(Part part) throws MessagingException, IOException {
        List<String> names = new ArrayList<>();
        if (part.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) part.getContent();
            for (int i = 0; i < mp.getCount(); i++) names.addAll(extractAttachments(mp.getBodyPart(i)));
        } else {
            String disp = part.getDisposition();
            String name = part.getFileName();
            if (name != null && !name.trim().isEmpty()) {
                String cleanName = jakarta.mail.internet.MimeUtility.decodeText(name).trim().replaceAll("^\"|\"$", "");
                if (!cleanName.isEmpty() && !names.contains(cleanName)) {
                    names.add(cleanName);
                }
            } else if (disp != null && (disp.toLowerCase().contains(Part.ATTACHMENT.toLowerCase()) || disp.toLowerCase().contains(Part.INLINE.toLowerCase()))) {
                if (name != null && !name.trim().isEmpty()) {
                    String cleanName = jakarta.mail.internet.MimeUtility.decodeText(name).trim().replaceAll("^\"|\"$", "");
                    if (!cleanName.isEmpty() && !names.contains(cleanName)) {
                        names.add(cleanName);
                    }
                }
            } else if (part.isMimeType("message/rfc822")) {
                String fallback = name != null ? jakarta.mail.internet.MimeUtility.decodeText(name).trim().replaceAll("^\"|\"$", "") : "original_message.eml";
                if (!names.contains(fallback)) names.add(fallback);
            } else if (part.isMimeType("message/delivery-status") || part.isMimeType("text/rfc822-headers")) {
                String fallback = name != null ? jakarta.mail.internet.MimeUtility.decodeText(name).trim().replaceAll("^\"|\"$", "") : "delivery_status.txt";
                if (!names.contains(fallback)) names.add(fallback);
            }
        }
        return names;
    }

    public Store connect(String email, String password) throws MessagingException {
        Properties props = new Properties();
        props.put("mail.imap.host", imapHost);
        props.put("mail.imap.port", String.valueOf(imapPort));
        props.put("mail.imap.ssl.enable", String.valueOf(imapSslEnable));
        props.put("mail.debug", String.valueOf(imapDebug));
        if (imapSslEnable) {
            props.put("mail.imap.ssl.trust", "*");
        }
        // Set connection and socket timeouts to prevent hanging threads for both imap and imaps
        props.put("mail.imap.connectiontimeout", "10000");
        props.put("mail.imap.timeout", "10000");
        props.put("mail.imap.writetimeout", "10000");
        props.put("mail.imaps.connectiontimeout", "10000");
        props.put("mail.imaps.timeout", "10000");
        props.put("mail.imaps.writetimeout", "10000");
        // Ensure fetching content/body does not inadvertently set the \Seen (Read) flag on IMAP server
        props.put("mail.imap.peek", "true");
        props.put("mail.imaps.peek", "true");

        Session session = Session.getInstance(props);
        Store store = session.getStore(imapProtocol);
        store.connect(imapHost, imapPort, email, password);
        return store;
    }

    private void cleanupManaged(ManagedImapSession session) {
        if (session != null) {
            try { session.close(); } catch (Exception ignored) {}
        }
    }

    private void cleanupManaged(ManagedImapSession session, Folder... folders) {
        if (folders != null) {
            for (Folder f : folders) {
                if (f != null && f.isOpen()) {
                    try { f.close(false); } catch (Exception ignored) {}
                }
            }
        }
        if (session != null) {
            try { session.close(); } catch (Exception ignored) {}
        }
    }

    private void cleanup(Store store, Folder folder) {
        try { if (folder != null && folder.isOpen()) folder.close(false); } catch (Exception ignored) {}
        try { if (store != null) store.close(); } catch (Exception ignored) {}
    }

    public void downloadAttachment(String email, String password, String folderName, String uid, String fileName, java.io.OutputStream os) {
        ManagedImapSession imapSession = null;
        Map<String, Folder> openFolders = new HashMap<>();
        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            long numericUid = Long.parseLong(uid);
            List<String> candidates = buildLookupFolderCandidates(store, folderName);
            for (String role : new String[]{"Trash", "Spam"}) {
                for (String v : resolveAllFoldersForRole(store, role)) {
                    if (!candidates.contains(v)) candidates.add(v);
                }
            }
            Message message = findMessageAcrossCandidates(store, openFolders, numericUid, candidates);
            if (message == null) throw new MailException("Email with UID " + uid + " not found");
            if (message.getContent() instanceof Multipart) findAndWriteAttachment((Multipart) message.getContent(), fileName, os);
            else throw new MailException("No attachments found");
        } catch (MailException me) {
            throw me;
        } catch (Exception e) {
            log.error("Download failed for UID {}: {}", uid, e.getMessage());
            throw wrapMailException("Download failed", e);
        } finally {
            closeCachedFolders(openFolders);
            cleanupManaged(imapSession, null);
        }
    }

    private boolean findAndWriteAttachment(Multipart mp, String name, java.io.OutputStream os) throws MessagingException, IOException {
        String targetName = name != null ? name.trim().replaceAll("^\"|\"$", "") : "";
        for (int i = 0; i < mp.getCount(); i++) {
            BodyPart bp = mp.getBodyPart(i);
            String fn = bp.getFileName();
            String decodedFn = fn != null ? jakarta.mail.internet.MimeUtility.decodeText(fn) : null;
            
            if (decodedFn == null) {
                if (bp.isMimeType("message/rfc822")) decodedFn = "original_message.eml";
                else if (bp.isMimeType("message/delivery-status") || bp.isMimeType("text/rfc822-headers")) decodedFn = "delivery_status.txt";
            }
            
            if (decodedFn != null) {
                String cleanDecodedFn = decodedFn.trim().replaceAll("^\"|\"$", "");
                String baseDecoded = new java.io.File(cleanDecodedFn).getName();
                String baseTarget = new java.io.File(targetName).getName();
                if (cleanDecodedFn.equalsIgnoreCase(targetName) || baseDecoded.equalsIgnoreCase(baseTarget)) {
                    bp.getDataHandler().getInputStream().transferTo(os);
                    return true;
                }
            }
            if (bp.isMimeType("multipart/*")) {
                if (findAndWriteAttachment((Multipart) bp.getContent(), name, os)) return true;
            }
        }
        return false;
    }

    @Transactional
    public void unsubscribeSender(String userEmail, String senderEmail) {
        log.info("Unsubscribing/blocking sender {} for user {}", senderEmail, userEmail);
        String cleanEmail = extractEmailAddress(senderEmail);
        if (cleanEmail == null || cleanEmail.isEmpty()) {
            throw new IllegalArgumentException("Invalid sender email address");
        }
        cleanEmail = cleanEmail.toLowerCase();
        if (!blockedContactRepository.existsByUserEmailAndBlockedEmail(userEmail, cleanEmail)) {
            BlockedContact blocked = BlockedContact.builder()
                    .userEmail(userEmail)
                    .blockedEmail(cleanEmail)
                    .blockedAt(LocalDateTime.now())
                    .build();
            blockedContactRepository.save(blocked);
        }
        spamClassifierService.recordSenderReputation(userEmail, cleanEmail, "UNSUBSCRIBED", "User unsubscribed from sender");
    }

    @Transactional
    public void subscribeSender(String userEmail, String senderEmail) {
        log.info("Subscribing/unblocking sender {} for user {}", senderEmail, userEmail);
        String cleanEmail = extractEmailAddress(senderEmail);
        if (cleanEmail == null || cleanEmail.isEmpty()) {
            throw new IllegalArgumentException("Invalid sender email address");
        }
        cleanEmail = cleanEmail.toLowerCase();
        blockedContactRepository.deleteByUserEmailAndBlockedEmail(userEmail, cleanEmail);
        spamClassifierService.recordSenderReputation(userEmail, cleanEmail, "TRUSTED", "User subscribed to sender");
    }

    public List<String> getBlockedSenders(String userEmail) {
        log.info("Fetching blocked senders for user {}", userEmail);
        return blockedContactRepository.findByUserEmail(userEmail).stream()
                .map(BlockedContact::getBlockedEmail)
                .map(String::toLowerCase)
                .toList();
    }

    public com.btctech.mailapp.dto.AnalyticsDTO getAnalytics(String email, String password, String timezoneId) {
        log.info("Fetching analytics for: {} with timezone: {}", email, timezoneId);
        ManagedImapSession imapSession = null;
        com.btctech.mailapp.dto.AnalyticsDTO analytics = new com.btctech.mailapp.dto.AnalyticsDTO();
        
        java.util.Map<String, Integer> folderCounts = new java.util.HashMap<>();
        java.util.Map<String, Integer> receivedByDate = new java.util.HashMap<>();
        java.util.Map<String, Integer> sentByDate = new java.util.HashMap<>();
        java.util.Map<String, Integer> receivedByMonth = new java.util.HashMap<>();
        java.util.Map<String, Integer> sentByMonth = new java.util.HashMap<>();
        java.util.Map<String, Integer> topSenders = new java.util.HashMap<>();
        java.util.Map<String, Integer> topReceivers = new java.util.HashMap<>();

        try {
            imapSession = openManagedSession(email, password);
            Store store = imapSession.getStore();
            String[] commonFolders = {"INBOX", resolveSentFolderName(store), resolveDraftsFolderName(store), resolveSpamFolderName(store), resolveTrashFolderName(store), resolveArchiveFolderName(store)};
            String[] folderLabels = {"INBOX", "Sent", "Drafts", "Spam", "Trash", "Archive"};

            for (int i = 0; i < commonFolders.length; i++) {
                Folder f = null;
                try {
                    f = store.getFolder(commonFolders[i]);
                    if (f.exists()) {
                        folderCounts.put(folderLabels[i], f.getMessageCount());
                        
                        // Process timeline/senders for Inbox and Sent (limit to last 1000 for performance)
                        if (folderLabels[i].equals("INBOX") || folderLabels[i].equals("Sent")) {
                            f.open(Folder.READ_ONLY);
                            int count = f.getMessageCount();
                            int start = Math.max(1, count - 1000 + 1);
                            if (count > 0) {
                                Message[] msgs = f.getMessages(start, count);
                                FetchProfile fp = new FetchProfile();
                                fp.add(FetchProfile.Item.ENVELOPE);
                                f.fetch(msgs, fp);

                                java.text.SimpleDateFormat dateFormat = new java.text.SimpleDateFormat("yyyy-MM-dd");
                                java.text.SimpleDateFormat monthFormat = new java.text.SimpleDateFormat("yyyy-MM");
                                
                                if (timezoneId != null && !timezoneId.isEmpty()) {
                                    try {
                                        java.util.TimeZone tz = java.util.TimeZone.getTimeZone(timezoneId);
                                        dateFormat.setTimeZone(tz);
                                        monthFormat.setTimeZone(tz);
                                    } catch (Exception tzEx) {
                                        log.warn("Invalid timezone: {}, defaulting to system timezone", timezoneId);
                                    }
                                }

                                for (Message msg : msgs) {
                                    try {
                                        java.util.Date receivedDate = msg.getReceivedDate();
                                        if (receivedDate == null) receivedDate = msg.getSentDate();
                                        if (receivedDate == null) receivedDate = new java.util.Date(); // Robust fallback so message isn't skipped
                                        
                                        if (receivedDate != null) {
                                            String dStr = dateFormat.format(receivedDate);
                                            String mStr = monthFormat.format(receivedDate);

                                            if (folderLabels[i].equals("INBOX")) {
                                                receivedByDate.put(dStr, receivedByDate.getOrDefault(dStr, 0) + 1);
                                                receivedByMonth.put(mStr, receivedByMonth.getOrDefault(mStr, 0) + 1);
                                                
                                                Address[] froms = msg.getFrom();
                                                if (froms != null && froms.length > 0) {
                                                    String fromEmail = extractEmailAddress(froms[0].toString());
                                                    if (fromEmail != null) {
                                                        topSenders.put(fromEmail, topSenders.getOrDefault(fromEmail, 0) + 1);
                                                    }
                                                }
                                            } else {
                                                sentByDate.put(dStr, sentByDate.getOrDefault(dStr, 0) + 1);
                                                sentByMonth.put(mStr, sentByMonth.getOrDefault(mStr, 0) + 1);
                                                
                                                Address[] tos = msg.getRecipients(Message.RecipientType.TO);
                                                if (tos != null && tos.length > 0) {
                                                    for (Address to : tos) {
                                                        String toEmail = extractEmailAddress(to.toString());
                                                        if (toEmail != null) {
                                                            topReceivers.put(toEmail, topReceivers.getOrDefault(toEmail, 0) + 1);
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    } catch (Exception e) {
                                        // Ignore individual message parse errors
                                    }
                                }
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.warn("Analytics: failed to process folder {}", commonFolders[i], ex);
                } finally {
                    if (f != null && f.isOpen()) {
                        try { f.close(false); } catch (Exception ignored) {}
                    }
                }
            }

            analytics.setFolderCounts(folderCounts);
            analytics.setReceivedByDate(receivedByDate);
            analytics.setSentByDate(sentByDate);
            analytics.setReceivedByMonth(receivedByMonth);
            analytics.setSentByMonth(sentByMonth);
            analytics.setTopSenders(topSenders);
            analytics.setTopReceivers(topReceivers);

        } catch (Exception e) {
            log.error("Failed to fetch analytics for {}: {}", email, e.getMessage(), e);
            throw wrapMailException("Failed to fetch analytics", e);
        } finally {
            cleanupManaged(imapSession, null);
        }
        
        return analytics;
    }
}