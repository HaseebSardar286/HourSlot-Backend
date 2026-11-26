package com.duemet.catalog.services;

import com.duemet.shared.jdbc.JdbcSupport;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.Organization;
import com.duemet.organization.repository.OrganizationRepository;
import org.springframework.stereotype.Service;

import java.util.Locale;
import com.duemet.organization.services.SystemSettingService;

/**
 * Resolves the operating currency for an organization and stamps it onto services/packages.
 */
@Service
public class CatalogLocaleService {

    private final OrganizationRepository organizationRepository;
    private final SystemSettingService systemSettingService;
    private final JdbcSupport jdbc;

    public CatalogLocaleService(
            OrganizationRepository organizationRepository,
            SystemSettingService systemSettingService,
            JdbcSupport jdbc) {
        this.organizationRepository = organizationRepository;
        this.systemSettingService = systemSettingService;
        this.jdbc = jdbc;
    }

    public String resolveCurrency(Organization organization) {
        Organization loaded = organization;
        if (loaded != null && loaded.getId() != null) {
            loaded = organizationRepository.findById(loaded.getId()).orElse(loaded);
        }
        if (loaded != null && loaded.getDefaultCurrency() != null && !loaded.getDefaultCurrency().isBlank()) {
            return loaded.getDefaultCurrency().trim().toUpperCase(Locale.ROOT);
        }
        return systemSettingService.defaultCurrency();
    }

    public String resolveCurrency(Business business) {
        if (business == null) {
            return systemSettingService.defaultCurrency();
        }
        return resolveCurrency(business.getOrganization());
    }

    /**
     * A business prices everything in its organisation's currency. Whatever a form sends is ignored, so a
     * service or package can never end up in a different currency from the rest of the business.
     */
    public String normalizeCurrency(String currency, Business business) {
        return resolveCurrency(business);
    }

    public void applyCurrencyToCatalog(Long organizationId, String currency) {
        if (organizationId == null || currency == null || currency.isBlank()) {
            return;
        }
        String code = currency.trim().toUpperCase(Locale.ROOT);
        jdbc.update("""
                UPDATE services SET currency = :currency, updated_at = NOW()
                WHERE deleted_at IS NULL
                  AND business_id IN (SELECT id FROM businesses WHERE organization_id = :orgId AND deleted_at IS NULL)
                """, jdbc.params().addValue("currency", code).addValue("orgId", organizationId));
        jdbc.update("""
                UPDATE service_packages SET currency = :currency, updated_at = NOW()
                WHERE deleted_at IS NULL
                  AND business_id IN (SELECT id FROM businesses WHERE organization_id = :orgId AND deleted_at IS NULL)
                """, jdbc.params().addValue("currency", code).addValue("orgId", organizationId));
    }

    public void applyTimezoneToBusinesses(Long organizationId, String timezone, String countryCode) {
        if (organizationId == null) {
            return;
        }
        String locale = countryCode == null || countryCode.isBlank()
                ? null
                : "en-" + countryCode.trim().toUpperCase(Locale.ROOT);
        jdbc.update("""
                UPDATE businesses SET timezone = COALESCE(:timezone, timezone),
                    locale = COALESCE(:locale, locale), updated_at = NOW()
                WHERE organization_id = :orgId AND deleted_at IS NULL
                """, jdbc.params()
                .addValue("timezone", blankToNull(timezone))
                .addValue("locale", locale)
                .addValue("orgId", organizationId));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
