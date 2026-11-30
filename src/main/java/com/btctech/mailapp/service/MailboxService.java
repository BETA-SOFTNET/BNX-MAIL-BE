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
        File vmailDir = new File("/var/mail/vmail");
        if (vmailDir.exists() && vmailDir.isDirectory()) {
            return "/var/mail/vmail";
        }
        if (basePath != null && !basePath.trim().isEmpty() && !basePath.trim().equalsIgnoreCase("uploads/mail")) {
            return basePath.trim();
        }
        return "uploads/mail";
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

            String fullEmail = request.getEmailName() + "@" + activeDomain;
            
            if (mailAccountRepository.existsByEmail(fullEmail)) {
                throw new MailException("Email already exists: " + fullEmail);
            }
            
            String storageBase = resolveStorageBasePath();
            String maildirPath = storageBase + "/" + activeDomain + "/" + request.getEmailName();
            
            boolean created = createMailboxDirectory(request.getEmailName(), activeDomain);
            if (!created) {
                throw new MailException("Failed to create mailbox directory");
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
            
            List<MailAccount> existingAccounts = mailAccountRepository.findByUserId(user.getId());
            boolean isFirst = existingAccounts == null || existingAccounts.isEmpty();
            mailAccount.setIsPrimary(isFirst || Boolean.TRUE.equals(request.getIsPrimary()));
            mailAccount.setActive(true);
            
            mailAccount = mailAccountRepository.save(mailAccount);
            
            if (user.getEmail() == null || user.getEmail().isEmpty() || user.getEmail().endsWith("@btctech.shop")) {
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
     * Idempotently ensure the user's virtual mailbox directory exists with proper permissions on the mail storage.
     */
    public void ensureMailboxProvisioned(String email) {
        if (email == null || email.trim().isEmpty() || !email.contains("@")) return;
        try {
            String cleanEmail = email.trim().toLowerCase();
            String emailName = cleanEmail.substring(0, cleanEmail.indexOf('@')).trim();
            String domain = cleanEmail.substring(cleanEmail.indexOf('@') + 1).trim();

            String storageBase = resolveStorageBasePath();
            File mailboxDir = new File(storageBase + "/" + domain + "/" + emailName);
            boolean hasCur = new File(mailboxDir, "Maildir/cur").exists() || new File(mailboxDir, "cur").exists();
            if (!mailboxDir.exists() || !hasCur) {
                log.info("[MAILBOX PROVISION] Initializing missing Maildir structure for: {}", cleanEmail);
                createMailboxDirectory(emailName, domain);
            }

            // Ensure mailAccount in DB has correct absolute maildirPath on production systems
            mailAccountRepository.findByEmail(cleanEmail).ifPresent(ma -> {
                String expectedPath = storageBase + "/" + domain + "/" + emailName;
                if (ma.getMaildirPath() == null || ma.getMaildirPath().startsWith("uploads/mail") || !ma.getMaildirPath().equals(expectedPath)) {
                    if (new File("/var/mail/vmail").isDirectory()) {
                        ma.setMaildirPath(expectedPath);
                        mailAccountRepository.save(ma);
                        log.info("[MAILBOX PROVISION] Healed maildir_path in DB for {} to {}", cleanEmail, expectedPath);
                    }
                }
            });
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
        String clean = identifier.trim().toLowerCase();
        // 1. Direct match in mail accounts
        java.util.Optional<MailAccount> accountOpt = mailAccountRepository.findByEmail(clean);
        if (accountOpt.isPresent()) {
            return accountOpt.get().getEmail();
        }

        // 2. Resolve via user
        try {
            User user = userRepository.findByEmail(clean)
                    .or(() -> userRepository.findByUsername(clean))
                    .orElse(null);
            if (user != null) {
                List<MailAccount> userMailboxes = mailAccountRepository.findByUserId(user.getId());
                MailAccount primary = userMailboxes.stream()
                        .filter(a -> Boolean.TRUE.equals(a.getIsPrimary()))
                        .findFirst()
                        .orElseGet(() -> !userMailboxes.isEmpty() ? userMailboxes.get(0) : null);
                if (primary != null && primary.getEmail() != null) {
                    return primary.getEmail();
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