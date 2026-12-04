package com.duemet.organization.services;

import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.*;

/**
 * Four test businesses, one per plan (Starter, Studio, Business, Chain), for trying the live platform.
 * They are recognised by the slug prefix {@value #PREFIX} and owner emails at {@value #DOMAIN}. Seeding is safe to
 * repeat (only missing ones are created). New ones start hidden; the super admin shows or hides them.
 */
@Service
public class TestBusinessService {

    public static final String PREFIX = "duemet-test-";
    public static final String DOMAIN = "duemet-test.example";

    /** plan, slug suffix, name, category slug, description, branch names, staff names, services (name|minutes|price). */
    private record Def(String plan, String key, String name, String category, String about,
                       List<String> branches, List<String> staff, List<String> services) {}

    private static final List<Def> DEFS = List.of(
            new Def("STARTER", "starter", "Test Salon (Starter)", "beauty-salons",
                    "Test business on the Starter plan. Not a real business.",
                    List.of("Gulberg"), List.of("Hina", "Bilal"),
                    List.of("Haircut|45|1500", "Beard trim|30|800", "Hair colour|90|4500")),
            new Def("STUDIO", "studio", "Test Skin Studio (Studio)", "beauty-salons",
                    "Test business on the Studio plan. Not a real business.",
                    List.of("Clifton", "DHA Phase 5"), List.of("Sana", "Maryam", "Ayesha", "Zara"),
                    List.of("Hydrating facial|60|4500", "Chemical peel|45|6500", "Skin consultation|30|2000")),
            new Def("BUSINESS", "business", "Test Dental Care (Business)", "health-medical",
                    "Test business on the Business plan. Not a real business.",
                    List.of("PECHS", "Gulshan", "North Nazimabad"),
                    List.of("Dr. Ahmed", "Dr. Fatima", "Dr. Usman", "Dr. Nida", "Dr. Kamran", "Dr. Sara"),
                    List.of("Dental check-up|30|3000", "Scaling & polishing|45|5000", "Teeth whitening|90|18000")),
            new Def("CHAIN", "chain", "Test Fitness Club (Chain)", "fitness-sports",
                    "Test business on the Chain plan. Not a real business.",
                    List.of("Bahadurabad", "Gulshan-e-Iqbal", "Tariq Road", "Saddar"),
                    List.of("Coach Ali", "Coach Hamza", "Coach Rida", "Coach Omar", "Coach Iqra", "Coach Danish",
                            "Coach Laiba", "Coach Fahad"),
                    List.of("Personal training|60|3500", "Strength assessment|45|2500", "Group class|60|1500")));

    private static final List<String> PHOTOS = List.of("barber", "salon-chairs", "facial", "spa", "clinic", "gym");

    private final JdbcSupport jdbc;
    private final PasswordEncoder passwords;
    private final PlanCatalogService plans;
    private final com.duemet.organization.repository.AuditEventRepository auditEvents;
    private final SecureRandom random = new SecureRandom();

    public TestBusinessService(JdbcSupport jdbc, PasswordEncoder passwords, PlanCatalogService plans,
                               com.duemet.organization.repository.AuditEventRepository auditEvents) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.plans = plans;
        this.auditEvents = auditEvents;
    }

    public List<Map<String, Object>> list() {
        return jdbc.jdbc().queryForList("""
                SELECT b.id, b.name, b.slug, b.publish_status AS "publishStatus", b.organization_id AS "organizationId",
                       (b.publish_status = 'PUBLISHED' AND b.status = 'APPROVED') AS visible,
                       COALESCE((SELECT p.code FROM organization_subscriptions s JOIN subscription_plans p ON p.id = s.plan_id
                         WHERE s.organization_id = b.organization_id ORDER BY s.id DESC LIMIT 1), 'STARTER') AS plan,
                       (SELECT u.email FROM users u WHERE u.email = 'owner-' || substr(b.slug, :n) || '@' || :d) AS "ownerEmail",
                       (SELECT count(*) FROM branches br WHERE br.business_id = b.id AND br.deleted_at IS NULL) AS branches,
                       (SELECT count(*) FROM staff s JOIN branches br ON br.id = s.branch_id
                         WHERE br.business_id = b.id AND s.deleted_at IS NULL) AS staff
                  FROM businesses b
                 WHERE b.slug LIKE :p AND b.deleted_at IS NULL
                 ORDER BY b.id
                """, jdbc.params().addValue("p", PREFIX + "%").addValue("n", PREFIX.length() + 1).addValue("d", DOMAIN));
    }

    /** Creates whichever of the four are missing. Returns the new owner logins (passwords are shown only once). */
    @Transactional
    public List<Map<String, Object>> seed(Long adminId) {
        List<Map<String, Object>> created = new ArrayList<>();
        for (Def d : DEFS) {
            String slug = PREFIX + d.key();
            if (jdbc.exists("SELECT count(*) FROM businesses WHERE slug = :s", jdbc.params().addValue("s", slug))) {
                continue;
            }
            String password = newPassword();
            Long orgId = create(d, slug, password);
            if (!"STARTER".equals(d.plan())) {
                plans.grantPlan(orgId, d.plan(), 730, "Test business (seeded by admin)", adminId);
            }
            created.add(Map.of("name", d.name(), "plan", d.plan(), "email", ownerEmail(d.key()), "password", password));
        }
        record(adminId, "TEST_BUSINESSES_SEEDED", "business", null, Map.of("created", created.size()));
        return created;
    }

    @Transactional
    public void setVisible(Long businessId, boolean visible, Long adminId) {
        requireTest(businessId);
        jdbc.update("UPDATE businesses SET publish_status = :ps, updated_at = NOW() WHERE id = :id",
                jdbc.params().addValue("ps", visible ? "PUBLISHED" : "DRAFT").addValue("id", businessId));
        record(adminId, visible ? "TEST_BUSINESS_SHOWN" : "TEST_BUSINESS_HIDDEN", "business", businessId, Map.of());
    }

    /** New owner password (for logging in as the test business). */
    @Transactional
    public Map<String, Object> resetPassword(Long businessId, Long adminId) {
        String slug = requireTest(businessId);
        String email = ownerEmail(slug.substring(PREFIX.length()));
        String password = newPassword();
        int n = jdbc.update("UPDATE users SET password_hash = :h, updated_at = NOW() WHERE email = :e",
                jdbc.params().addValue("h", passwords.encode(password)).addValue("e", email));
        if (n == 0) {
            throw new IllegalStateException("The owner login for this test business is missing.");
        }
        record(adminId, "TEST_BUSINESS_PASSWORD_RESET", "business", businessId, Map.of());
        return Map.of("email", email, "password", password);
    }

    // ------------------------------------------------------------------ helpers

    /** Every admin action here lands in the audit log (Admin → Audit logs). */
    private void record(Long adminId, String action, String entityType, Long entityId, Map<String, ?> details) {
        auditEvents.save(com.duemet.organization.model.AuditEvent.builder()
                .actor(adminId == null ? null : com.duemet.identity.model.User.builder().id(adminId).build())
                .action(action).entityType(entityType).entityId(entityId)
                .afterState(new LinkedHashMap<>(details))
                .build());
    }

    private String requireTest(Long businessId) {
        return jdbc.findOne("SELECT slug FROM businesses WHERE id = :id AND slug LIKE :p AND deleted_at IS NULL",
                        jdbc.params().addValue("id", businessId).addValue("p", PREFIX + "%"), (rs, i) -> rs.getString(1))
                .orElseThrow(() -> new IllegalArgumentException("Only test businesses can be changed here."));
    }

    private static String ownerEmail(String key) {
        return "owner-" + key + "@" + DOMAIN;
    }

    private String newPassword() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789";
        StringBuilder sb = new StringBuilder("Test-");
        for (int i = 0; i < 10; i++) sb.append(chars.charAt(random.nextInt(chars.length())));
        return sb.append("#7").toString();
    }

    private Long create(Def d, String slug, String password) {
        Long category = jdbc.findOne("SELECT id FROM categories WHERE slug = :s",
                jdbc.params().addValue("s", d.category()), (rs, i) -> rs.getLong(1)).orElse(null);
        String mode = "AT_PROVIDER";

        Long org = jdbc.insert("""
                INSERT INTO organizations (name, slug, status, default_currency, country_code, timezone, city, listing_mode, created_at, updated_at)
                VALUES (:n, :s, 'ACTIVE', 'PKR', 'PK', 'Asia/Karachi', 'Karachi', 'BUSINESS', NOW(), NOW())
                """, jdbc.params().addValue("n", d.name()).addValue("s", slug));

        Long owner = jdbc.insert("""
                INSERT INTO users (email, password_hash, first_name, last_name, status, provider_intent, email_verified_at, created_at, updated_at)
                VALUES (:e, :h, 'Test', :l, 'ACTIVE', 'BUSINESS', NOW(), NOW(), NOW())
                """, jdbc.params().addValue("e", ownerEmail(d.key())).addValue("h", passwords.encode(password))
                .addValue("l", "Owner (" + d.plan().charAt(0) + d.plan().substring(1).toLowerCase() + ")"));
        jdbc.update("""
                INSERT INTO organization_members (organization_id, user_id, status, joined_at, created_at, updated_at)
                VALUES (:o, :u, 'ACTIVE', NOW(), NOW(), NOW())
                """, jdbc.params().addValue("o", org).addValue("u", owner));
        jdbc.update("""
                INSERT INTO member_roles (user_id, role_id, organization_id, granted_at)
                VALUES (:u, (SELECT id FROM roles WHERE code = 'ORG_OWNER' AND is_system LIMIT 1), :o, NOW())
                """, jdbc.params().addValue("o", org).addValue("u", owner));

        Long biz = jdbc.insert("""
                INSERT INTO businesses (name, slug, description, status, is_verified, publish_status, listing_mode, provider_type,
                                        service_mode, onboarding_state, ops_status, organization_id, primary_category_id,
                                        timezone, created_at, updated_at)
                VALUES (:n, :s, :a, 'APPROVED', TRUE, 'DRAFT', 'BUSINESS', 'BUSINESS', :m, 'PROFILE_COMPLETE', 'AVAILABLE',
                        :o, :c, 'Asia/Karachi', NOW(), NOW())
                """, jdbc.params().addValue("n", d.name()).addValue("s", slug).addValue("a", d.about())
                .addValue("m", mode).addValue("o", org).addValue("c", category));
        if (category != null) {
            jdbc.update("INSERT INTO business_categories (business_id, category_id) VALUES (:b, :c)",
                    jdbc.params().addValue("b", biz).addValue("c", category));
        }

        // Spread branches around Karachi so each shows its own map pin.
        double[][] pins = {{24.8138, 67.0300}, {24.8710, 67.0640}, {24.9180, 67.0970}, {24.9420, 67.0350}};
        List<Long> branchIds = new ArrayList<>();
        for (int i = 0; i < d.branches().size(); i++) {
            String bn = d.branches().get(i);
            Long br = jdbc.insert("""
                    INSERT INTO branches (name, address, business_id, latitude, longitude, timezone, is_active, sort_order,
                                          country_code, region, city, is_implicit, created_at, updated_at)
                    VALUES (:n, :a, :b, :lat, :lon, 'Asia/Karachi', TRUE, :i, 'PK', 'Sindh', 'Karachi', FALSE, NOW(), NOW())
                    """, jdbc.params().addValue("n", bn).addValue("a", "Test address, " + bn).addValue("b", biz)
                    .addValue("lat", pins[i % pins.length][0] + i * 0.002).addValue("lon", pins[i % pins.length][1])
                    .addValue("i", i));
            branchIds.add(br);
            for (int day = 1; day <= 7; day++) {
                jdbc.update("""
                        INSERT INTO branch_working_hours (branch_id, day_of_week, start_time, end_time, closed, slot_step_minutes)
                        VALUES (:b, :d, TIME '10:00', TIME '20:00', :closed, 15)
                        """, jdbc.params().addValue("b", br).addValue("d", day).addValue("closed", day == 7));
            }
        }

        for (int i = 0; i < d.staff().size(); i++) {
            jdbc.update("""
                    INSERT INTO staff (branch_id, display_name, designation, rating_avg, is_active, is_implicit, sort_order, created_at, updated_at)
                    VALUES (:b, :n, 'Specialist', 0, TRUE, FALSE, :i, NOW(), NOW())
                    """, jdbc.params().addValue("b", branchIds.get(i % branchIds.size())).addValue("n", d.staff().get(i))
                    .addValue("i", i));
        }

        int sort = 0;
        for (String s : d.services()) {
            String[] p = s.split("\\|");
            jdbc.update("""
                    INSERT INTO services (name, description, duration_minutes, base_price, business_id, is_active, buffer_minutes,
                                          capacity, is_group_service, max_concurrent, currency, sort_order, created_at, updated_at,
                                          service_mode, pricing_type, allows_home_service)
                    VALUES (:n, 'Test service.', :m, :p, :b, TRUE, 0, 1, FALSE, 1, 'PKR', :i, NOW(), NOW(), :mode, 'FIXED', FALSE)
                    """, jdbc.params().addValue("n", p[0]).addValue("m", Integer.parseInt(p[1]))
                    .addValue("p", new java.math.BigDecimal(p[2])).addValue("b", biz).addValue("i", sort++).addValue("mode", mode));
        }

        for (int i = 0; i < 2; i++) {
            String photo = PHOTOS.get((DEFS.indexOf(d) * 2 + i) % PHOTOS.size());
            Long media = jdbc.insert("""
                    INSERT INTO media_assets (owner_type, owner_id, storage_key, url, mime_type, sort_order)
                    VALUES ('BUSINESS', :b, :k, :u, 'image/jpeg', :i)
                    """, jdbc.params().addValue("b", biz).addValue("k", "test/" + photo + ".jpg")
                    .addValue("u", "/landing/" + photo + ".jpg").addValue("i", i));
            jdbc.update("INSERT INTO business_media (business_id, media_asset_id, role) VALUES (:b, :m, 'gallery')",
                    jdbc.params().addValue("b", biz).addValue("m", media));
        }
        return org;
    }
}
