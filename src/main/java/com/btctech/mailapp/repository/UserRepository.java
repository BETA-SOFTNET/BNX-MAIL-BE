package com.btctech.mailapp.repository;

import com.btctech.mailapp.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import java.util.Optional;
import java.util.List;

public interface UserRepository extends JpaRepository<User, Long> {
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"organization"})
    Optional<User> findByUsername(String username);

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"organization"})
    Optional<User> findByUsernameIgnoreCase(String username);

    boolean existsByUsername(String username);

    List<User> findByParent(User parent);

    // Find user by email (joining with MailAccount)
    @Query("SELECT u FROM User u JOIN MailAccount m ON u.id = m.userId WHERE m.email = :email")
    Optional<User> findByEmail(String email);

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"organization"})
    Optional<User> findFirstByEmailIgnoreCase(String email);

    Optional<User> findFirstByRecoveryEmailIgnoreCase(String recoveryEmail);

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"organization"})
    @Query("SELECT u FROM User u WHERE LOWER(u.email) = LOWER(:identifier) OR LOWER(u.recoveryEmail) = LOWER(:identifier) OR LOWER(u.username) = LOWER(:identifier)")
    List<User> findByIdentifierIgnoreCase(@org.springframework.data.repository.query.Param("identifier") String identifier);

    @Query("SELECT u FROM User u JOIN MailAccount m ON u.id = m.userId WHERE LOWER(m.email) = LOWER(:email)")
    Optional<User> findByMailAccountEmailIgnoreCase(@org.springframework.data.repository.query.Param("email") String email);

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"organization"})
    @Query("SELECT DISTINCT u FROM User u JOIN MailAccount m ON u.id = m.userId WHERE LOWER(m.email) = LOWER(:email)")
    List<User> findAllByMailAccountEmailIgnoreCase(@org.springframework.data.repository.query.Param("email") String email);

    @Query("SELECT u FROM User u WHERE LOWER(u.username) LIKE LOWER(CONCAT('%', :query, '%')) OR LOWER(u.email) LIKE LOWER(CONCAT('%', :query, '%')) OR LOWER(u.firstName) LIKE LOWER(CONCAT('%', :query, '%')) OR LOWER(u.lastName) LIKE LOWER(CONCAT('%', :query, '%'))")
    org.springframework.data.domain.Page<User> searchUsers(@org.springframework.data.repository.query.Param("query") String query, org.springframework.data.domain.Pageable pageable);

    org.springframework.data.domain.Page<User> findByActiveFalse(org.springframework.data.domain.Pageable pageable);

    Optional<User> findByPanNumber(String panNumber);
    Optional<User> findByGstin(String gstin);
    boolean existsByGstin(String gstin);

    @Query("SELECT u FROM User u WHERE u.phoneNumber IS NOT NULL AND u.phoneNumber <> '' AND u.phoneNumber LIKE CONCAT('%', :tail)")
    List<User> findByPhoneNumberContainingTail(@org.springframework.data.repository.query.Param("tail") String tail);

    @Query("SELECT u FROM User u LEFT JOIN FETCH u.parent WHERE u.isSubId = true AND ((u.phoneNumber IS NOT NULL AND u.phoneNumber LIKE CONCAT('%', :tail)) OR (u.parent IS NOT NULL AND u.parent.phoneNumber IS NOT NULL AND u.parent.phoneNumber LIKE CONCAT('%', :tail)))")
    List<User> findSubIdsByPhoneTail(@org.springframework.data.repository.query.Param("tail") String tail);
}
