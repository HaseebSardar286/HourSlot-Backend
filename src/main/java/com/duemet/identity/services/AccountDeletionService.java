package com.duemet.identity.services;

import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * "Delete my account" (required by Google Play and the App Store for apps with sign-up).
 * Personal data is removed and the account can never sign in again. Booking, payment and review rows
 * stay, because businesses need them for their records and taxes, but they now point to an anonymous
 * "Deleted user" with no email or phone. A business the person ran alone is unpublished.
 */
@Service
public class AccountDeletionService {

    private static final Logger log = LogManager.getLogger(AccountDeletionService.class);
    public static final String DELETED = "DELETED";

    private final JdbcSupport jdbc;
    private final PasswordEncoder passwordEncoder;

    public AccountDeletionService(JdbcSupport jdbc, PasswordEncoder passwordEncoder) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
    }

    @Transactional
    public void deleteAccount(Long userId) {
        var p = jdbc.params().addValue("id", userId);

        // Businesses this person runs alone: take them off Explore and search.
        int hidden = jdbc.update("""
                UPDATE businesses SET publish_status = 'DRAFT', is_online = FALSE
                WHERE organization_id IN (
                    SELECT m.organization_id FROM organization_members m
                    WHERE m.user_id = :id AND m.deleted_at IS NULL
                      AND NOT EXISTS (SELECT 1 FROM organization_members o
                                      WHERE o.organization_id = m.organization_id AND o.user_id <> :id
                                        AND o.deleted_at IS NULL))
                """, p);
        jdbc.update("UPDATE organization_members SET deleted_at = NOW(), updated_at = NOW() WHERE user_id = :id AND deleted_at IS NULL", p);
        // Staff profiles stay in the business's history; only the login link goes.
        jdbc.update("UPDATE staff SET user_id = NULL WHERE user_id = :id", p);

        // Sessions and one-time codes.
        jdbc.update("UPDATE auth_refresh_tokens SET revoked_at = NOW() WHERE user_id = :id AND revoked_at IS NULL", p);
        jdbc.update("DELETE FROM push_subscriptions WHERE user_id = :id", p);
        jdbc.update("DELETE FROM password_reset_tokens WHERE user_id = :id", p);
        jdbc.update("DELETE FROM email_verification_tokens WHERE user_id = :id", p);

        // Personal details kept elsewhere.
        jdbc.update("DELETE FROM customer_addresses WHERE customer_user_id = :id", p);
        jdbc.update("DELETE FROM favorites WHERE customer_user_id = :id", p);
        jdbc.update("DELETE FROM notification_preferences WHERE user_id = :id", p);
        jdbc.update("DELETE FROM notifications WHERE user_id = :id", p);
        jdbc.update("DELETE FROM waitlist_entries WHERE customer_user_id = :id", p);
        jdbc.update("DELETE FROM community_members WHERE user_id = :id", p);
        jdbc.update("""
                UPDATE customer_profiles SET address_line1 = NULL, address_line2 = NULL, city = NULL, region = NULL,
                    postal_code = NULL, date_of_birth = NULL, gender = NULL, metadata = NULL, deleted_at = NOW()
                WHERE user_id = :id
                """, p);

        // The account itself: anonymous, unusable password, never active again.
        jdbc.update("""
                UPDATE users SET email = :email, first_name = 'Deleted', last_name = 'user', phone_number = NULL,
                    password_hash = :hash, status = :status, provider_intent = NULL, email_verified_at = NULL,
                    deleted_at = NOW(), updated_at = NOW()
                WHERE id = :id
                """, p.addValue("email", "deleted-" + userId + "@deleted.invalid")
                .addValue("hash", passwordEncoder.encode(UUID.randomUUID().toString()))
                .addValue("status", DELETED));
        log.info("Account deleted userId={} businessesUnpublished={}", userId, hidden);
    }
}
