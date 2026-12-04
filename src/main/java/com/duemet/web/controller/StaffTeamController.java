package com.duemet.web.controller;

import com.duemet.identity.dto.MessageResponse;
import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.media.services.ImageStore;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.Organization;
import com.duemet.organization.model.Staff;
import com.duemet.organization.repository.StaffRepository;
import com.duemet.organization.services.StaffInviteService;
import com.duemet.organization.services.TenancyService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Team management beyond the basic staff CRUD: photos, own profile, app invites, pause, reassign before remove. */
@RestController
@RequestMapping("/api/business/staff")
public class StaffTeamController {

    /** Bookings that still need this person (not finished or cancelled, and not in the past). */
    private static final String UPCOMING = """
            FROM booking_items bi
            JOIN bookings b ON b.id = bi.booking_id
           WHERE bi.staff_id = :s
             AND b.status NOT IN ('CANCELLED','CANCELED','COMPLETED','NO_SHOW','REJECTED','DECLINED')
             AND COALESCE(bi.end_time, b.booking_time) >= NOW()
            """;

    private final UserRepository users;
    private final StaffRepository staffRepository;
    private final TenancyService tenancy;
    private final StaffInviteService invites;
    private final ImageStore images;
    private final JdbcSupport jdbc;

    @org.springframework.beans.factory.annotation.Autowired
    private com.duemet.organization.services.PlanLimitService planLimits;

    public StaffTeamController(UserRepository users, StaffRepository staffRepository, TenancyService tenancy,
                               StaffInviteService invites, ImageStore images, JdbcSupport jdbc) {
        this.users = users;
        this.staffRepository = staffRepository;
        this.tenancy = tenancy;
        this.invites = invites;
        this.images = images;
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ own profile (staff member)

    @GetMapping("/me")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> me(@AuthenticationPrincipal CustomUserDetails principal) {
        User user = users.findById(principal.getId()).orElseThrow();
        Staff staff = staffRepository.findByUser(user).orElse(null);
        if (staff == null) {
            return ResponseEntity.status(404).body(new MessageResponse("You are not on a business team."));
        }
        Map<String, Object> view = view(staff);
        view.put("businessName", staff.getBranch() != null && staff.getBranch().getBusiness() != null
                ? staff.getBranch().getBusiness().getName() : null);
        view.put("upcoming", jdbc.count("SELECT COUNT(*) " + UPCOMING, jdbc.params().addValue("s", staff.getId())));
        return ResponseEntity.ok(view);
    }

    // ------------------------------------------------------------------ photo (owner, or the staff member)

    @PostMapping(value = "/{id}/photo", consumes = "multipart/form-data")
    @PreAuthorize("hasAnyRole('BUSINESS_OWNER', 'BUSINESS_STAFF')")
    public ResponseEntity<?> uploadPhoto(@PathVariable Long id, @RequestParam("file") MultipartFile file,
                                         @AuthenticationPrincipal CustomUserDetails principal) throws IOException {
        Staff staff = editable(id, principal);
        String url;
        try {
            url = images.store(file, "staff-" + staff.getId());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(new MessageResponse(ex.getMessage()));
        }
        String old = staff.getPhotoUrl();
        staffRepository.setPhoto(staff.getId(), url);
        images.delete(old);
        return ResponseEntity.ok(Map.of("photoUrl", url));
    }

    @DeleteMapping("/{id}/photo")
    @PreAuthorize("hasAnyRole('BUSINESS_OWNER', 'BUSINESS_STAFF')")
    public ResponseEntity<?> removePhoto(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails principal) {
        Staff staff = editable(id, principal);
        staffRepository.setPhoto(staff.getId(), null);
        images.delete(staff.getPhotoUrl());
        return ResponseEntity.ok(new MessageResponse("Photo removed."));
    }

    // ------------------------------------------------------------------ app access (owner)

    @PostMapping("/{id}/invite")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> invite(@PathVariable Long id, @RequestBody Map<String, String> body,
                                    @AuthenticationPrincipal CustomUserDetails principal) {
        User owner = users.findById(principal.getId()).orElseThrow();
        Business business = tenancy.requireBusinessForUser(owner);
        Staff staff = owned(id, business);
        Organization org = tenancy.requireOrganizationForUser(owner);
        return ResponseEntity.ok(invites.inviteExisting(org, business, owner, staff, body.get("email")));
    }

    @PostMapping("/invites/{inviteId}/resend")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> resend(@PathVariable Long inviteId, @AuthenticationPrincipal CustomUserDetails principal) {
        User owner = users.findById(principal.getId()).orElseThrow();
        return ResponseEntity.ok(invites.resend(tenancy.requireOrganizationForUser(owner), inviteId));
    }

    /** Pause: no new bookings and no staff login; history kept. Resume undoes it. */
    @PostMapping("/{id}/{action:pause|resume}")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    @Transactional
    public ResponseEntity<?> pause(@PathVariable Long id, @PathVariable String action,
                                   @AuthenticationPrincipal CustomUserDetails principal) {
        User owner = users.findById(principal.getId()).orElseThrow();
        Business business = tenancy.requireBusinessForUser(owner);
        Staff staff = owned(id, business);
        boolean resume = "resume".equals(action);
        boolean planFrozen = jdbc.exists("SELECT count(*) FROM staff WHERE id = :s AND plan_frozen",
                jdbc.params().addValue("s", staff.getId()));
        if (planFrozen) {
            throw new IllegalStateException(staff.getDisplayName()
                    + " is frozen because your plan has fewer staff places. Choose who stays active on the Subscription page, or upgrade.");
        }
        if (resume && !staff.isActive() && !planLimits.hasRoom(business.getOrganization() != null
                ? business.getOrganization().getId() : tenancy.requireOrganizationForUser(owner).getId(), "staff")) {
            throw new IllegalStateException("Your plan's staff places are all in use. Pause someone else or upgrade to resume "
                    + staff.getDisplayName() + ".");
        }
        staff.setActive(resume);
        staffRepository.save(staff);
        if (staff.getUser() != null) {
            setStaffLogin(staff.getUser().getId(), business.getId(), resume);
        }
        return ResponseEntity.ok(new MessageResponse(staff.getDisplayName() + (resume ? " is active again." : " is paused.")));
    }

    // ------------------------------------------------------------------ remove safely (owner)

    @GetMapping("/{id}/upcoming")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> upcoming(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails principal) {
        Business business = tenancy.requireBusinessForUser(users.findById(principal.getId()).orElseThrow());
        Staff staff = owned(id, business);
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT b.id, b.public_code AS "publicCode", b.booking_time AS "bookingTime", b.status
                """ + UPCOMING + " ORDER BY b.booking_time LIMIT 50", jdbc.params().addValue("s", staff.getId()));
        return ResponseEntity.ok(Map.of("count", jdbc.count("SELECT COUNT(*) " + UPCOMING,
                jdbc.params().addValue("s", staff.getId())), "bookings", rows));
    }

    /** Move every upcoming booking to another team member (used before removing someone). */
    @PostMapping("/{id}/reassign")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    @Transactional
    public ResponseEntity<?> reassign(@PathVariable Long id, @RequestBody Map<String, Long> body,
                                      @AuthenticationPrincipal CustomUserDetails principal) {
        Business business = tenancy.requireBusinessForUser(users.findById(principal.getId()).orElseThrow());
        Staff from = owned(id, business);
        Long toId = body.get("toStaffId");
        if (toId == null || toId.equals(from.getId())) {
            throw new IllegalArgumentException("Choose who should take these bookings.");
        }
        Staff to = owned(toId, business);
        if (!to.isActive()) {
            throw new IllegalArgumentException(to.getDisplayName() + " is paused. Choose an active team member.");
        }
        int moved;
        try {
            moved = jdbc.update("UPDATE booking_items SET staff_id = :to WHERE id IN (SELECT bi.id " + UPCOMING + ")",
                    jdbc.params().addValue("s", from.getId()).addValue("to", to.getId()));
        } catch (org.springframework.dao.DataIntegrityViolationException clash) {
            throw new IllegalArgumentException(to.getDisplayName()
                    + " is already booked at one of these times. Choose someone else, or move those bookings one by one.");
        }
        return ResponseEntity.ok(Map.of("moved", moved,
                "message", moved + " booking" + (moved == 1 ? "" : "s") + " moved to " + to.getDisplayName() + "."));
    }

    /** Safe remove: refuses while bookings are still assigned; ends the person's staff login. */
    @DeleteMapping("/{id}/remove")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    @Transactional
    public ResponseEntity<?> remove(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails principal) {
        Business business = tenancy.requireBusinessForUser(users.findById(principal.getId()).orElseThrow());
        Staff staff = owned(id, business);
        long left = jdbc.count("SELECT COUNT(*) " + UPCOMING, jdbc.params().addValue("s", staff.getId()));
        if (left > 0) {
            return ResponseEntity.status(409).body(Map.of("message",
                    staff.getDisplayName() + " still has " + left + " upcoming booking" + (left == 1 ? "" : "s")
                            + ". Move them to someone else first.", "count", left));
        }
        if (staff.getUser() != null) {
            setStaffLogin(staff.getUser().getId(), business.getId(), false);
        }
        jdbc.update("UPDATE staff_invites SET status = 'REVOKED' WHERE staff_id = :s AND status = 'PENDING'",
                jdbc.params().addValue("s", staff.getId()));
        staffRepository.delete(staff);
        return ResponseEntity.ok(new MessageResponse(staff.getDisplayName() + " was removed. Their past bookings are kept."));
    }

    // ------------------------------------------------------------------ helpers

    private void setStaffLogin(Long userId, Long businessId, boolean on) {
        jdbc.update("""
                UPDATE member_roles SET deleted_at = %s
                 WHERE user_id = :u AND business_id = :b
                   AND role_id = (SELECT id FROM roles WHERE code = 'STAFF' AND is_system LIMIT 1)
                   AND %s
                """.formatted(on ? "NULL" : "NOW()", on ? "deleted_at IS NOT NULL" : "deleted_at IS NULL"),
                jdbc.params().addValue("u", userId).addValue("b", businessId));
    }

    private Staff owned(Long id, Business business) {
        Staff staff = staffRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Staff member not found."));
        if (!tenancy.staffBelongsToBusiness(staff, business)) {
            throw new org.springframework.security.access.AccessDeniedException("Not your team member.");
        }
        return staff;
    }

    /** Owner of the business, or the staff member themself. */
    private Staff editable(Long id, CustomUserDetails principal) {
        User user = users.findById(principal.getId()).orElseThrow();
        Staff staff = staffRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Staff member not found."));
        boolean self = staff.getUser() != null && staff.getUser().getId().equals(user.getId());
        if (self) {
            return staff;
        }
        boolean owner = principal.getAuthorities().stream().anyMatch(a -> "ROLE_BUSINESS_OWNER".equals(a.getAuthority()));
        if (!owner || !tenancy.staffBelongsToBusiness(staff, tenancy.requireBusinessForUser(user))) {
            throw new org.springframework.security.access.AccessDeniedException("Not allowed.");
        }
        return staff;
    }

    private static Map<String, Object> view(Staff s) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", s.getId());
        v.put("name", s.getDisplayName());
        v.put("designation", s.getDesignation());
        v.put("specialty", s.getSpecialty());
        v.put("bio", s.getBio());
        v.put("photoUrl", s.getPhotoUrl());
        v.put("active", s.isActive());
        v.put("branchId", s.getBranch() != null ? s.getBranch().getId() : null);
        v.put("branchName", s.getBranch() != null ? s.getBranch().getName() : null);
        return v;
    }
}
