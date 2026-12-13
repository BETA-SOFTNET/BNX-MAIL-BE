package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MobileAccountLimitServiceQuotaTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private BusinessProfileRepository businessProfileRepository;

    private MobileAccountLimitService service;

    @BeforeEach
    void setUp() {
        service = new MobileAccountLimitService(userRepository, businessProfileRepository);
        service.setEnforcementMode("ENFORCE");
    }

    private User user(Long id, String mobile, AccountType type, boolean primary, boolean subId) {
        User u = new User();
        u.setId(id);
        u.setPhoneNumber(mobile);
        u.setAccountType(type);
        u.setIsPrimary(primary);
        u.setIsSubId(subId);
        return u;
    }

    @Test
    void publicPrimary_maxOnePerMobile_andPaidSubIdHook() {
        User existing = user(1L, "9876543210", AccountType.PUBLIC, true, false);
        when(userRepository.findByPhoneNumberContainingTail("3210")).thenReturn(List.of(existing));

        MailException ex = assertThrows(MailException.class, () ->
                service.validateAccountCreation("9876543210", AccountType.PUBLIC, true, null, null));
        assertEquals(MobileAccountLimitService.ERR_QUOTA_EXCEEDED, ex.getErrorCode());

        // 1 free Sub-ID allowed, 2nd blocked unless paidSubIdEnabled=true
        User sub1 = user(2L, "9876543210", AccountType.PUBLIC, false, true);
        when(userRepository.findByParent(existing)).thenReturn(List.of(sub1));

        MailException subEx = assertThrows(MailException.class, () ->
                service.validateSubIdCreationAllowed(existing));
        assertEquals(MobileAccountLimitService.ERR_QUOTA_EXCEEDED, subEx.getErrorCode());

        existing.setPaidSubIdEnabled(true);
        assertDoesNotThrow(() -> service.validateSubIdCreationAllowed(existing));
    }

    @Test
    void publicSecondary_maxOnePerMobile_andTrialInitialized() {
        User existing = user(1L, "9876543210", AccountType.PUBLIC, false, false);
        when(userRepository.findByPhoneNumberContainingTail("3210")).thenReturn(List.of(existing));

        MailException ex = assertThrows(MailException.class, () ->
                service.validateAccountCreation("9876543210", AccountType.PUBLIC, false, null, null));
        assertEquals(MobileAccountLimitService.ERR_QUOTA_EXCEEDED, ex.getErrorCode());

        service.initializeTrialIfSecondary(existing);
        assertNotNull(existing.getTrialStartedAt());
        assertNotNull(existing.getTrialExpiresAt());

        existing.setTrialExpiresAt(LocalDateTime.now().minusDays(1));
        MailException trialEx = assertThrows(MailException.class, () ->
                service.enforceTrialStatus(existing));
        assertEquals(MobileAccountLimitService.ERR_TRIAL_EXPIRED, trialEx.getErrorCode());
    }

    @Test
    void childAccount_primaryOnly_requiresParent_zeroSubIds() {
        MailException secEx = assertThrows(MailException.class, () ->
                service.validateAccountCreation("9876543210", AccountType.CHILD, false, null, 1L));
        assertEquals(MobileAccountLimitService.ERR_SECONDARY_NOT_ALLOWED, secEx.getErrorCode());

        MailException parentEx = assertThrows(MailException.class, () ->
                service.validateAccountCreation("9876543210", AccountType.CHILD, true, null, null));
        assertEquals(MobileAccountLimitService.ERR_CHILD_REQUIRES_PARENT, parentEx.getErrorCode());

        User child = user(3L, "9876543210", AccountType.CHILD, true, false);
        MailException subEx = assertThrows(MailException.class, () ->
                service.validateSubIdCreationAllowed(child));
        assertEquals(MobileAccountLimitService.ERR_SUBID_NOT_ALLOWED, subEx.getErrorCode());
    }

    @Test
    void businessPrimary_unlimitedPerMobile_uniqueGstRequired() {
        User existingBiz = user(1L, "9876543210", AccountType.BUSINESS, true, false);
        when(userRepository.findByPhoneNumberContainingTail("3210")).thenReturn(List.of(existingBiz));
        when(userRepository.existsByGstin("29ABCDE1234F1Z5")).thenReturn(true);
        when(userRepository.existsByGstin("27NEWGST1234F1Z5")).thenReturn(false);
        when(businessProfileRepository.existsByGstin(anyString())).thenReturn(false);

        MailException gstEx = assertThrows(MailException.class, () ->
                service.validateAccountCreation("9876543210", AccountType.BUSINESS, true, "29ABCDE1234F1Z5", null));
        assertEquals(MobileAccountLimitService.ERR_GST_ALREADY_REGISTERED, gstEx.getErrorCode());

        assertDoesNotThrow(() ->
                service.validateAccountCreation("9876543210", AccountType.BUSINESS, true, "27NEWGST1234F1Z5", null));
    }

    @Test
    void businessSecondary_maxOnePerMobile_zeroSubIds() {
        User existing = user(1L, "9876543210", AccountType.BUSINESS, false, false);
        when(userRepository.findByPhoneNumberContainingTail("3210")).thenReturn(List.of(existing));

        MailException ex = assertThrows(MailException.class, () ->
                service.validateAccountCreation("9876543210", AccountType.BUSINESS, false, null, null));
        assertEquals(MobileAccountLimitService.ERR_QUOTA_EXCEEDED, ex.getErrorCode());

        MailException subEx = assertThrows(MailException.class, () ->
                service.validateSubIdCreationAllowed(existing));
        assertEquals(MobileAccountLimitService.ERR_SUBID_NOT_ALLOWED, subEx.getErrorCode());
    }

    @Test
    void logOnlyMode_doesNotThrowOnViolation() {
        service.setEnforcementMode("LOG_ONLY");
        User existing = user(1L, "9876543210", AccountType.PUBLIC, true, false);
        when(userRepository.findByPhoneNumberContainingTail("3210")).thenReturn(List.of(existing));

        assertDoesNotThrow(() ->
                service.validateAccountCreation("9876543210", AccountType.PUBLIC, true, null, null));
    }

    @Test
    void concurrency_mobileAvailabilityCheckIsThreadSafe() throws InterruptedException {
        when(userRepository.findByPhoneNumberContainingTail("3210")).thenReturn(List.of());
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        AtomicInteger successCount = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    var avail = service.getAvailableAccountTypes("9876543210");
                    if (!avail.alreadyRegistered() && avail.availableTypes().size() == 5) {
                        successCount.incrementAndGet();
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await();
        pool.shutdown();
        assertEquals(threads, successCount.get());
    }
}
