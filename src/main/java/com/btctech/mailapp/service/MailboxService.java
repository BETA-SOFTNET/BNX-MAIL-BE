package com.btctech.mailapp.service;

import com.btctech.mailapp.dto.CreateEmailRequest;
import com.btctech.mailapp.entity.Domain;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.DomainRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.SimpleMailMessage;
import java.io.File;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class MailboxService {
    
    private final MailAccountRepository mailAccountRepository;
    private final DomainRepository domainRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final SessionService sessionService;
    private final JavaMailSender javaMailSender;
    private final WelcomeEmailService welcomeEmailService;
    
    @Value("${mail.domain:bnxmail.com}")
    private String mailDomain;
    
    @Value("${mail.storage.base-path:uploads/mail}")
    private String basePath;
    
    public String resolveStorageBasePath() {
        if (basePath != null && !basePath.trim().isEmpty() && !basePath.trim().equalsIgnoreCase("uploads/mail")) {
            File configuredDir = new File(basePath.trim());
            if (configuredDir.exists() && configuredDir.isDirectory()) {
                return basePath.trim();
            }
        }
        File vmailDir = new File("/var/mail/vmail");
        if (vmailDir.exists() && vmailDir.isDirectory()) {
            return "/var/mail/vmail";
        }
        if (basePath != null && !basePath.trim().isEmpty() && !basePath.trim().equalsIgnoreCase("uploads/mail")) {
            return basePath.trim();
        }
        return "uploads/mail";
    }

    private boolean hasMaildirStructure(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return false;
        }
        return (new File(dir, "Maildir/cur").isDirectory() || new File(dir, "Maildir/new").isDirectory())
                || (new File(dir, "cur").isDirectory() || new File(dir, "new").isDirectory());
    }

    private MailAccount findMailAccountIgnoreCase(String email) {
        if (email == null || email.trim().isEmpty()) {
            return null;
        }
        String clean = email.trim().toLowerCase(java.util.Locale.ROOT);
        MailAccount direct = mailAccountRepository.findByEmail(clean).orElse(null);
        if (direct != null) {
            return direct;
        }
        List<MailAccount> matches = mailAccountRepository.findAllByEmailIgnoreCase(clean);
        if (matches == null || matches.isEmpty()) {
            return null;
        }
        return matches.stream()
                .filter(m -> m != null && !Boolean.FALSE.equals(m.getActive()))
                .findFirst()
                .orElse(matches.get(0));
    }

    @Transactional
    public MailAccount createCustomEmail(User user, CreateEmailRequest request, String plainPassword, String overrideDomain) {
        try {
            validateEmailName(request.getEmailName());
            String activeDomain = (overrideDomain != null && !overrideDomain.trim().isEmpty())
                    ? overrideDomain.trim()
                    : ((mailDomain != null && !mailDomain.trim().isEmpty() && !"btctech.shop".equalsIgnoreCase(mailDomain.trim()))
                            ? mailDomain.trim()
                            : "bnxmail.com");

            log.info("Creating email for user: {}, email_name: {}, domain: {}", 
                user.getUsername(), request.getEmailName(), activeDomain);

            Long domainId = 1L;
            try {
                Domain domain = domainRepository.findByDomain(activeDomain)
                        .orElseGet(() -> {
                            Domain newDomain = new Domain();
                            newDomain.setDomain(activeDomain);
                            return domainRepository.save(newDomain);
                        });
                domainId = domain.getId();
            } catch (Exception e) {
                log.warn("Could not find/create Domain record for {}, using placeholder", activeDomain);
            }

            String fullEmail = (request.getEmailName() + "@" + activeDomain).trim().toLowerCase(java.util.Locale.ROOT);

            List<MailAccount> existingWithEmail = mailAccountRepository.findAllByEmailIgnoreCase(fullEmail);
            if (mailAccountRepository.existsByEmail(fullEmail) || (existingWithEmail != null && !existingWithEmail.isEmpty())) {
                throw new MailException("Email already exists: " + fullEmail);
            }

            List<MailAccount> existingAccounts = mailAccountRepository.findByUserId(user.getId());
            boolean isFirst = existingAccounts == null || existingAccounts.isEmpty();

            String storageBase = resolveStorageBasePath();
            String maildirPath = storageBase + "/" + activeDomain + "/" + request.getEmailName();

            File targetMaildir = new File(maildirPath);
            if (hasMaildirStructure(targetMaildir)) {
                log.warn("[MAILBOX PROVISION] Target Maildir already exists on disk at {} while creating {}; refusing to overwrite existing directory.",
                        maildirPath, fullEmail);
            } else {
                boolean created = createMailboxDirectory(request.getEmailName(), activeDomain);
                if (!created) {
                    throw new MailException("Failed to create mailbox directory");
                }
            }
            
            String storedPassword = "{BLF-CRYPT}" + passwordEncoder.encode(plainPassword);
            
            MailAccount mailAccount = new MailAccount();
            mailAccount.setUserId(user.getId());
            mailAccount.setDomainId(domainId);
            mailAccount.setEmailName(request.getEmailName());
            mailAccount.setEmail(fullEmail);
            mailAccount.setMaildirPath(maildirPath);
            mailAccount.setPassword(storedPassword);

            // Reversible encryption for always-on SMTP access
            try {
                mailAccount.setEncryptedPassword(sessionService.encrypt(plainPassword));
            } catch (Exception e) {
                log.error("Failed to encrypt SMTP password during account creation: {}", e.getMessage());
            }
            
            long limitInBytes = 1073741824L; // 1GB
            if (com.btctech.mailapp.entity.AccountType.BUSINESS.equals(user.getAccountType())) {
                limitInBytes = 53687091200L; // 50GB
            } else if (com.btctech.mailapp.entity.AccountType.CHILD.equals(user.getAccountType())) {
                limitInBytes = 524288000L; // 500MB
            }
            mailAccount.setStorageLimit(limitInBytes);
            mailAccount.setStorageUsed(0L);
            mailAccount.setQuota(limitInBytes);
            
            mailAccount.setIsPrimary(isFirst || Boolean.TRUE.equals(request.getIsPrimary()));
            mailAccount.setActive(true);
            
            mailAccount = mailAccountRepository.save(mailAccount);
            
            // Only populate missing user.email; never overwrite an existing user's primary/legacy mailbox address
            if (user.getEmail() == null || user.getEmail().trim().isEmpty()) {
                user.setEmail(fullEmail);
                userRepository.save(user);
            }

            // Send welcome email to the newly created mailbox
            try {
                welcomeEmailService.sendWelcomeEmail(user, mailAccount, plainPassword);
            } catch (Exception e) {
                log.error("Failed to send welcome email to new mailbox {}: {}", fullEmail, e.getMessage());
            }
            
            return mailAccount;
            
        } catch (MailException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to create email: {}", e.getMessage(), e);
            throw new MailException("Failed to create email: " + e.getMessage());
        }
    }
    
    public boolean createMailboxDirectory(String emailName, String activeDomain) {
        try {
            String storageBase = resolveStorageBasePath();
            File domainDir = new File(storageBase, activeDomain);
            if (!domainDir.exists()) {
                domainDir.mkdirs();
            }

            File maildirBase = new File(domainDir, emailName);
            if (hasMaildirStructure(maildirBase)) {
                log.debug("[MAILBOX PROVISION] Existing Maildir already present at {}; skipping directory recreation.",
                        maildirBase.getAbsolutePath());
                return true;
            }

            File maildir = new File(maildirBase, "Maildir");

            // Create standard Maildir subdirectories in both locations to satisfy any Dovecot layout
            String[] subdirs = {"new", "cur", "tmp"};
            for (String sub : subdirs) {
                new File(maildir, sub).mkdirs();
                new File(maildirBase, sub).mkdirs();
            }

            String[] folders = {"Sent", "Drafts", "Trash", "Spam", "Archive"};
            for (String folder : folders) {
                for (String sub : subdirs) {
                    new File(maildir, "." + folder + "/" + sub).mkdirs();
                    new File(maildirBase, "." + folder + "/" + sub).mkdirs();
                }
            }

            String os = System.getProperty("os.name").toLowerCase();
            if (!os.contains("mac") && !os.contains("win")) {
                try {
                    String[] chownDomainCmd = {"chown", "vmail:vmail", domainDir.getAbsolutePath()};
                    Runtime.getRuntime().exec(chownDomainCmd).waitFor();

                    String[] chownCmd = {"chown", "-R", "vmail:vmail", maildirBase.getAbsolutePath()};
                    Runtime.getRuntime().exec(chownCmd).waitFor();

                    String[] chmodCmd = {"chmod", "-R", "770", maildirBase.getAbsolutePath()};
                    Runtime.getRuntime().exec(chmodCmd).waitFor();

                    String[] chmodDomainCmd = {"chmod", "775", domainDir.getAbsolutePath()};
                    Runtime.getRuntime().exec(chmodDomainCmd).waitFor();
                } catch (Exception e) {
                    log.warn("⚠ Could not change ownership/permissions for mailbox {}: {}", maildirBase.getAbsolutePath(), e.getMessage());
                }
            }

            maildirBase.setReadable(true, false);
            maildirBase.setWritable(true, false);
            maildirBase.setExecutable(true, false);

            maildir.setReadable(true, false);
            maildir.setWritable(true, false);
            maildir.setExecutable(true, false);
            return true;
        } catch (Exception e) {
            log.error("Failed to create mailbox directory: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Idempotently ensure the user's virtual mailbox directory exists without ever overwriting
     * or replacing an existing populated Maildir path.
     */
    public void ensureMailboxProvisioned(String email) {
        if (email == null || email.trim().isEmpty() || !email.contains("@")) return;
        try {
            String cleanEmail = email.trim().toLowerCase(java.util.Locale.ROOT);
            String emailName = cleanEmail.substring(0, cleanEmail.indexOf('@')).trim();
            String domain = cleanEmail.substring(cleanEmail.indexOf('@') + 1).trim();

            String storageBase = resolveStorageBasePath();
            String expectedPath = storageBase + "/" + domain + "/" + emailName;
            File expectedDir = new File(expectedPath);

            MailAccount existingAccount = findMailAccountIgnoreCase(cleanEmail);
            if (existingAccount != null && existingAccount.getMaildirPath() != null
                    && !existingAccount.getMaildirPath().trim().isEmpty()) {
                String currentPath = existingAccount.getMaildirPath().trim();
                File currentDir = new File(currentPath);
                if (hasMaildirStructure(currentDir)) {
                    if (!currentDir.getAbsolutePath().equals(expectedDir.getAbsolutePath())
                            && hasMaildirStructure(expectedDir)) {
                        log.warn("[MAILBOX PROVISION] Both existing Maildir '{}' and standard path '{}' exist for {}; preserving configured Maildir without overwriting.",
                                currentPath, expectedPath, cleanEmail);
                    }
                    return;
                }
            }

            // Before creating anything new, look for an existing Maildir under candidate locations
            java.util.List<File> candidates = new java.util.ArrayList<>();
            candidates.add(expectedDir);
            if (existingAccount != null && existingAccount.getMaildirPath() != null
                    && existingAccount.getMaildirPath().trim().startsWith("uploads/mail/")) {
                String rel = existingAccount.getMaildirPath().trim().substring("uploads/mail/".length());
                candidates.add(new File(storageBase, rel));
            }
            if (basePath != null && !basePath.trim().isEmpty() && !basePath.trim().equals(storageBase)) {
                candidates.add(new File(basePath.trim() + "/" + domain + "/" + emailName));
            }

            for (File candidate : candidates) {
                if (hasMaildirStructure(candidate)) {
                    if (existingAccount != null && (existingAccount.getMaildirPath() == null
                            || existingAccount.getMaildirPath().trim().isEmpty()
                            || !hasMaildirStructure(new File(existingAccount.getMaildirPath().trim())))) {
                        existingAccount.setMaildirPath(candidate.getPath());
                        mailAccountRepository.save(existingAccount);
                        log.info("[MAILBOX PROVISION] Restored maildir_path in DB for {} to existing Maildir {}",
                                cleanEmail, candidate.getPath());
                    }
                    return;
                }
            }

            if ("bnxmail.com".equalsIgnoreCase(domain)) {
                File legacyDir = new File(storageBase + "/btctech.shop/" + emailName);
                if (hasMaildirStructure(legacyDir)) {
                    log.warn("[MAILBOX PROVISION] Legacy btctech.shop Maildir found at {} while provisioning {} at {}; check mailbox domain mapping or consolidate with doveadm.",
                            legacyDir.getAbsolutePath(), cleanEmail, expectedPath);
                }
            }

            log.info("[MAILBOX PROVISION] Initializing missing Maildir structure for: {}", cleanEmail);
            createMailboxDirectory(emailName, domain);

            if (existingAccount != null && (existingAccount.getMaildirPath() == null
                    || existingAccount.getMaildirPath().trim().isEmpty()
                    || !hasMaildirStructure(new File(existingAccount.getMaildirPath().trim())))) {
                if (new File("/var/mail/vmail").isDirectory() || expectedDir.exists()) {
                    existingAccount.setMaildirPath(expectedPath);
                    mailAccountRepository.save(existingAccount);
                    log.info("[MAILBOX PROVISION] Set maildir_path in DB for {} to {}", cleanEmail, expectedPath);
                }
            }
        } catch (Exception e) {
            log.warn("[MAILBOX PROVISION] Note during mailbox provisioning check for {}: {}", email, e.getMessage());
        }
    }
    
    private void validateEmailName(String emailName) {
        if (emailName == null || emailName.isEmpty()) throw new MailException("Email name is required");
        if (!emailName.equals(emailName.toLowerCase())) throw new MailException("Email name must be lowercase");
        if (!emailName.matches("^[a-z0-9._-]+$")) throw new MailException("Email name invalid characters");
        if (emailName.length() < 3 || emailName.length() > 30) throw new MailException("Email name length invalid");
    }
    
    public List<MailAccount> getUserEmails(Long userId) {
        return mailAccountRepository.findByUserId(userId);
    }
    
    public MailAccount getPrimaryEmail(Long userId) {
        return mailAccountRepository.findByUserIdAndIsPrimary(userId, true)
                .orElseThrow(() -> new MailException("No primary email found"));
    }
    
    public MailAccount getMailAccountByEmail(String email) {
        return mailAccountRepository.findByEmail(email)
                .orElseThrow(() -> new MailException("Mail account not found: " + email));
    }
    
    /**
     * Safely resolve any identifier (username, personal email, or alias) to the active mailbox email
     */
    public String resolveMailboxEmail(String identifier) {
        if (identifier == null || identifier.trim().isEmpty()) {
            return identifier;
        }
        String clean = identifier.trim().toLowerCase(java.util.Locale.ROOT);
        // 1. Direct match in mail accounts (case-insensitive)
        MailAccount directAccount = findMailAccountIgnoreCase(clean);
        if (directAccount != null && directAccount.getEmail() != null) {
            return directAccount.getEmail();
        }

        // 2. Resolve via user
        try {
            User user = userRepository.findByEmail(clean)
                    .or(() -> userRepository.findFirstByEmailIgnoreCase(clean))
                    .or(() -> userRepository.findByUsername(clean))
                    .or(() -> userRepository.findByUsernameIgnoreCase(clean))
                    .orElse(null);
            if (user != null) {
                List<MailAccount> userMailboxes = mailAccountRepository.findByUserId(user.getId());
                if (userMailboxes != null && !userMailboxes.isEmpty()) {
                    MailAccount primary = userMailboxes.stream()
                            .filter(a -> a != null && !Boolean.FALSE.equals(a.getActive()) && Boolean.TRUE.equals(a.getIsPrimary()))
                            .findFirst()
                            .orElseGet(() -> userMailboxes.stream()
                                    .filter(a -> a != null && !Boolean.FALSE.equals(a.getActive()))
                                    .findFirst()
                                    .orElse(userMailboxes.get(0)));
                    if (primary != null && primary.getEmail() != null) {
                        return primary.getEmail();
                    }
                }
            }
        } catch (Exception ignored) {}

        return clean;
    }
    
    @Transactional
    public void setPrimaryEmail(Long userId, Long mailAccountId) {
        log.info("Setting primary email for user: {} to account ID: {}", userId, mailAccountId);
        
        List<MailAccount> accounts = mailAccountRepository.findByUserId(userId);
        for (MailAccount account : accounts) {
            account.setIsPrimary(false);
        }
        mailAccountRepository.saveAll(accounts);
        
        MailAccount primary = mailAccountRepository.findById(mailAccountId)
                .orElseThrow(() -> new MailException("Mail account not found"));
        
        if (!primary.getUserId().equals(userId)) {
            throw new MailException("Unauthorized");
        }
        
        primary.setIsPrimary(true);
        mailAccountRepository.save(primary);
        
        UserRepository userRepo = (UserRepository) userRepository;
        User user = userRepo.findById(userId).orElseThrow();
        user.setEmail(primary.getEmail());
        userRepo.save(user);
 
        log.info("✓ Successfully updated primary email to: {}", primary.getEmail());
    }

    public List<MailAccount> getAllEmails(String domain) {
        if (domain != null && !domain.isEmpty()) {
            return mailAccountRepository.findByEmailEndingWith("@" + domain);
        }
        return mailAccountRepository.findAll();
    }

    @Transactional
    public void saveMailAccount(MailAccount account) {
        mailAccountRepository.save(account);
    }
}