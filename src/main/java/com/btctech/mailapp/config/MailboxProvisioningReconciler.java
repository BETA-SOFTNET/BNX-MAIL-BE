package com.btctech.mailapp.config;

import com.btctech.mailapp.service.MailboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Safely reconciles active user accounts missing provisioned MailAccount rows,
 * domain associations, or Maildir directories on backend startup without altering
 * existing emails, credentials, or mailbox ownership.
 */
@Slf4j
@Component
@Order(100)
@RequiredArgsConstructor
@ConditionalOnProperty(name = "mail.provisioning.reconcile-on-startup", havingValue = "true", matchIfMissing = true)
public class MailboxProvisioningReconciler implements ApplicationRunner {

    private final MailboxService mailboxService;

    @Override
    public void run(ApplicationArguments args) {
        try {
            MailboxService.ReconciliationResult result = mailboxService.reconcileUnprovisionedAccounts();
            if (result.provisionedCount() > 0 || result.repairedCount() > 0 || !result.failedAccounts().isEmpty()) {
                log.info("[MAILBOX RECONCILE] Startup summary: checked={}, provisioned={}, repaired={}, healthy={}, skippedInactive={}, failed={}",
                        result.usersChecked(),
                        result.provisionedCount(),
                        result.repairedCount(),
                        result.alreadyHealthyCount(),
                        result.skippedInactiveCount(),
                        result.failedAccounts().size());
            } else {
                log.debug("[MAILBOX RECONCILE] Startup check complete: {} active accounts healthy, {} inactive skipped",
                        result.alreadyHealthyCount(), result.skippedInactiveCount());
            }
        } catch (Exception ex) {
            log.error("[MAILBOX RECONCILE] Startup reconciliation failed: {}", ex.getMessage(), ex);
        }
    }
}
