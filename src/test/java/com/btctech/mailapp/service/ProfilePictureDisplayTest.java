package com.btctech.mailapp.service;

import com.btctech.mailapp.controller.ProfilePictureController;
import com.btctech.mailapp.dto.RecipientSuggestionDTO;
import com.btctech.mailapp.entity.CasboxMessage;
import com.btctech.mailapp.entity.Domain;
import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.repository.CasboxMessageRepository;
import com.btctech.mailapp.repository.DomainRepository;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ProfilePictureDisplayTest {

    private DomainRepository createDomainRepo() {
        Domain bnxDomain = new Domain();
        bnxDomain.setDomain("bnxmail.com");
        bnxDomain.setActive(true);
        return (DomainRepository) Proxy.newProxyInstance(
                DomainRepository.class.getClassLoader(),
                new Class<?>[]{DomainRepository.class},
                (proxy, method, args) -> "findAll".equals(method.getName()) ? List.of(bnxDomain) : null
        );
    }

    @Test
    @DisplayName("ProfilePictureService resolves versioned URLs, mail account priority, missing files, and prevents user cross-talk")
    void testProfilePictureServiceResolution(@TempDir Path tempDir) throws Exception {
        Path fileA = tempDir.resolve("user_10_111.png");
        Path fileB = tempDir.resolve("mail_20_222.jpg");
        Files.write(fileA, new byte[]{1, 2, 3, 4});
        Files.write(fileB, new byte[]{5, 6, 7, 8});

        User alice = new User();
        alice.setId(10L);
        alice.setUsername("alice");
        alice.setFirstName("Alice");
        alice.setEmail("alice@bnxmail.com");
        alice.setProfilePicture("user_10_111.png");
        alice.setActive(true);

        User bob = new User();
        bob.setId(11L);
        bob.setUsername("bob");
        bob.setFirstName("Bob");
        bob.setEmail("bob@bnxmail.com");
        bob.setProfilePicture(null);
        bob.setActive(true);

        MailAccount bobBox = new MailAccount();
        bobBox.setId(20L);
        bobBox.setUserId(11L);
        bobBox.setEmail("bob@bnxmail.com");
        bobBox.setEmailName("Bob");
        bobBox.setProfilePicture("mail_20_222.jpg");
        bobBox.setActive(true);

        UserRepository userRepo = (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("findById".equals(m)) {
                        Long id = (Long) args[0];
                        if (Long.valueOf(10L).equals(id)) return Optional.of(alice);
                        if (Long.valueOf(11L).equals(id)) return Optional.of(bob);
                        return Optional.empty();
                    }
                    if ("findFirstByEmailIgnoreCase".equals(m) || "findByMailAccountEmailIgnoreCase".equals(m) || "findByEmail".equals(m)) {
                        String email = (String) args[0];
                        if ("alice@bnxmail.com".equalsIgnoreCase(email)) return Optional.of(alice);
                        if ("bob@bnxmail.com".equalsIgnoreCase(email)) return Optional.of(bob);
                        return Optional.empty();
                    }
                    if ("findByUsernameIgnoreCase".equals(m) || "findByUsername".equals(m)) {
                        String un = (String) args[0];
                        if ("alice".equalsIgnoreCase(un)) return Optional.of(alice);
                        if ("bob".equalsIgnoreCase(un)) return Optional.of(bob);
                        return Optional.empty();
                    }
                    return Optional.empty();
                }
        );

        MailAccountRepository mailAccRepo = (MailAccountRepository) Proxy.newProxyInstance(
                MailAccountRepository.class.getClassLoader(),
                new Class<?>[]{MailAccountRepository.class},
                (proxy, method, args) -> {
                    if ("findAllByEmailIgnoreCase".equals(method.getName())) {
                        String email = (String) args[0];
                        if ("bob@bnxmail.com".equalsIgnoreCase(email)) return List.of(bobBox);
                        return Collections.emptyList();
                    }
                    if ("findByEmail".equals(method.getName())) {
                        String email = (String) args[0];
                        if ("bob@bnxmail.com".equalsIgnoreCase(email)) return Optional.of(bobBox);
                        return Optional.empty();
                    }
                    return Optional.empty();
                }
        );

        ProfilePictureService service = new ProfilePictureService(userRepo, mailAccRepo, tempDir);

        String aliceUrl = service.resolveAvatarUrlForEmail("Alice@bnxmail.com");
        assertNotNull(aliceUrl);
        assertTrue(aliceUrl.startsWith("/api/users/profile-picture/alice@bnxmail.com?v="));

        // MailAccount-specific photo should resolve even when User.profilePicture is null
        String bobUrl = service.resolveAvatarUrlForEmail("bob@bnxmail.com");
        assertNotNull(bobUrl);
        assertTrue(bobUrl.startsWith("/api/users/profile-picture/bob@bnxmail.com?v="));

        // External email with matching local-part must NOT inherit alice@bnxmail.com's photo
        assertNull(service.resolveAvatarUrlForEmail("alice@gmail.com"));

        // Removing photo / deleting file clears cached/resolved URL
        bobBox.setProfilePicture(null);
        service.clearCache();
        assertNull(service.resolveAvatarUrlForEmail("bob@bnxmail.com"));

        // Path traversal is rejected
        assertNull(ProfilePictureService.buildPublicUrl("../../secret.png", "alice", true, tempDir));
    }

    @Test
    @DisplayName("RecipientSuggestionService Stage 1 populates avatarUrl and reflects photo updates/removals immediately")
    void testStage1SuggestionsIncludeAndRefreshAvatarUrl() {
        CasboxMessage msg1 = new CasboxMessage();
        msg1.setSenderEmail("partner@bnxmail.com");
        msg1.setReceiverEmail("me@bnxmail.com");

        CasboxMessage msg2 = new CasboxMessage();
        msg2.setSenderEmail("external@gmail.com");
        msg2.setReceiverEmail("me@bnxmail.com");

        CasboxMessageRepository casboxRepo = (CasboxMessageRepository) Proxy.newProxyInstance(
                CasboxMessageRepository.class.getClassLoader(),
                new Class<?>[]{CasboxMessageRepository.class},
                (proxy, method, args) -> "findAllMessagesForUser".equals(method.getName())
                        ? List.of(msg1, msg2)
                        : Collections.emptyList()
        );

        User partner = new User();
        partner.setId(50L);
        partner.setUsername("partner");
        partner.setFirstName("Partner");
        partner.setLastName("One");
        partner.setEmail("partner@bnxmail.com");
        partner.setProfilePicture("https://cdn.example.com/partner-v1.jpg");
        partner.setActive(true);

        UserRepository userRepo = (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if (("findByMailAccountEmailIgnoreCase".equals(m) || "findFirstByEmailIgnoreCase".equals(m) || "findByEmail".equals(m))
                            && "partner@bnxmail.com".equalsIgnoreCase((String) args[0])) {
                        return Optional.of(partner);
                    }
                    return Optional.empty();
                }
        );

        MailAccountRepository mailAccRepo = (MailAccountRepository) Proxy.newProxyInstance(
                MailAccountRepository.class.getClassLoader(),
                new Class<?>[]{MailAccountRepository.class},
                (proxy, method, args) -> "findAllByEmailIgnoreCase".equals(method.getName())
                        ? Collections.emptyList()
                        : Optional.empty()
        );

        RecipientSuggestionService suggestionService = new RecipientSuggestionService(
                userRepo, mailAccRepo, createDomainRepo(), casboxRepo, null, null
        );

        // Stage 1 search for partner -> should return Partner with v1 avatarUrl
        List<RecipientSuggestionDTO> res1 = suggestionService.searchRecipients("me@bnxmail.com", null, "part", 10, "contacts");
        assertEquals(1, res1.size());
        assertEquals("partner@bnxmail.com", res1.get(0).getEmail());
        assertEquals("https://cdn.example.com/partner-v1.jpg", res1.get(0).getAvatarUrl());

        // External contact without DB user has null avatarUrl (frontend falls back to initials)
        List<RecipientSuggestionDTO> extRes = suggestionService.searchRecipients("me@bnxmail.com", null, "external", 10, "contacts");
        assertEquals(1, extRes.size());
        assertNull(extRes.get(0).getAvatarUrl());

        // Photo update on partner reflects on next search even with warm contactsCache
        partner.setProfilePicture("https://cdn.example.com/partner-v2.jpg");
        List<RecipientSuggestionDTO> res2 = suggestionService.searchRecipients("me@bnxmail.com", null, "part", 10, "contacts");
        assertEquals("https://cdn.example.com/partner-v2.jpg", res2.get(0).getAvatarUrl());

        // Photo removal reflects immediately as null
        partner.setProfilePicture(null);
        List<RecipientSuggestionDTO> res3 = suggestionService.searchRecipients("me@bnxmail.com", null, "part", 10, "contacts");
        assertNull(res3.get(0).getAvatarUrl());
    }

    @Test
    @DisplayName("ProfilePictureController returns 404 when photo absent and fallback=false, and serves uploaded file when present")
    void testControllerFallbackAndServing() throws Exception {
        Path uploadDir = Paths.get(ProfilePictureService.DEFAULT_UPLOAD_DIR);
        Files.createDirectories(uploadDir);
        Path tempFile = uploadDir.resolve("unit_test_avatar_controller.png");
        Files.write(tempFile, new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});

        try {
            User withPic = new User();
            withPic.setId(70L);
            withPic.setUsername("picuser");
            withPic.setFirstName("Pic");
            withPic.setEmail("picuser@bnxmail.com");
            withPic.setProfilePicture("unit_test_avatar_controller.png");
            withPic.setActive(true);

            User withoutPic = new User();
            withoutPic.setId(71L);
            withoutPic.setUsername("nopic");
            withoutPic.setFirstName("NoPic");
            withoutPic.setEmail("nopic@bnxmail.com");
            withoutPic.setProfilePicture(null);
            withoutPic.setActive(true);

            UserRepository userRepo = (UserRepository) Proxy.newProxyInstance(
                    UserRepository.class.getClassLoader(),
                    new Class<?>[]{UserRepository.class},
                    (proxy, method, args) -> {
                        String m = method.getName();
                        String id = args != null && args.length > 0 && args[0] != null ? args[0].toString() : "";
                        if ("picuser@bnxmail.com".equalsIgnoreCase(id) || "picuser".equalsIgnoreCase(id)) {
                            return Optional.of(withPic);
                        }
                        if ("nopic@bnxmail.com".equalsIgnoreCase(id) || "nopic".equalsIgnoreCase(id)) {
                            return Optional.of(withoutPic);
                        }
                        return Optional.empty();
                    }
            );

            MailAccountRepository mailAccRepo = (MailAccountRepository) Proxy.newProxyInstance(
                    MailAccountRepository.class.getClassLoader(),
                    new Class<?>[]{MailAccountRepository.class},
                    (proxy, method, args) -> "findAllByEmailIgnoreCase".equals(method.getName())
                            ? Collections.emptyList()
                            : Optional.empty()
            );

            ProfilePictureController controller = new ProfilePictureController(userRepo, mailAccRepo, null, null);

            ResponseEntity<?> okRes = controller.getProfilePicture("picuser@bnxmail.com", false, "v1");
            assertEquals(HttpStatus.OK, okRes.getStatusCode());

            ResponseEntity<?> missingNoFallback = controller.getProfilePicture("nopic@bnxmail.com", false, null);
            assertEquals(HttpStatus.NOT_FOUND, missingNoFallback.getStatusCode());

            ResponseEntity<?> missingExternal = controller.getProfilePicture("unknown@gmail.com", false, null);
            assertEquals(HttpStatus.NOT_FOUND, missingExternal.getStatusCode());

            ResponseEntity<?> missingWithFallback = controller.getProfilePicture("nopic@bnxmail.com", true, null);
            assertEquals(HttpStatus.OK, missingWithFallback.getStatusCode());
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }
}
