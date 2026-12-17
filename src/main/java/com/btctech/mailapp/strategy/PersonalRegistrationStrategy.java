package com.btctech.mailapp.strategy;

import com.btctech.mailapp.dto.RegisterRequest;
import com.btctech.mailapp.entity.AccountType;
import com.btctech.mailapp.entity.User;
import com.btctech.mailapp.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.Period;

@Service
@RequiredArgsConstructor
public class PersonalRegistrationStrategy implements RegistrationStrategy {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    @Override
    public User register(RegisterRequest request) {
        String normalizedUsername = request.getUsername() != null
                ? request.getUsername().trim().toLowerCase(java.util.Locale.ROOT)
                : null;
        User user = new User();
        user.setUsername(normalizedUsername);
        String defaultEmail = (normalizedUsername != null && normalizedUsername.contains("@"))
                ? normalizedUsername
                : (normalizedUsername != null ? normalizedUsername : "") + "@bnxmail.com";
        user.setEmail(defaultEmail);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setFirstName(request.getFirstName());
        user.setLastName(request.getLastName());
        user.setPhoneNumber(request.getPhoneNumber());
        user.setDob(request.getDob());
        user.setActive(true);

        if (request.getDob() != null) {
            int age = Period.between(request.getDob(), LocalDate.now()).getYears();
            if (age < 18) {
                user.setAccountType(AccountType.CHILD);
                user.setRole("CHILD_USER");
                user.setApproved(true); // Frictionless MVP: Auto-approve for now
                // Link to eligible non-child parent if email provided
                if (request.getParentEmail() != null && !request.getParentEmail().trim().isEmpty()) {
                    String normalizedParentEmail = request.getParentEmail().trim().toLowerCase(java.util.Locale.ROOT);
                    java.util.List<User> mailOwners = userRepository.findAllByMailAccountEmailIgnoreCase(normalizedParentEmail);
                    User eligibleParent = null;
                    if (mailOwners != null) {
                        eligibleParent = mailOwners.stream()
                                .filter(u -> u != null && Boolean.TRUE.equals(u.getActive())
                                        && u.getAccountType() != AccountType.CHILD)
                                .findFirst()
                                .orElse(null);
                    }
                    if (eligibleParent == null) {
                        eligibleParent = userRepository.findFirstByEmailIgnoreCase(normalizedParentEmail)
                                .filter(u -> Boolean.TRUE.equals(u.getActive())
                                        && u.getAccountType() != AccountType.CHILD)
                                .orElse(null);
                    }
                    if (eligibleParent != null) {
                        user.setParent(eligibleParent);
                    }
                }
            } else {
                user.setAccountType(AccountType.PUBLIC);
                user.setRole("PUBLIC_USER");
                user.setApproved(true);
            }
        } else {
            // Default if no DOB provided (should ideally be required for Personal)
            user.setAccountType(AccountType.PUBLIC);
            user.setRole("PUBLIC_USER");
            user.setApproved(true);
        }

        return userRepository.save(user);
    }

    @Override
    public String getMode() {
        return "PERSONAL";
    }
}
