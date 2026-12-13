package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.BusinessProfile;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MobileAccountLimitServiceTest {

    private UserRepository userRepository;
    private BusinessProfileRepository businessProfileRepository;
    private MobileAccountLimitService limitService;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        businessProfileRepository = mock(BusinessProfileRepository.class);
        limitService = new MobileAccountLimitService(userRepository, businessProfileRepository);
        limitService.setEnforcementMode("ENFORCE");
    }

    @Test
    void allowsOnePrimaryAndOneSecondaryForSameMobileNumberAndBlocksExtras() {
        User primaryUser = new User();
        primaryUser.setId(1L);
        primaryUser.setPhoneNumber("+91 9876543210");
        primaryUser.setIsPrimary(true);
        primaryUser.setIsSubId(false);

        User secondaryUser = new User();
        secondaryUser.setId(2L);
        secondaryUser.setPhoneNumber("9876543210");
        secondaryUser.setIsPrimary(false);
        secondaryUser.setIsSubId(false);

        when(userRepository.findByPhoneNumberContainingTail("3210"))
                .thenReturn(List.of(primaryUser));

        // 1 primary exists -> 2nd primary blocked, 1st secondary allowed
        assertThrows(MailException.class,
                () -> limitService.validateRegistrationAllowed("919876543210", true));
        assertDoesNotThrow(
                () -> limitService.validateRegistrationAllowed("09876543210", false));
        assertDoesNotThrow(
                () -> limitService.validateOtpSendAllowed("9876543210"));

        // Now both 1 primary and 1 secondary exist -> both blocked, OTP blocked
        when(userRepository.findByPhoneNumberContainingTail("3210"))
                .thenReturn(List.of(primaryUser, secondaryUser));

        assertThrows(MailException.class,
                () -> limitService.validateRegistrationAllowed("9876543210", true));
        assertThrows(MailException.class,
                () -> limitService.validateRegistrationAllowed("+919876543210", false));
        assertThrows(MailException.class,
                () -> limitService.validateOtpSendAllowed("9876543210"));
    }

    @Test
    void treatsLegacyPrimaryBusinessProfileAsPrimary() {
        User legacyPrimary = new User();
        legacyPrimary.setId(10L);
        legacyPrimary.setPhoneNumber("9876543210");
        legacyPrimary.setAccountType(AccountType.BUSINESS);
        legacyPrimary.setIsPrimary(false);
        legacyPrimary.setIsSubId(false);

        BusinessProfile profile = new BusinessProfile();
        profile.setBusinessFlow("primary");

        when(userRepository.findByPhoneNumberContainingTail("3210"))
                .thenReturn(List.of(legacyPrimary));
        when(businessProfileRepository.findByUserId(10L)).thenReturn(Optional.of(profile));

        assertThrows(MailException.class,
                () -> limitService.validateRegistrationAllowed("9876543210", true));
        assertDoesNotThrow(
                () -> limitService.validateRegistrationAllowed("9876543210", false));
    }

    @Test
    void allowsOneSubIdPerPrimaryAndOneSubIdPerSecondary() {
        User primaryParent = new User();
        primaryParent.setId(100L);
        primaryParent.setUsername("primary1234");
        primaryParent.setIsPrimary(true);
        primaryParent.setPhoneNumber("+919876543210");

        User secondaryParent = new User();
        secondaryParent.setId(200L);
        secondaryParent.setUsername("second12345");
        secondaryParent.setIsPrimary(false);
        secondaryParent.setPhoneNumber("9876543210");

        User primarySub = new User();
        primarySub.setId(101L);
        primarySub.setIsSubId(true);
        primarySub.setParent(primaryParent);
        primarySub.setPhoneNumber("+919876543210");

        User secondarySub = new User();
        secondarySub.setId(201L);
        secondarySub.setIsSubId(true);
        secondarySub.setParent(secondaryParent);
        secondarySub.setPhoneNumber("9876543210");

        // Primary has 0 Sub-IDs -> allowed
        when(userRepository.findByParent(primaryParent)).thenReturn(List.of());
        when(userRepository.findSubIdsByPhoneTail("3210")).thenReturn(List.of());
        assertDoesNotThrow(() -> limitService.validateSubIdCreationAllowed(primaryParent));

        // Primary already has 1 Sub-ID -> 2nd Sub-ID under primary blocked, even though mobile total is 1
        when(userRepository.findByParent(primaryParent)).thenReturn(List.of(primarySub));
        when(userRepository.findSubIdsByPhoneTail("3210")).thenReturn(List.of(primarySub));
        assertThrows(MailException.class, () -> limitService.validateSubIdCreationAllowed(primaryParent));

        // Secondary has 0 Sub-IDs -> allowed
        when(userRepository.findByParent(secondaryParent)).thenReturn(List.of());
        assertDoesNotThrow(() -> limitService.validateSubIdCreationAllowed(secondaryParent));

        // Secondary already has 1 Sub-ID -> 2nd Sub-ID under secondary blocked
        when(userRepository.findByParent(secondaryParent)).thenReturn(List.of(secondarySub));
        when(userRepository.findSubIdsByPhoneTail("3210")).thenReturn(List.of(primarySub, secondarySub));
        assertThrows(MailException.class, () -> limitService.validateSubIdCreationAllowed(secondaryParent));

        // A Sub-ID itself cannot create another Sub-ID
        assertThrows(MailException.class, () -> limitService.validateSubIdCreationAllowed(primarySub));
    }
}
