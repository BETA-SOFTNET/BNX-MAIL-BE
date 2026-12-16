package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.MailAccount;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.repository.MailAccountRepository;
import com.btctech.mailapp.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class ProfilePictureService {

    public static final String DEFAULT_UPLOAD_DIR = "uploads/profile-pictures";
    private static final long EMAIL_CACHE_TTL_MS = 10_000L;

    private record CachedEmailAvatar(String url, long expiresAt) {}

    private final UserRepository userRepository;
    private final MailAccountRepository mailAccountRepository;
    private final Path uploadDir;
    private final Map<String, CachedEmailAvatar> emailAvatarCache = new ConcurrentHashMap<>();

    @Autowired
    public ProfilePictureService(
            @Autowired(required = false) UserRepository userRepository,
            @Autowired(required = false) MailAccountRepository mailAccountRepository) {
        this(userRepository, mailAccountRepository, Paths.get(DEFAULT_UPLOAD_DIR));
    }

    public ProfilePictureService(
            UserRepository userRepository,
            MailAccountRepository mailAccountRepository,
            Path uploadDir) {
        this.userRepository = userRepository;
        this.mailAccountRepository = mailAccountRepository;
        this.uploadDir = uploadDir != null ? uploadDir : Paths.get(DEFAULT_UPLOAD_DIR);
    }

    public record ResolvedPictureData(String pictureValue, String displayName, String resolvedUrl) {}

    public void clearCache() {
        emailAvatarCache.clear();
    }

    public String resolveAvatarUrlForEmail(String email) {
        if (email == null || email.trim().isEmpty()) {
            return null;
        }
        String cleanEmail = email.trim().toLowerCase();
        if (!cleanEmail.contains("@")) {
            return null;
        }
        long now = System.currentTimeMillis();
        CachedEmailAvatar cached = emailAvatarCache.get(cleanEmail);
        if (cached != null && now < cached.expiresAt()) {
            return cached.url();
        }
        ResolvedPictureData resolved = resolveForEmail(cleanEmail);
        String url = resolved != null ? resolved.resolvedUrl() : null;
        emailAvatarCache.put(cleanEmail, new CachedEmailAvatar(url, now + EMAIL_CACHE_TTL_MS));
        return url;
    }

    public String resolveAvatarUrlForUser(User user) {
        if (user == null || Boolean.FALSE.equals(user.getActive())) {
            return null;
        }
        String pic = user.getProfilePicture();
        if (pic == null || pic.trim().isEmpty()) {
            return null;
        }
        String identifier = (user.getUsername() != null && !user.getUsername().trim().isEmpty())
                ? user.getUsername().trim()
                : (user.getEmail() != null && !user.getEmail().trim().isEmpty()
                        ? user.getEmail().trim().toLowerCase()
                        : String.valueOf(user.getId()));
        return buildPublicUrl(pic, identifier, true, uploadDir);
    }

    public ResolvedPictureData resolveForIdentifier(String usernameOrEmail) {
        if (usernameOrEmail == null || usernameOrEmail.trim().isEmpty()) {
            return null;
        }
        String clean = usernameOrEmail.trim();
        if (clean.contains("@")) {
            return resolveForEmail(clean.toLowerCase());
        }
        if (clean.matches("\\d+") && userRepository != null) {
            try {
                Optional<User> userOpt = userRepository.findById(Long.parseLong(clean));
                if (userOpt.isPresent()) {
                    User u = userOpt.get();
                    if (Boolean.FALSE.equals(u.getActive())) return null;
                    String displayName = resolveUserDisplayName(u, clean);
                    String pic = trimToNull(u.getProfilePicture());
                    String url = buildPublicUrl(pic, clean, true, uploadDir);
                    return new ResolvedPictureData(pic, displayName, url);
                }
            } catch (Exception ignored) {}
            return null;
        }
        if (userRepository != null) {
            Optional<User> userOpt = findUserByUsernameSafe(clean);
            if (userOpt.isPresent()) {
                User u = userOpt.get();
                if (Boolean.FALSE.equals(u.getActive())) return null;
                String displayName = resolveUserDisplayName(u, clean);
                String pic = trimToNull(u.getProfilePicture());
                String url = buildPublicUrl(pic, u.getUsername() != null ? u.getUsername() : clean, true, uploadDir);
                return new ResolvedPictureData(pic, displayName, url);
            }
        }
        return null;
    }

    public ResolvedPictureData resolveForEmail(String cleanEmail) {
        if (cleanEmail == null || cleanEmail.trim().isEmpty()) {
            return null;
        }
        String normalized = cleanEmail.trim().toLowerCase();

        // 1. Check MailAccount first (account-specific avatar -> fallback to owner User avatar)
        if (mailAccountRepository != null) {
            Optional<MailAccount> accOpt = findActiveMailAccountByEmail(normalized);
            if (accOpt.isPresent()) {
                MailAccount acc = accOpt.get();
                String displayName = trimToNull(acc.getEmailName()) != null ? acc.getEmailName().trim() : normalized;
                String accPic = trimToNull(acc.getProfilePicture());
                if (accPic != null) {
                    String accUrl = buildPublicUrl(accPic, normalized, true, uploadDir);
                    if (accUrl != null) {
                        return new ResolvedPictureData(accPic, displayName, accUrl);
                    }
                }
                if (userRepository != null && acc.getUserId() != null) {
                    try {
                        Optional<User> ownerOpt = userRepository.findById(acc.getUserId());
                        if (ownerOpt.isPresent()) {
                            User owner = ownerOpt.get();
                            if (Boolean.FALSE.equals(owner.getActive())) {
                                return null;
                            }
                            String ownerName = resolveUserDisplayName(owner, displayName);
                            String ownerPic = trimToNull(owner.getProfilePicture());
                            String ownerUrl = buildPublicUrl(ownerPic, normalized, true, uploadDir);
                            return new ResolvedPictureData(ownerUrl != null ? ownerPic : null, ownerName, ownerUrl);
                        }
                    } catch (Exception ignored) {}
                }
                return new ResolvedPictureData(null, displayName, null);
            }
        }

        // 2. Fallback to User lookups (never guess external addresses by local-part username)
        if (userRepository != null) {
            Optional<User> userOpt = findUserByExactEmailSafe(normalized);
            if (userOpt.isPresent()) {
                User user = userOpt.get();
                if (Boolean.FALSE.equals(user.getActive())) {
                    return null;
                }
                String displayName = resolveUserDisplayName(user, normalized);
                String pic = trimToNull(user.getProfilePicture());
                String url = buildPublicUrl(pic, normalized, true, uploadDir);
                return new ResolvedPictureData(url != null ? pic : null, displayName, url);
            }
        }

        return null;
    }

    public static String resolveAvatarUrlStatic(MailAccount acc, User user, String identifier) {
        if (acc != null && !Boolean.FALSE.equals(acc.getActive())) {
            String accPic = trimToNull(acc.getProfilePicture());
            if (accPic != null) {
                String url = buildPublicUrl(accPic, identifier, true, Paths.get(DEFAULT_UPLOAD_DIR));
                if (url != null) return url;
            }
        }
        if (user != null && !Boolean.FALSE.equals(user.getActive())) {
            String userPic = trimToNull(user.getProfilePicture());
            if (userPic != null) {
                return buildPublicUrl(userPic, identifier, true, Paths.get(DEFAULT_UPLOAD_DIR));
            }
        }
        return null;
    }

    public static String buildPublicUrl(String rawPicture, String identifier, boolean verifyLocalFile, Path baseDir) {
        String pic = trimToNull(rawPicture);
        if (pic == null) {
            return null;
        }
        if (pic.startsWith("data:") || pic.startsWith("http://") || pic.startsWith("https://")) {
            return pic;
        }
        if (pic.startsWith("/api/")) {
            return pic;
        }

        Path root = (baseDir != null ? baseDir : Paths.get(DEFAULT_UPLOAD_DIR)).toAbsolutePath().normalize();
        Path filePath;
        try {
            filePath = root.resolve(pic).normalize();
            if (!filePath.startsWith(root)) {
                return null;
            }
            if (verifyLocalFile && (!Files.exists(filePath) || !Files.isRegularFile(filePath) || !Files.isReadable(filePath) || Files.size(filePath) <= 0)) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }

        String safeIdentifier = trimToNull(identifier);
        if (safeIdentifier == null) {
            return null;
        }
        String version = computeVersionToken(pic);
        return "/api/users/profile-picture/" + safeIdentifier + "?v=" + version;
    }

    public Path resolveSafeFilePath(String fileName) {
        String pic = trimToNull(fileName);
        if (pic == null) return null;
        try {
            Path root = uploadDir.toAbsolutePath().normalize();
            Path resolved = root.resolve(pic).normalize();
            if (!resolved.startsWith(root)) {
                return null;
            }
            return resolved;
        } catch (Exception e) {
            return null;
        }
    }

    public static String computeVersionToken(String value) {
        if (value == null) return "0";
        return Integer.toHexString(value.hashCode());
    }

    private Optional<MailAccount> findActiveMailAccountByEmail(String cleanEmail) {
        try {
            List<MailAccount> list = mailAccountRepository.findAllByEmailIgnoreCase(cleanEmail);
            if (list != null && !list.isEmpty()) {
                Optional<MailAccount> active = list.stream()
                        .filter(a -> a != null && !Boolean.FALSE.equals(a.getActive()))
                        .findFirst();
                if (active.isPresent()) return active;
            }
        } catch (Exception ignored) {}
        try {
            Optional<MailAccount> opt = mailAccountRepository.findByEmail(cleanEmail);
            if (opt != null && opt.isPresent() && !Boolean.FALSE.equals(opt.get().getActive())) {
                return opt;
            }
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    private Optional<User> findUserByExactEmailSafe(String cleanEmail) {
        try {
            Optional<User> opt = userRepository.findByMailAccountEmailIgnoreCase(cleanEmail);
            if (opt != null && opt.isPresent()) return opt;
        } catch (Exception ignored) {}
        try {
            Optional<User> opt = userRepository.findFirstByEmailIgnoreCase(cleanEmail);
            if (opt != null && opt.isPresent()) return opt;
        } catch (Exception ignored) {}
        try {
            Optional<User> opt = userRepository.findFirstByRecoveryEmailIgnoreCase(cleanEmail);
            if (opt != null && opt.isPresent()) return opt;
        } catch (Exception ignored) {}
        try {
            Optional<User> opt = userRepository.findByEmail(cleanEmail);
            if (opt != null && opt.isPresent()) return opt;
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    private Optional<User> findUserByUsernameSafe(String username) {
        try {
            Optional<User> opt = userRepository.findByUsernameIgnoreCase(username);
            if (opt != null && opt.isPresent()) return opt;
        } catch (Exception ignored) {}
        try {
            Optional<User> opt = userRepository.findByUsername(username);
            if (opt != null && opt.isPresent()) return opt;
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    private String resolveUserDisplayName(User user, String fallback) {
        if (user == null) return fallback;
        String fn = trimToNull(user.getFirstName());
        if (fn != null) return fn;
        String dn = trimToNull(user.getDisplayName());
        if (dn != null) return dn;
        String un = trimToNull(user.getUsername());
        return un != null ? un : fallback;
    }

    private static String trimToNull(String val) {
        if (val == null) return null;
        String t = val.trim();
        return t.isEmpty() ? null : t;
    }
}
