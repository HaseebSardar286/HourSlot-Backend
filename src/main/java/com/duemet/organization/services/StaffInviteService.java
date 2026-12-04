package com.duemet.organization.services;

import com.duemet.organization.model.Branch;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.Organization;
import com.duemet.organization.model.OrganizationMember;
import com.duemet.organization.model.Staff;
import com.duemet.organization.model.StaffInvite;
import com.duemet.identity.model.User;
import com.duemet.identity.model.UserRole;
import com.duemet.organization.repository.BranchRepository;
import com.duemet.organization.repository.OrganizationMemberRepository;
import com.duemet.organization.repository.StaffInviteRepository;
import com.duemet.organization.repository.StaffRepository;
import com.duemet.identity.repository.UserRepository;
import com.duemet.shared.util.TokenHashes;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import com.duemet.notification.services.MailService;

@Service
public class StaffInviteService {

    private final StaffInviteRepository staffInviteRepository;
    private final BranchRepository branchRepository;
    private final StaffRepository staffRepository;
    private final UserRepository userRepository;
    private final OrganizationMemberRepository organizationMemberRepository;
    private final RbacService rbacService;
    private final EntitlementService entitlementService;
    private final PasswordEncoder passwordEncoder;
    private final MailService mailService;

    @org.springframework.beans.factory.annotation.Value("${app.frontend-base-url:http://localhost:3000}")
    private String frontendBaseUrl;

    public StaffInviteService(
            StaffInviteRepository staffInviteRepository,
            BranchRepository branchRepository,
            StaffRepository staffRepository,
            UserRepository userRepository,
            OrganizationMemberRepository organizationMemberRepository,
            RbacService rbacService,
            EntitlementService entitlementService,
            PasswordEncoder passwordEncoder,
            MailService mailService) {
        this.staffInviteRepository = staffInviteRepository;
        this.branchRepository = branchRepository;
        this.staffRepository = staffRepository;
        this.userRepository = userRepository;
        this.organizationMemberRepository = organizationMemberRepository;
        this.rbacService = rbacService;
        this.entitlementService = entitlementService;
        this.passwordEncoder = passwordEncoder;
        this.mailService = mailService;
    }

    @Transactional(readOnly = true)
    public List<StaffInvite> list(Organization organization) {
        return staffInviteRepository.findByOrganizationOrderByCreatedAtDesc(organization);
    }

    @Transactional
    public Map<String, Object> invite(
            Organization organization,
            Business business,
            User inviter,
            Long branchId,
            String email,
            String displayName,
            String designation) {
        if (email == null || email.isBlank()) {
            throw new IllegalArgumentException("Email is required.");
        }
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("Staff name is required.");
        }
        Branch branch = branchRepository.findById(branchId)
                .orElseThrow(() -> new IllegalArgumentException("Branch not found."));
        if (branch.getBusiness() == null || !business.getId().equals(branch.getBusiness().getId())) {
            throw new IllegalArgumentException("Branch does not belong to this business.");
        }

        entitlementService.requireHeadroom(
                organization,
                EntitlementService.MAX_STAFF,
                entitlementService.countStaff(organization),
                "staff members");

        String rawToken = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        StaffInvite invite = staffInviteRepository.save(StaffInvite.builder()
                .organization(organization)
                .business(business)
                .branch(branch)
                .email(email.trim().toLowerCase(Locale.ROOT))
                .displayName(displayName.trim())
                .designation(designation)
                .tokenHash(TokenHashes.sha256(rawToken))
                .status(StaffInvite.PENDING)
                .invitedBy(inviter)
                .expiresAt(LocalDateTime.now().plusDays(7))
                .build());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("invite", toView(invite));
        payload.put("inviteToken", rawToken);
        payload.put("acceptPath", "/auth/accept-invite?token=" + rawToken);

        String acceptUrl = frontendBaseUrl + "/auth/accept-invite?token=" + rawToken;
        mailService.sendStaffInviteEmail(
                invite.getEmail(),
                invite.getDisplayName(),
                business.getName(),
                branch.getName(),
                acceptUrl);

        return payload;
    }

    /** Invite a staff member the owner already added, so their login links to that record (no duplicate). */
    @Transactional
    public Map<String, Object> inviteExisting(Organization organization, Business business, User inviter, Staff staff, String email) {
        if (email == null || email.isBlank() || !email.contains("@")) {
            throw new IllegalArgumentException("Enter the staff member's email address.");
        }
        if (staff.getUser() != null) {
            throw new IllegalStateException(staff.getDisplayName() + " already has a login.");
        }
        staffInviteRepository.findPendingForStaff(staff.getId()).ifPresent(old -> {
            old.setStatus(StaffInvite.REVOKED);
            staffInviteRepository.save(old);
        });
        String rawToken = newToken();
        StaffInvite invite = staffInviteRepository.save(StaffInvite.builder()
                .organization(organization)
                .business(business)
                .branch(staff.getBranch())
                .staffId(staff.getId())
                .email(email.trim().toLowerCase(Locale.ROOT))
                .displayName(staff.getDisplayName())
                .designation(staff.getDesignation())
                .tokenHash(TokenHashes.sha256(rawToken))
                .status(StaffInvite.PENDING)
                .invitedBy(inviter)
                .expiresAt(LocalDateTime.now().plusDays(7))
                .build());
        return sendAndView(invite, business, rawToken);
    }

    /** New link (old one stops working), 7 more days, email sent again. */
    @Transactional
    public Map<String, Object> resend(Organization organization, Long inviteId) {
        StaffInvite invite = staffInviteRepository.findByIdAndOrganization(inviteId, organization)
                .orElseThrow(() -> new IllegalArgumentException("Invite not found."));
        if (StaffInvite.ACCEPTED.equals(invite.getStatus())) {
            throw new IllegalStateException("This invite was already accepted.");
        }
        String rawToken = newToken();
        invite.setTokenHash(TokenHashes.sha256(rawToken));
        invite.setStatus(StaffInvite.PENDING);
        invite.setExpiresAt(LocalDateTime.now().plusDays(7));
        staffInviteRepository.save(invite);
        return sendAndView(invite, invite.getBusiness(), rawToken);
    }

    private static String newToken() {
        return UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
    }

    private Map<String, Object> sendAndView(StaffInvite invite, Business business, String rawToken) {
        String acceptUrl = frontendBaseUrl + "/auth/accept-invite?token=" + rawToken;
        String[] names = staffInviteRepository.names(invite.getId());
        mailService.sendStaffInviteEmail(invite.getEmail(), invite.getDisplayName(),
                names[0] != null ? names[0] : business.getName(), names[1] != null ? names[1] : "", acceptUrl);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("invite", toView(invite));
        payload.put("inviteToken", rawToken);
        payload.put("acceptPath", "/auth/accept-invite?token=" + rawToken);
        payload.put("acceptUrl", acceptUrl);
        return payload;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> preview(String rawToken) {
        StaffInvite invite = requirePending(rawToken);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("email", invite.getEmail());
        view.put("displayName", invite.getDisplayName());
        view.put("designation", invite.getDesignation());
        String[] names = staffInviteRepository.names(invite.getId());
        view.put("businessName", names[0]);
        view.put("branchName", names[1]);
        view.put("expiresAt", invite.getExpiresAt());
        view.put("existingAccount", userRepository.findByEmail(invite.getEmail()).isPresent());
        return view;
    }

    @Transactional
    public Staff accept(String rawToken, String firstName, String lastName, String password, String phoneNumber) {
        StaffInvite invite = requirePending(rawToken);
        if (password == null || password.length() < 6) {
            throw new IllegalArgumentException("Password must be at least 6 characters.");
        }

        Staff linked = invite.getStaffId() == null ? null : staffRepository.findById(invite.getStaffId())
                .orElseThrow(() -> new IllegalStateException("This staff member was removed. Ask the business for a new invite."));
        if (linked != null && linked.getUser() != null) {
            throw new IllegalStateException("This staff member already has a login.");
        }
        if (linked == null) {
            entitlementService.requireHeadroom(
                    invite.getOrganization(),
                    EntitlementService.MAX_STAFF,
                    entitlementService.countStaff(invite.getOrganization()),
                    "staff members");
        }

        User user = userRepository.findByEmail(invite.getEmail()).orElse(null);
        if (user != null && staffRepository.findByUser(user).isPresent()) {
            throw new IllegalStateException("This account is already a staff member at a business. Use a different email.");
        }
        if (user == null) {
            user = User.builder()
                    .email(invite.getEmail())
                    .passwordHash(passwordEncoder.encode(password))
                    .firstName(firstName != null && !firstName.isBlank() ? firstName.trim() : invite.getDisplayName())
                    .lastName(lastName != null ? lastName.trim() : "")
                    .phoneNumber(phoneNumber)
                    .status("ACTIVE")
                    .build();
            user.setRole(UserRole.BUSINESS_STAFF);
            user = userRepository.save(user);
        } else {
            if (user.getPasswordHash() == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
                throw new IllegalArgumentException("This email already has a Duemet account. Enter that account's password to join.");
            }
            if (firstName != null && !firstName.isBlank()) {
                user.setFirstName(firstName.trim());
            }
            if (lastName != null && !lastName.isBlank()) {
                user.setLastName(lastName.trim());
            }
            if (phoneNumber != null && !phoneNumber.isBlank()) {
                user.setPhoneNumber(phoneNumber.trim());
            }
            user.setActive(true);
            user = userRepository.save(user);
        }

        OrganizationMember member = organizationMemberRepository
                .findFirstByUserAndStatus(user, "ACTIVE")
                .orElse(null);
        if (member == null || !member.getOrganization().getId().equals(invite.getOrganization().getId())) {
            organizationMemberRepository.save(OrganizationMember.builder()
                    .organization(invite.getOrganization())
                    .user(user)
                    .status("ACTIVE")
                    .invitedBy(invite.getInvitedBy())
                    .joinedAt(LocalDateTime.now())
                    .build());
        }
        rbacService.grantSystemRole(
                user,
                "STAFF",
                invite.getOrganization(),
                invite.getBusiness(),
                invite.getBranch(),
                null);

        Staff staff;
        if (linked != null) {
            linked.setUser(user);
            staff = staffRepository.save(linked);
        } else {
            staff = staffRepository.save(Staff.builder()
                    .branch(invite.getBranch())
                    .user(user)
                    .displayName(invite.getDisplayName())
                    .designation(invite.getDesignation())
                    .active(true)
                    .build());
        }

        invite.setStatus(StaffInvite.ACCEPTED);
        invite.setAcceptedAt(LocalDateTime.now());
        staffInviteRepository.save(invite);
        return staff;
    }

    @Transactional
    public void revoke(Organization organization, Long inviteId) {
        StaffInvite invite = staffInviteRepository.findByIdAndOrganization(inviteId, organization)
                .orElseThrow(() -> new IllegalArgumentException("Invite not found."));
        if (StaffInvite.PENDING.equals(invite.getStatus())) {
            invite.setStatus(StaffInvite.REVOKED);
            staffInviteRepository.save(invite);
        }
    }

    public Map<String, Object> toView(StaffInvite invite) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", invite.getId());
        view.put("email", invite.getEmail());
        view.put("displayName", invite.getDisplayName());
        view.put("designation", invite.getDesignation());
        view.put("status", invite.getStatus());
        view.put("expiresAt", invite.getExpiresAt());
        view.put("createdAt", invite.getCreatedAt());
        view.put("staffId", invite.getStaffId());
        view.put("branchId", invite.getBranch() != null ? invite.getBranch().getId() : null);
        view.put("branchName", invite.getId() != null ? staffInviteRepository.names(invite.getId())[1] : null);
        return view;
    }

    private StaffInvite requirePending(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("Invite token is required.");
        }
        StaffInvite invite = staffInviteRepository.findByTokenHash(TokenHashes.sha256(rawToken))
                .orElseThrow(() -> new IllegalArgumentException("Invite is invalid."));
        if (!StaffInvite.PENDING.equals(invite.getStatus())) {
            throw new IllegalStateException("Invite is no longer pending.");
        }
        if (invite.getExpiresAt() != null && invite.getExpiresAt().isBefore(LocalDateTime.now())) {
            invite.setStatus(StaffInvite.EXPIRED);
            staffInviteRepository.save(invite);
            throw new IllegalStateException("Invite has expired.");
        }
        return invite;
    }
}
