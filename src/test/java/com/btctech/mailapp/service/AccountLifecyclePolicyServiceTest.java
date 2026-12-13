package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class AccountLifecyclePolicyServiceTest {

    private AccountLifecyclePolicyService service;

    @BeforeEach
    void setUp() {
        service = new AccountLifecyclePolicyService();
    }

    @Test
    void deletedHandle_isNeverRecycled() {
        service.markHandleDeleted("olduser123@bnxmail.com");
        MailException ex = assertThrows(MailException.class, () ->
                service.validateHandleAvailableForPublic("olduser123", AccountType.PUBLIC));
        assertEquals(AccountLifecyclePolicyService.ERR_DELETED_HANDLE_NOT_RECYCLABLE, ex.getErrorCode());
    }

    @Test
    void reservedHandles_blockedForPublicUsers() {
        for (String reserved : new String[]{"support123", "adminuser1", "security99", "billing01", "bnxteam1", "cliksdev1", "govindia1", "bankhelp1"}) {
            MailException ex = assertThrows(MailException.class, () ->
                    service.validateHandleAvailableForPublic(reserved, AccountType.PUBLIC));
            assertEquals(AccountLifecyclePolicyService.ERR_RESERVED_HANDLE, ex.getErrorCode());
        }
        assertDoesNotThrow(() -> service.validateHandleAvailableForPublic("rahulkm123", AccountType.PUBLIC));
    }

    @Test
    void inactivityCleanup_flagsFreePublicAfter2Years_exemptsBusinessAndPaid() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 13, 12, 0);
        LocalDateTime twoYearsAgo = now.minusYears(2).minusDays(1);

        User freePublic = new User();
        freePublic.setAccountType(AccountType.PUBLIC);
        assertTrue(service.isEligibleForInactivityCleanup(freePublic, false, twoYearsAgo, now));
        assertFalse(service.isEligibleForInactivityCleanup(freePublic, true, twoYearsAgo, now));

        User business = new User();
        business.setAccountType(AccountType.BUSINESS);
        assertFalse(service.isEligibleForInactivityCleanup(business, false, twoYearsAgo, now));
    }
}
