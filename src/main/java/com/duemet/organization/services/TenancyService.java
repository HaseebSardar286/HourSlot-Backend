package com.duemet.organization.services;

import com.duemet.booking.model.Booking;
import com.duemet.organization.model.Branch;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.MemberRole;
import com.duemet.organization.model.Organization;
import com.duemet.organization.model.OrganizationMember;
import com.duemet.organization.model.Staff;
import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.organization.repository.BranchRepository;
import com.duemet.organization.repository.BusinessRepository;
import com.duemet.organization.repository.MemberRoleRepository;
import com.duemet.organization.repository.OrganizationMemberRepository;
import com.duemet.organization.repository.OrganizationRepository;
import com.duemet.organization.repository.StaffRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
public class TenancyService {

    private final OrganizationRepository organizationRepository;
    private final OrganizationMemberRepository organizationMemberRepository;
    private final BusinessRepository businessRepository;
    private final BranchRepository branchRepository;
    private final StaffRepository staffRepository;
    private final MemberRoleRepository memberRoleRepository;
    private final UserRepository userRepository;
    private final RbacService rbacService;
    private final EntitlementService entitlementService;
    private final SystemSettingService systemSettingService;

    public TenancyService(
            OrganizationRepository organizationRepository,
            OrganizationMemberRepository organizationMemberRepository,
            BusinessRepository businessRepository,
            BranchRepository branchRepository,
            StaffRepository staffRepository,
            MemberRoleRepository memberRoleRepository,
            UserRepository userRepository,
            RbacService rbacService,
            EntitlementService entitlementService,
            SystemSettingService systemSettingService) {
        this.organizationRepository = organizationRepository;
        this.organizationMemberRepository = organizationMemberRepository;
        this.businessRepository = businessRepository;
        this.branchRepository = branchRepository;
        this.staffRepository = staffRepository;
        this.memberRoleRepository = memberRoleRepository;
        this.userRepository = userRepository;
        this.rbacService = rbacService;
        this.entitlementService = entitlementService;
        this.systemSettingService = systemSettingService;
    }

    @Transactional
    public Organization provisionOrganization(User owner, String name) {
        return provisionOrganization(owner, name, null, null, null, null, null);
    }

    @Transactional
    public Organization provisionOrganization(
            User owner,
            String name,
            String currency,
            String countryCode,
            String region,
            String city,
            String timezone) {
        // Regional defaults and operating countries (Admin → Settings → Regional defaults).
        if (blankToNull(countryCode) == null) {
            countryCode = systemSettingService.text("region.defaultCountry");
        }
        systemSettingService.requireOperatingCountry(countryCode);
        if (blankToNull(timezone) == null) {
            timezone = systemSettingService.text("region.defaultTimezone");
        }
        String slug = uniqueOrgSlug(name, owner.getId());
        String resolvedCurrency = currency == null || currency.isBlank()
                ? systemSettingService.defaultCurrency()
                : currency.trim().toUpperCase(Locale.ROOT);
        Organization organization = Organization.builder()
                .name(name == null || name.isBlank() ? (owner.getFirstName() + "'s Organization") : name + " Org")
                .slug(slug)
                .billingEmail(owner.getEmail())
                .status("ACTIVE")
                .defaultCurrency(resolvedCurrency)
                .countryCode(blankToNull(countryCode) == null ? null : countryCode.trim().toUpperCase(Locale.ROOT))
                .region(blankToNull(region))
                .city(blankToNull(city))
                .timezone(blankToNull(timezone))
                .build();
        organization = organizationRepository.save(organization);

        OrganizationMember member = OrganizationMember.builder()
                .organization(organization)
                .user(owner)
                .status("ACTIVE")
                .build();
        organizationMemberRepository.save(member);
        rbacService.grantSystemRole(owner, "ORG_OWNER", organization, null, null, null);
        entitlementService.ensureStarter(organization);
        return organization;
    }

    @Transactional
    public Business provisionIndividualProvider(
            User owner,
            String displayName,
            String countryCode,
            String region,
            String city,
            String timezone,
            String currency) {
        assertCanCreateIndividualListing(owner);

        Optional<Business> existing = findBusinessForUser(owner);
        if (existing.isPresent()) {
            if ("INDIVIDUAL".equalsIgnoreCase(existing.get().getListingMode())
                    && !isIndividualDisabled(existing.get())) {
                return existing.get();
            }
            if ("INDIVIDUAL".equalsIgnoreCase(existing.get().getListingMode())
                    && isIndividualDisabled(existing.get())) {
                throw new IllegalStateException(
                        "This individual listing is disabled because the account joined an organization.");
            }
            throw new IllegalStateException(
                    "This account already owns a business listing and cannot create an individual provider listing.");
        }

        String resolvedName = blankToNull(displayName);
        if (resolvedName == null) {
            resolvedName = ((owner.getFirstName() == null ? "" : owner.getFirstName()) + " "
                    + (owner.getLastName() == null ? "" : owner.getLastName())).trim();
        }
        if (resolvedName.isBlank()) {
            resolvedName = "Individual Provider";
        }

        Organization organization = provisionOrganization(
                owner, resolvedName, currency, countryCode, region, city, timezone);
        organization.setListingMode("INDIVIDUAL");
        organizationRepository.save(organization);

        Business business = Business.builder()
                .organization(organization)
                .name(resolvedName)
                .slug(uniqueBusinessSlug(resolvedName, owner.getId()))
                .listingMode("INDIVIDUAL")
                .providerType("INDIVIDUAL")
                .serviceMode("CUSTOMER_LOCATION")
                .status(com.duemet.organization.model.BusinessStatus.PENDING)
                .publishStatus("DRAFT")
                .onboardingState("STARTED")
                .timezone(blankToNull(timezone))
                .phone(owner.getPhoneNumber())
                .build();
        business = businessRepository.save(business);

        Branch branch = Branch.builder()
                .business(business)
                .name("Service area")
                .address(blankToNull(city) == null ? "Service area" : city.trim())
                .latitude(0.0)
                .longitude(0.0)
                .countryCode(blankToNull(countryCode) == null ? null : countryCode.trim().toUpperCase(Locale.ROOT))
                .region(blankToNull(region))
                .city(blankToNull(city))
                .timezone(blankToNull(timezone))
                .implicit(true)
                .build();
        branch = branchRepository.save(branch);

        staffRepository.save(Staff.builder()
                .branch(branch)
                .user(owner)
                .displayName(resolvedName)
                .designation("Provider")
                .implicit(true)
                .build());

        if (!"INDIVIDUAL".equalsIgnoreCase(owner.getProviderIntent())) {
            owner.setProviderIntent("INDIVIDUAL");
            userRepository.save(owner);
        }
        return business;
    }

    @Transactional(readOnly = true)
    public void assertCanCreateIndividualListing(User user) {
        systemSettingService.requireSignupOpen("INDIVIDUAL", false);
        Optional<Business> existing = findBusinessForUser(user);
        if (existing.isPresent()) {
            Business business = existing.get();
            if ("INDIVIDUAL".equalsIgnoreCase(business.getListingMode())) {
                if (isIndividualDisabled(business)) {
                    throw new IllegalStateException(
                            "Individual listing is disabled while attached to an organization.");
                }
                return;
            }
            throw new IllegalStateException(
                    "Organization staff and business owners cannot create an individual provider listing.");
        }
        // Staff of a non-individual business resolved via staff table
        Optional<Staff> staff = staffRepository.findByUser(user);
        if (staff.isPresent()) {
            Business business = staff.get().getBranch() == null ? null : staff.get().getBranch().getBusiness();
            if (business != null && !"INDIVIDUAL".equalsIgnoreCase(business.getListingMode())) {
                throw new IllegalStateException(
                        "Organization staff cannot create an individual provider listing.");
            }
        }
    }

    @Transactional(readOnly = true)
    public void assertCanCreateBusinessListing(User user) {
        systemSettingService.requireSignupOpen("BUSINESS", false);
        Optional<Business> existing = findBusinessForUser(user);
        if (existing.isPresent()) {
            Business business = existing.get();
            if ("INDIVIDUAL".equalsIgnoreCase(business.getListingMode()) && !isIndividualDisabled(business)) {
                throw new IllegalStateException(
                        "An active individual listing must be disabled before registering a business.");
            }
            if (!"INDIVIDUAL".equalsIgnoreCase(business.getListingMode())) {
                throw new IllegalStateException("You have already registered a business.");
            }
        }
    }

    public static boolean isIndividual(Business business) {
        return business != null && "INDIVIDUAL".equalsIgnoreCase(business.getListingMode());
    }

    public static boolean isIndividualDisabled(Business business) {
        return business != null
                && business.getIndividualDisabledReason() != null
                && !business.getIndividualDisabledReason().isBlank();
    }

    public void rejectBusinessOnlyForIndividual(Business business) {
        if (isIndividual(business)) {
            throw new IllegalStateException(
                    "Individual providers must use the solo workspace (/api/provider). Business APIs are not available.");
        }
    }

    /** Solo listing only — rejects missing or non-individual businesses. */
    @Transactional(readOnly = true)
    public Business requireIndividualProvider(User user) {
        Business business = requireBusinessForUser(user);
        if (!isIndividual(business)) {
            throw new IllegalStateException(
                    "This endpoint is only available for individual provider listings.");
        }
        if (isIndividualDisabled(business)) {
            throw new IllegalStateException(
                    "This individual listing is disabled while attached to an organization.");
        }
        return business;
    }

    @Transactional(readOnly = true)
    public Optional<Business> findIndividualProvider(User user) {
        return findBusinessForUser(user).filter(TenancyService::isIndividual);
    }

    @Transactional(readOnly = true)
    public Optional<Organization> findOrganizationForUser(User user) {
        List<OrganizationMember> members = organizationMemberRepository.findActiveWithOrgByUserId(user.getId());
        if (!members.isEmpty()) {
            return Optional.of(members.get(0).getOrganization());
        }
        return findBusinessForUser(user).map(Business::getOrganization);
    }

    @Transactional(readOnly = true)
    public Organization requireOrganizationForUser(User user) {
        return findOrganizationForUser(user)
                .orElseThrow(() -> new RuntimeException("Organization not found."));
    }

    @Transactional(readOnly = true)
    public Optional<Business> findBusinessForUser(User user) {
        Optional<Business> owned = businessRepository.findFirstByMemberUserId(user.getId());
        if (owned.isPresent()) {
            return owned;
        }
        return staffRepository.findByUser(user)
                .map(staff -> staff.getBranch() == null ? null : staff.getBranch().getBusiness());
    }

    @Transactional(readOnly = true)
    public Business requireBusinessForUser(User user) {
        return findBusinessForUser(user)
                .orElseThrow(() -> new RuntimeException("Business not found for owner."));
    }

    @Transactional(readOnly = true)
    public void attachOwner(Business business) {
        if (business == null) {
            return;
        }
        findOwner(business).ifPresent(business::setOwner);
    }

    @Transactional(readOnly = true)
    public void attachOwners(java.util.Collection<Business> businesses) {
        if (businesses == null || businesses.isEmpty()) {
            return;
        }
        businesses.forEach(this::attachOwner);
    }

    @Transactional(readOnly = true)
    public boolean branchBelongsToBusiness(Branch branch, Business business) {
        Long expectedId = business == null ? null : business.getId();
        Long actualId = businessIdOf(branch);
        return expectedId != null && expectedId.equals(actualId);
    }

    @Transactional(readOnly = true)
    public boolean staffBelongsToBusiness(Staff staff, Business business) {
        if (staff == null) {
            return false;
        }
        if (staff.getBranch() != null && businessIdOf(staff.getBranch()) != null) {
            return branchBelongsToBusiness(staff.getBranch(), business);
        }
        if (staff.getId() == null) {
            return false;
        }
        return staffRepository.findById(staff.getId())
                .map(loaded -> branchBelongsToBusiness(loaded.getBranch(), business))
                .orElse(false);
    }

    @Transactional(readOnly = true)
    public boolean bookingBelongsToBusiness(Booking booking, Business business) {
        Long expectedId = business == null ? null : business.getId();
        Long actualId = businessIdOf(booking);
        return expectedId != null && expectedId.equals(actualId);
    }

    @Transactional(readOnly = true)
    public Long businessIdOf(Booking booking) {
        if (booking == null) {
            return null;
        }
        if (booking.getBusiness() != null && booking.getBusiness().getId() != null) {
            return booking.getBusiness().getId();
        }
        return businessIdOf(booking.getBranch());
    }

    @Transactional(readOnly = true)
    public Long businessIdOf(Branch branch) {
        if (branch == null) {
            return null;
        }
        if (branch.getBusiness() != null && branch.getBusiness().getId() != null) {
            return branch.getBusiness().getId();
        }
        if (branch.getId() == null) {
            return null;
        }
        return branchRepository.findById(branch.getId())
                .map(loaded -> loaded.getBusiness() == null ? null : loaded.getBusiness().getId())
                .orElse(null);
    }

    @Transactional(readOnly = true)
    public Optional<User> findOwner(Business business) {
        if (business == null || business.getOrganization() == null) {
            return Optional.empty();
        }
        List<OrganizationMember> members = organizationMemberRepository
                .findByOrganizationAndStatus(business.getOrganization(), "ACTIVE");
        if (members.isEmpty()) {
            return Optional.empty();
        }
        List<MemberRole> roles = memberRoleRepository.findActiveByUserIdIn(
                members.stream().map(om -> om.getUser().getId()).toList()
        );
        return roles.stream()
                .filter(mr -> "ORG_OWNER".equals(mr.getRole().getCode()))
                .map(MemberRole::getUser)
                .findFirst();
    }

    private String uniqueOrgSlug(String name, Long userId) {
        String base = slugify(name);
        if (base.isBlank()) {
            base = "org";
        }
        String slug = base + "-" + userId;
        if (!organizationRepository.existsBySlug(slug)) {
            return slug;
        }
        return slug + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    private String uniqueBusinessSlug(String name, Long userId) {
        String base = slugify(name);
        if (base.isBlank()) {
            base = "provider";
        }
        if (!businessRepository.existsBySlug(base)) {
            return base;
        }
        String candidate = base + "-" + userId;
        if (!businessRepository.existsBySlug(candidate)) {
            return candidate;
        }
        return candidate + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    private String slugify(String text) {
        if (text == null) {
            return "";
        }
        return text.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\s-]", "")
                .replaceAll("\\s+", "-")
                .replaceAll("-+", "-")
                .trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
