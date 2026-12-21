package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.ActivityLogRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.repository.UserSettingsRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserServiceTest {

    private UserRepository userRepository;
    private PasswordEncoder passwordEncoder;
    private MailAccountRepository mailAccountRepository;
    private UserSettingsRepository userSettingsRepository;
    private ActivityLogRepository activityLogRepository;
    private SessionService sessionService;

    private UserService userService;

    private User sampleUser;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        passwordEncoder = mock(PasswordEncoder.class);
        mailAccountRepository = mock(MailAccountRepository.class);
        userSettingsRepository = mock(UserSettingsRepository.class);
        activityLogRepository = mock(ActivityLogRepository.class);
        sessionService = mock(SessionService.class);

        userService = new UserService(
                userRepository,
                passwordEncoder,
                mailAccountRepository,
                userSettingsRepository,
                activityLogRepository,
                Collections.emptyList(),
                sessionService
        );

        sampleUser = new User();
        sampleUser.setId(10L);
        sampleUser.setUsername("dilliprasath1225");
        sampleUser.setEmail("dilliprasath1225@gmail.com");
        sampleUser.setRecoveryEmail("dilliprasath1225@gmail.com");
    }

    @Test
    @DisplayName("1. getUserByEmailOrUsername finds user by personal email (case-insensitive & trimmed)")
    void testGetUserByEmailOrUsername_DirectEmailMatch() {
        when(userRepository.findByIdentifierIgnoreCase("dilliprasath1225@gmail.com"))
                .thenReturn(List.of(sampleUser));

        User result = userService.getUserByEmailOrUsername("  DILLIPRASATH1225@GMAIL.COM  ");

        assertNotNull(result);
        assertEquals("dilliprasath1225", result.getUsername());
        assertEquals("dilliprasath1225@gmail.com", result.getEmail());
    }

    @Test
    @DisplayName("2. getUserByEmailOrUsername finds user by recovery email")
    void testGetUserByEmailOrUsername_RecoveryEmailMatch() {
        User userWithDifferentEmail = new User();
        userWithDifferentEmail.setId(11L);
        userWithDifferentEmail.setUsername("dilliprasath");
        userWithDifferentEmail.setEmail("dillip@bnxmail.com");
        userWithDifferentEmail.setRecoveryEmail("dilliprasath1225@gmail.com");

        when(userRepository.findByIdentifierIgnoreCase("dilliprasath1225@gmail.com"))
                .thenReturn(List.of(userWithDifferentEmail));

        User result = userService.getUserByEmailOrUsername("dilliprasath1225@gmail.com");

        assertNotNull(result);
        assertEquals("dilliprasath", result.getUsername());
        assertEquals("dilliprasath1225@gmail.com", result.getRecoveryEmail());
    }

    @Test
    @DisplayName("3. getUserByEmailOrUsername falls back to MailAccount email")
    void testGetUserByEmailOrUsername_MailAccountEmailMatch() {
        when(userRepository.findByIdentifierIgnoreCase("dillip@bnxmail.com"))
                .thenReturn(Collections.emptyList());
        when(userRepository.findByMailAccountEmailIgnoreCase("dillip@bnxmail.com"))
                .thenReturn(Optional.of(sampleUser));

        User result = userService.getUserByEmailOrUsername("dillip@bnxmail.com");

        assertNotNull(result);
        assertEquals("dilliprasath1225", result.getUsername());
    }

    @Test
    @DisplayName("4. getUserByEmailOrUsername falls back to matching username prefix when identifier contains @")
    void testGetUserByEmailOrUsername_UsernamePrefixFallback() {
        when(userRepository.findByIdentifierIgnoreCase("dilliprasath1225@gmail.com"))
                .thenReturn(Collections.emptyList());
        when(userRepository.findByMailAccountEmailIgnoreCase("dilliprasath1225@gmail.com"))
                .thenReturn(Optional.empty());
        when(mailAccountRepository.findByEmail("dilliprasath1225@gmail.com"))
                .thenReturn(Optional.empty());
        when(userRepository.findByUsernameIgnoreCase("dilliprasath1225"))
                .thenReturn(Optional.of(sampleUser));

        User result = userService.getUserByEmailOrUsername("dilliprasath1225@gmail.com");

        assertNotNull(result);
        assertEquals("dilliprasath1225", result.getUsername());
    }

    @Test
    @DisplayName("5. getUserByEmailOrUsername throws MailException when user is not found")
    void testGetUserByEmailOrUsername_NotFound_ThrowsMailException() {
        when(userRepository.findByIdentifierIgnoreCase("unregistered@gmail.com"))
                .thenReturn(Collections.emptyList());
        when(userRepository.findByMailAccountEmailIgnoreCase("unregistered@gmail.com"))
                .thenReturn(Optional.empty());
        when(mailAccountRepository.findByEmail("unregistered@gmail.com"))
                .thenReturn(Optional.empty());
        when(userRepository.findByUsernameIgnoreCase("unregistered"))
                .thenReturn(Optional.empty());

        MailException ex = assertThrows(MailException.class,
                () -> userService.getUserByEmailOrUsername("unregistered@gmail.com"));

        assertTrue(ex.getMessage().contains("User not found: unregistered@gmail.com"));
    }

    @Test
    @DisplayName("6. getUserByEmailOrUsername throws MailException when identifier is blank")
    void testGetUserByEmailOrUsername_BlankIdentifier_ThrowsMailException() {
        assertThrows(MailException.class, () -> userService.getUserByEmailOrUsername("   "));
        assertThrows(MailException.class, () -> userService.getUserByEmailOrUsername(null));
    }

    @Test
    @DisplayName("7. authenticate succeeds with valid email and password")
    void testAuthenticate_Success_DirectEmail() {
        sampleUser.setPassword("$2a$10$encodedPasswordHash");
        when(userRepository.findByEmail("dilliprasath1225@gmail.com")).thenReturn(Optional.of(sampleUser));
        when(passwordEncoder.matches("secret123", "$2a$10$encodedPasswordHash")).thenReturn(true);

        UserService.LoginResult result = userService.authenticate("dilliprasath1225@gmail.com", "secret123");

        assertNotNull(result);
        assertEquals(sampleUser, result.getUser());
        verify(userRepository, atLeastOnce()).save(sampleUser);
    }

    @Test
    @DisplayName("8. authenticate succeeds via username fallback when newly registered user email domain is different or missing")
    void testAuthenticate_Success_UsernameFallback() {
        sampleUser.setPassword("$2a$10$encodedPasswordHash");
        sampleUser.setEmail(null);

        // All direct email lookups return empty
        when(userRepository.findByEmail("dilliprasath1225@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByMailAccountEmailIgnoreCase("dilliprasath1225@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findFirstByEmailIgnoreCase("dilliprasath1225@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findFirstByRecoveryEmailIgnoreCase("dilliprasath1225@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByUsername("dilliprasath1225@bnxmail.com")).thenReturn(Optional.empty());

        // Username fallback lookup finds the user by handle
        when(userRepository.findByUsernameIgnoreCase("dilliprasath1225")).thenReturn(Optional.of(sampleUser));
        when(passwordEncoder.matches("secret123", "$2a$10$encodedPasswordHash")).thenReturn(true);

        UserService.LoginResult result = userService.authenticate("dilliprasath1225@bnxmail.com", "secret123");

        assertNotNull(result);
        assertEquals(sampleUser, result.getUser());
        assertEquals("dilliprasath1225@bnxmail.com", sampleUser.getEmail(), "Must auto-heal email to bnxmail.com");
    }

    @Test
    @DisplayName("9. authenticate rejects incorrect password with Invalid credentials")
    void testAuthenticate_Fail_IncorrectPassword() {
        sampleUser.setPassword("$2a$10$encodedPasswordHash");
        when(userRepository.findByEmail("dilliprasath1225@gmail.com")).thenReturn(Optional.of(sampleUser));
        when(passwordEncoder.matches("wrongpass", "$2a$10$encodedPasswordHash")).thenReturn(false);

        MailException ex = assertThrows(MailException.class,
                () -> userService.authenticate("dilliprasath1225@gmail.com", "wrongpass"));

        assertEquals("Invalid credentials", ex.getMessage());
    }

    @Test
    @DisplayName("10. authenticate rejects nonexistent user with Invalid credentials")
    void testAuthenticate_Fail_NonexistentUser() {
        when(userRepository.findByEmail("unknown@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByMailAccountEmailIgnoreCase("unknown@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findFirstByEmailIgnoreCase("unknown@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findFirstByRecoveryEmailIgnoreCase("unknown@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByUsername("unknown@bnxmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByUsernameIgnoreCase("unknown")).thenReturn(Optional.empty());
        when(userRepository.findByUsername("unknown")).thenReturn(Optional.empty());

        MailException ex = assertThrows(MailException.class,
                () -> userService.authenticate("unknown@bnxmail.com", "anypass"));

        assertEquals("Invalid credentials", ex.getMessage());
    }

    @Test
    @DisplayName("11. getUserByEmailOrUsername prioritizes primary email over recoveryEmail when two users match")
    void testGetUserByEmailOrUsername_PrioritizesPrimaryOverRecovery() {
        User userA = new User();
        userA.setId(1L);
        userA.setUsername("usera12345");
        userA.setEmail("usera12345@bnxmail.com");
        userA.setRecoveryEmail("userb12345@bnxmail.com");

        User userB = new User();
        userB.setId(2L);
        userB.setUsername("userb12345");
        userB.setEmail("userb12345@bnxmail.com");

        when(userRepository.findByIdentifierIgnoreCase("userb12345@bnxmail.com"))
                .thenReturn(List.of(userA, userB));

        User result = userService.getUserByEmailOrUsername("userb12345@bnxmail.com");

        assertNotNull(result);
        assertEquals(2L, result.getId(), "Must resolve Account B (primary email owner), never Account A (recoveryEmail)");
        assertEquals("userb12345@bnxmail.com", result.getEmail());
    }

    @Test
    @DisplayName("12. resolveUserFromClaims validates userId owns the JWT subject and rejects mismatch")
    void testResolveUserFromClaims_EnforcesOwnership() {
        User userB = new User();
        userB.setId(2L);
        userB.setUsername("userb12345");
        userB.setEmail("userb12345@bnxmail.com");

        when(userRepository.findById(2L)).thenReturn(Optional.of(userB));
        when(mailAccountRepository.findByUserId(2L)).thenReturn(Collections.emptyList());

        User resolved = userService.resolveUserFromClaims(2L, "userb12345@bnxmail.com");
        assertEquals(2L, resolved.getId());

        MailException mismatchEx = assertThrows(MailException.class,
                () -> userService.resolveUserFromClaims(2L, "usera12345@bnxmail.com"));
        assertEquals("Token identity mismatch", mismatchEx.getMessage());
    }

    @Test
    @DisplayName("13. authenticate handles {BLF-CRYPT}-prefixed password hashes and shared recoveryEmail lookup")
    void testAuthenticate_BlfCryptPrefixAndSharedRecoveryEmail() {
        User user1 = new User();
        user1.setId(21L);
        user1.setUsername("acctone123");
        user1.setEmail("acctone123@bnxmail.com");
        user1.setRecoveryEmail("shared.recovery@gmail.com");
        user1.setPassword("{BLF-CRYPT}$2a$10$hash1");

        User user2 = new User();
        user2.setId(22L);
        user2.setUsername("accttwo123");
        user2.setEmail("accttwo123@bnxmail.com");
        user2.setRecoveryEmail("shared.recovery@gmail.com");
        user2.setPassword("{BLF-CRYPT}$2a$10$hash2");

        when(userRepository.findByEmail("shared.recovery@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByMailAccountEmailIgnoreCase("shared.recovery@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.findFirstByEmailIgnoreCase("shared.recovery@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByUsername("shared.recovery@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByIdentifierIgnoreCase("shared.recovery@gmail.com")).thenReturn(List.of(user1, user2));
        when(passwordEncoder.matches("PassTwo!", "$2a$10$hash1")).thenReturn(false);
        when(passwordEncoder.matches("PassTwo!", "$2a$10$hash2")).thenReturn(true);

        UserService.LoginResult result = userService.authenticate("shared.recovery@gmail.com", "PassTwo!");
        assertNotNull(result);
        assertEquals(22L, result.getUser().getId());
        assertEquals("accttwo123@bnxmail.com", result.getUser().getEmail());
    }

    @Test
    @DisplayName("14. authenticate matches secondary MailAccount password and case-insensitive Dovecot prefixes")
    void testAuthenticate_MailboxPasswordAndDovecotPrefixes() {
        org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder realEncoder =
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder();
        UserService realUserService = new UserService(
                userRepository,
                realEncoder,
                mailAccountRepository,
                userSettingsRepository,
                activityLogRepository,
                Collections.emptyList(),
                sessionService
        );

        String primaryHash = realEncoder.encode("PrimaryPass1!");
        String secondaryHash = realEncoder.encode("SecondaryPass2!");

        User owner = new User();
        owner.setId(31L);
        owner.setUsername("alice");
        owner.setEmail("alice@bnxmail.com");
        owner.setPassword("{blf-crypt}" + primaryHash);

        MailAccount primaryBox = new MailAccount();
        primaryBox.setId(301L);
        primaryBox.setUserId(31L);
        primaryBox.setEmail("alice@bnxmail.com");
        primaryBox.setIsPrimary(true);
        primaryBox.setActive(true);
        primaryBox.setPassword("{BCRYPT}" + primaryHash);

        MailAccount secondaryBox = new MailAccount();
        secondaryBox.setId(302L);
        secondaryBox.setUserId(31L);
        secondaryBox.setEmail("alice.work@bnxmail.com");
        secondaryBox.setIsPrimary(false);
        secondaryBox.setActive(true);
        secondaryBox.setPassword("{BLF-CRYPT}" + secondaryHash);

        when(userRepository.findByEmail("alice.work@bnxmail.com")).thenReturn(Optional.of(owner));
        when(userRepository.findByEmail("alice@bnxmail.com")).thenReturn(Optional.of(owner));
        when(mailAccountRepository.findByUserId(31L)).thenReturn(List.of(primaryBox, secondaryBox));

        UserService.LoginResult primaryRes = realUserService.authenticate("alice@bnxmail.com", "PrimaryPass1!");
        assertEquals(31L, primaryRes.getUser().getId());

        UserService.LoginResult secondaryRes = realUserService.authenticate("alice.work@bnxmail.com", "SecondaryPass2!");
        assertEquals(31L, secondaryRes.getUser().getId());

        // Secondary password must NOT unlock primary mailbox directly
        MailException crossEx = assertThrows(MailException.class,
                () -> realUserService.authenticate("alice@bnxmail.com", "SecondaryPass2!"));
        assertEquals("Invalid credentials", crossEx.getMessage());
    }

    @Test
    @DisplayName("15. authenticate handles custom Organization domain fallback without leaking external domains")
    void testAuthenticate_CustomOrgDomainVsExternalDomain() {
        com.btctech.mailapp.entity.Organization org = new com.btctech.mailapp.entity.Organization();
        org.setId(5L);
        org.setDomain("acme.com");

        User bizUser = new User();
        bizUser.setId(41L);
        bizUser.setUsername("ceo");
        bizUser.setEmail("ceo@bnxmail.com");
        bizUser.setOrganization(org);
        bizUser.setPassword("$2a$10$bizHash");

        when(userRepository.findByEmail("ceo@acme.com")).thenReturn(Optional.empty());
        when(userRepository.findByMailAccountEmailIgnoreCase("ceo@acme.com")).thenReturn(Optional.empty());
        when(mailAccountRepository.findByEmail("ceo@acme.com")).thenReturn(Optional.empty());
        when(userRepository.findFirstByEmailIgnoreCase("ceo@acme.com")).thenReturn(Optional.empty());
        when(userRepository.findByUsername("ceo@acme.com")).thenReturn(Optional.empty());
        when(userRepository.findByUsernameIgnoreCase("ceo")).thenReturn(Optional.of(bizUser));
        when(userRepository.findByIdentifierIgnoreCase("ceo")).thenReturn(List.of(bizUser));
        when(passwordEncoder.matches("BizSecret1!", "$2a$10$bizHash")).thenReturn(true);

        UserService.LoginResult orgRes = userService.authenticate("ceo@acme.com", "BizSecret1!");
        assertEquals(41L, orgRes.getUser().getId());

        // External gmail domain must NOT match bizUser by usernamePart
        when(userRepository.findByEmail("ceo@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByMailAccountEmailIgnoreCase("ceo@gmail.com")).thenReturn(Optional.empty());
        when(mailAccountRepository.findByEmail("ceo@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.findFirstByEmailIgnoreCase("ceo@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByUsername("ceo@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.findByIdentifierIgnoreCase("ceo@gmail.com")).thenReturn(Collections.emptyList());
        when(userRepository.findFirstByRecoveryEmailIgnoreCase("ceo@gmail.com")).thenReturn(Optional.empty());

        MailException extEx = assertThrows(MailException.class,
                () -> userService.authenticate("ceo@gmail.com", "BizSecret1!"));
        assertEquals("Invalid credentials", extEx.getMessage());
    }

    @Test
    @DisplayName("16. authenticate safely falls back when case-insensitive single-row query encounters duplicates")
    void testAuthenticate_DuplicateUsernameCaseFallback() {
        User u1 = new User();
        u1.setId(51L);
        u1.setUsername("Sam");
        u1.setEmail("sam1@bnxmail.com");
        u1.setPassword("$2a$10$hashSam1");

        User u2 = new User();
        u2.setId(52L);
        u2.setUsername("sam");
        u2.setEmail("sam2@bnxmail.com");
        u2.setPassword("$2a$10$hashSam2");

        when(userRepository.findByUsernameIgnoreCase("sam"))
                .thenThrow(new org.springframework.dao.IncorrectResultSizeDataAccessException(1, 2));
        when(userRepository.findByIdentifierIgnoreCase("sam")).thenReturn(List.of(u1, u2));
        when(passwordEncoder.matches("SamTwoPass!", "$2a$10$hashSam1")).thenReturn(false);
        when(passwordEncoder.matches("SamTwoPass!", "$2a$10$hashSam2")).thenReturn(true);

        UserService.LoginResult res = userService.authenticate("sam", "SamTwoPass!");
        assertEquals(52L, res.getUser().getId());
    }

    @Test
    @DisplayName("17. authenticate recovers Tier 1 login when single-row MailAccount queries throw duplicate exception")
    void testAuthenticate_DuplicateMailAccountQueryFallback() {
        User owner = new User();
        owner.setId(61L);
        owner.setUsername("dupuser123");
        owner.setEmail("dupuser123@bnxmail.com");
        owner.setPassword("$2a$10$dupUserHash");

        when(userRepository.findByEmail("dupuser123@bnxmail.com"))
                .thenThrow(new org.springframework.dao.IncorrectResultSizeDataAccessException(1, 2));
        when(userRepository.findByMailAccountEmailIgnoreCase("dupuser123@bnxmail.com"))
                .thenThrow(new org.springframework.dao.IncorrectResultSizeDataAccessException(1, 2));
        when(userRepository.findAllByMailAccountEmailIgnoreCase("dupuser123@bnxmail.com"))
                .thenReturn(List.of(owner));
        when(passwordEncoder.matches("DupPass!1", "$2a$10$dupUserHash")).thenReturn(true);

        UserService.LoginResult res = userService.authenticate("DupUser123@BNXMAIL.com", "DupPass!1");
        assertEquals(61L, res.getUser().getId());
    }

    @Test
    @DisplayName("18. authenticate allows direct owner with existing mailbox and {BLF-CRYPT} password to recover mislinked mailbox")
    void testAuthenticate_DirectOwnerWithExistingMailboxAndPrefixedHashRecoversMislinked() {
        org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder realEncoder =
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder();
        UserService realUserService = new UserService(
                userRepository,
                realEncoder,
                mailAccountRepository,
                userSettingsRepository,
                activityLogRepository,
                Collections.emptyList(),
                sessionService
        );

        String wrongHash = realEncoder.encode("WrongOwnerPass1!");
        String trueHash = realEncoder.encode("TrueOwnerPass1!");

        User wrongHolder = new User();
        wrongHolder.setId(71L);
        wrongHolder.setUsername("holderuser");
        wrongHolder.setEmail("holderuser@bnxmail.com");
        wrongHolder.setPassword(wrongHash);

        User trueOwner = new User();
        trueOwner.setId(72L);
        trueOwner.setUsername("trueowner1");
        trueOwner.setEmail("trueowner1@bnxmail.com");
        trueOwner.setPassword("{BLF-CRYPT}" + trueHash);

        MailAccount existingPrimary = new MailAccount();
        existingPrimary.setId(701L);
        existingPrimary.setUserId(72L);
        existingPrimary.setEmail("trueowner-alt@bnxmail.com");
        existingPrimary.setIsPrimary(true);
        existingPrimary.setActive(true);

        MailAccount mislinkedBox = new MailAccount();
        mislinkedBox.setId(702L);
        mislinkedBox.setUserId(71L);
        mislinkedBox.setEmail("trueowner1@bnxmail.com");
        mislinkedBox.setIsPrimary(false);
        mislinkedBox.setActive(true);
        mislinkedBox.setPassword("{BLF-CRYPT}" + wrongHash);

        when(userRepository.findAllByMailAccountEmailIgnoreCase("trueowner1@bnxmail.com"))
                .thenReturn(List.of(wrongHolder));
        when(userRepository.findByIdentifierIgnoreCase("trueowner1@bnxmail.com"))
                .thenReturn(List.of(trueOwner));
        when(mailAccountRepository.findByUserId(71L)).thenReturn(List.of(mislinkedBox));
        when(mailAccountRepository.findByUserId(72L)).thenReturn(List.of(existingPrimary));
        when(mailAccountRepository.findByEmail("trueowner1@bnxmail.com")).thenReturn(Optional.of(mislinkedBox));

        UserService.LoginResult res = realUserService.authenticate("trueowner1@bnxmail.com", "TrueOwnerPass1!");
        assertEquals(72L, res.getUser().getId());
        assertEquals(72L, mislinkedBox.getUserId());
        assertFalse(mislinkedBox.getIsPrimary(), "Existing primary mailbox should remain primary");
        assertTrue(mislinkedBox.getPassword().startsWith("{BLF-CRYPT}$2"));
        assertTrue(realEncoder.matches("TrueOwnerPass1!", mislinkedBox.getPassword().substring("{BLF-CRYPT}".length())));
    }

    @Test
    @DisplayName("19. authenticate auto-heal preserves email-formatted usernames without double @ and handles malformed candidate hashes safely")
    void testAuthenticate_EmailFormattedUsernameAndMalformedHashFallback() {
        org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder realEncoder =
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder();
        UserService realUserService = new UserService(
                userRepository,
                realEncoder,
                mailAccountRepository,
                userSettingsRepository,
                activityLogRepository,
                Collections.emptyList(),
                sessionService
        );

        User brokenCandidate = new User();
        brokenCandidate.setId(81L);
        brokenCandidate.setUsername("admin@bnxmail.com");
        brokenCandidate.setEmail("admin@bnxmail.com");
        brokenCandidate.setPassword("corrupted-non-bcrypt-hash");

        User validAdmin = new User();
        validAdmin.setId(82L);
        validAdmin.setUsername("admin@bnxmail.com");
        validAdmin.setEmail(null);
        validAdmin.setPassword(realEncoder.encode("AdminPass1!"));

        when(userRepository.findByIdentifierIgnoreCase("admin@bnxmail.com"))
                .thenReturn(List.of(brokenCandidate, validAdmin));
        when(userRepository.findFirstByEmailIgnoreCase("admin@bnxmail.com"))
                .thenReturn(Optional.empty());

        UserService.LoginResult res = realUserService.authenticate("admin@bnxmail.com", "AdminPass1!");
        assertEquals(82L, res.getUser().getId());
        assertEquals("admin@bnxmail.com", validAdmin.getEmail(), "Must not produce admin@bnxmail.com@bnxmail.com");

        MailException wrongPass = assertThrows(MailException.class,
                () -> realUserService.authenticate("admin@bnxmail.com", "WrongPass1!"));
        assertEquals("Invalid credentials", wrongPass.getMessage());
    }

    @Test
    @DisplayName("20. authenticate preserves existing @btctech.shop user email and MailAccount binding without renaming mailbox")
    void testAuthenticate_PreservesLegacyBtctechShopMailboxMapping() {
        User legacyUser = new User();
        legacyUser.setId(91L);
        legacyUser.setUsername("legacyholder");
        legacyUser.setEmail("legacyholder@btctech.shop");
        legacyUser.setPassword("$2a$10$encodedPasswordHash");

        MailAccount legacyBox = new MailAccount();
        legacyBox.setId(901L);
        legacyBox.setUserId(91L);
        legacyBox.setEmail("legacyholder@btctech.shop");
        legacyBox.setEmailName("legacyholder");
        legacyBox.setMaildirPath("/var/mail/vmail/btctech.shop/legacyholder");
        legacyBox.setIsPrimary(true);
        legacyBox.setActive(true);

        when(userRepository.findByEmail("legacyholder@btctech.shop")).thenReturn(Optional.of(legacyUser));
        when(mailAccountRepository.findByUserId(91L)).thenReturn(List.of(legacyBox));
        when(passwordEncoder.matches("secret123", "$2a$10$encodedPasswordHash")).thenReturn(true);

        UserService.LoginResult result = userService.authenticate("legacyholder@btctech.shop", "secret123");

        assertNotNull(result);
        assertEquals("legacyholder@btctech.shop", legacyUser.getEmail(), "Must preserve legacy user email");
        assertEquals("legacyholder@btctech.shop", legacyBox.getEmail(), "Must preserve legacy MailAccount email");
        assertEquals("/var/mail/vmail/btctech.shop/legacyholder", legacyBox.getMaildirPath(),
                "Must preserve original maildir_path");
    }

    @Test
    @DisplayName("21. authenticate short-circuits via single Tier 1 lookup when direct MailAccount owner password matches")
    void testAuthenticate_Tier1DirectOwnerFastPathSkipsFallbackQueries() {
        User fastUser = new User();
        fastUser.setId(95L);
        fastUser.setUsername("quicklogin");
        fastUser.setEmail("quicklogin@bnxmail.com");
        fastUser.setPassword("$2a$10$fastHashValue");
        fastUser.setActive(true);

        when(userRepository.findAllByMailAccountEmailIgnoreCase("quicklogin@bnxmail.com"))
                .thenReturn(List.of(fastUser));
        when(passwordEncoder.matches("QuickPass!1", "$2a$10$fastHashValue")).thenReturn(true);

        UserService.LoginResult result = userService.authenticate("QuickLogin@BNXMAIL.com", "QuickPass!1");

        assertEquals(95L, result.getUser().getId());
        verify(userRepository, times(1)).findAllByMailAccountEmailIgnoreCase("quicklogin@bnxmail.com");
        verify(userRepository, never()).findByEmail(anyString());
        verify(userRepository, never()).findByMailAccountEmailIgnoreCase(anyString());
        verify(userRepository, never()).findByIdentifierIgnoreCase(anyString());
        verify(userRepository, never()).findFirstByEmailIgnoreCase(anyString());
        verify(userRepository, never()).findByUsernameIgnoreCase(anyString());
        verify(userRepository, never()).findFirstByRecoveryEmailIgnoreCase(anyString());
        verify(mailAccountRepository, never()).findByUserId(any());
    }
}
