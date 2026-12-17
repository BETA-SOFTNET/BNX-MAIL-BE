package com.btctech.mailapp.config;

import com.btctech.mailapp.dto.CreateEmailRequest;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.BusinessProfile;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.repository.BusinessProfileRepository;
import com.btctech.mailapp.repository.UserRepository;
import com.btctech.mailapp.service.MailboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Provisions the 10 special @bnxmail.com Business Primary accounts without UI or mobile verification
 * when app.seed-special-business-accounts=true.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SpecialBusinessAccountSeeder implements CommandLineRunner {

    private static final List<String> SPECIAL_HANDLES = List.of(
            "beta", "admin", "sales", "support", "test", "test1", "test2", "test3", "balajiravi", "mrb");

    private static final List<String> SPECIAL_PERSONAL_HANDLES = List.of("test4", "test5");

    private final UserRepository userRepository;
    private final BusinessProfileRepository businessProfileRepository;
    private final PasswordEncoder passwordEncoder;
    private final MailboxService mailboxService;

    @Value("${app.seed-special-business-accounts:false}")
    private boolean enabled;

    @Value("${app.special-accounts-password:}")
    private String defaultPassword;

    @Override
    public void run(String... args) {
        if (!enabled || defaultPassword == null || defaultPassword.isBlank()) {
            return;
        }
        for (String handle : SPECIAL_HANDLES) {
            if (userRepository.existsByUsername(handle)) {
                continue;
            }
            try {
                User user = new User();
                user.setUsername(handle);
                user.setPassword(passwordEncoder.encode(defaultPassword));
                user.setFirstName(handle);
                user.setLastName("Admin");
                user.setAccountType(AccountType.BUSINESS);
                user.setIsPrimary(true);
                user.setIsSubId(false);
                user.setRole("ORG_ADMIN");
                user.setActive(true);
                user.setApproved(true);
                userRepository.save(user);

                BusinessProfile profile = new BusinessProfile();
                profile.setUser(user);
                profile.setBusinessName("Beta Softnet");
                profile.setBusinessType("Sole Proprietorship");
                profile.setBusinessFlow("primary");
                profile.setIndustry("IT");
                profile.setCompanySize("1-10 employees");
                profile.setBusinessWebsite("https://beta-softnet.com");
                profile.setBusinessAddress("Beta Towers, No. 12, Main Road, Tiruvallur, Tamil Nadu 602001, India");
                profile.setAcceptTerms(true);
                profile.setOnboarded(true);
                businessProfileRepository.save(profile);

                CreateEmailRequest mailReq = new CreateEmailRequest();
                mailReq.setEmailName(handle);
                mailReq.setPassword(defaultPassword);
                mailboxService.createCustomEmail(user, mailReq, defaultPassword, "bnxmail.com");
                log.info("[SEED] Provisioned special business account: {}@bnxmail.com", handle);
            } catch (Exception e) {
                log.warn("[SEED] Failed to provision {}@bnxmail.com: {}", handle, e.getMessage());
            }
        }

        for (String handle : SPECIAL_PERSONAL_HANDLES) {
            if (userRepository.existsByUsername(handle)) {
                continue;
            }
            try {
                User user = new User();
                user.setUsername(handle);
                user.setPassword(passwordEncoder.encode(defaultPassword));
                user.setFirstName(handle);
                user.setLastName("User");
                user.setAccountType(AccountType.PUBLIC);
                user.setIsPrimary(true);
                user.setIsSubId(false);
                user.setRole("USER");
                user.setActive(true);
                user.setApproved(true);
                userRepository.save(user);

                CreateEmailRequest mailReq = new CreateEmailRequest();
                mailReq.setEmailName(handle);
                mailReq.setPassword(defaultPassword);
                mailboxService.createCustomEmail(user, mailReq, defaultPassword, "bnxmail.com");
                log.info("[SEED] Provisioned special personal account: {}@bnxmail.com", handle);
            } catch (Exception e) {
                log.warn("[SEED] Failed to provision {}@bnxmail.com: {}", handle, e.getMessage());
            }
        }
    }
}
