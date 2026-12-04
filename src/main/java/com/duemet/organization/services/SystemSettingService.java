package com.duemet.organization.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.duemet.organization.model.SystemSetting;
import com.duemet.identity.model.User;
import com.duemet.organization.repository.SystemSettingRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class SystemSettingService {

    private final SystemSettingRepository systemSettingRepository;
    private final ObjectMapper objectMapper;

    // ------------------------------------------------------------------ platform settings catalogue
    /**
     * Every platform setting the super admin edits in Admin → Settings: key, group, type, default, and whether the
     * public site may read it (GET /api/public/platform). Keys already used before this catalogue keep their names.
     */
    public record Def(String key, String group, String type, Object fallback, String label, String help,
                      boolean isPublic, Integer min, Integer max) {}

    public static final List<Def> DEFS = List.of(
            // Brand & contact
            new Def("brand.name", "brand", "STRING", "Duemet", "Platform name", "Shown on public pages, the Help Centre and emails.", true, null, 60),
            new Def("brand.tagline", "brand", "STRING", "", "Tagline", "A short line under the name, e.g. \"Book local services in minutes\".", true, null, 120),
            new Def("brand.supportEmail", "brand", "EMAIL", "", "Support email", "Where customers and businesses can write to you.", true, null, 120),
            new Def("brand.supportPhone", "brand", "STRING", "", "Support phone", "Shown on the Help Centre and the site footer.", true, null, 40),
            new Def("brand.whatsapp", "brand", "STRING", "", "WhatsApp number", "With country code, e.g. +923001234567. Shows a WhatsApp button.", true, null, 40),
            new Def("brand.address", "brand", "TEXT", "", "Office address", "Optional, shown in the footer.", true, null, 300),
            new Def("brand.facebook", "brand", "URL", "", "Facebook page", null, true, null, 300),
            new Def("brand.instagram", "brand", "URL", "", "Instagram", null, true, null, 300),
            new Def("brand.x", "brand", "URL", "", "X (Twitter)", null, true, null, 300),
            new Def("brand.linkedin", "brand", "URL", "", "LinkedIn", null, true, null, 300),
            new Def("brand.youtube", "brand", "URL", "", "YouTube", null, true, null, 300),
            new Def("brand.termsUrl", "brand", "URL", "", "Terms of service link", "Leave empty to use the built-in page.", true, null, 300),
            new Def("brand.privacyUrl", "brand", "URL", "", "Privacy policy link", "Leave empty to use the built-in page.", true, null, 300),
            new Def("brand.seoTitle", "brand", "STRING", "", "Search engine title", "The title Google shows for the home page.", true, null, 70),
            new Def("brand.seoDescription", "brand", "TEXT", "", "Search engine description", "One or two sentences Google shows under the title.", true, null, 170),
            // Sign-ups & access
            new Def("registration_open", "access", "BOOL", true, "Allow new sign-ups", "Master switch. Off: nobody new can create an account.", true, null, null),
            new Def("signup.customers", "access", "BOOL", true, "Customers can sign up", null, true, null, null),
            new Def("signup.businesses", "access", "BOOL", true, "Businesses can sign up", null, true, null, null),
            new Def("signup.providers", "access", "BOOL", true, "Solo providers can sign up", null, true, null, null),
            new Def("maintenance.enabled", "access", "BOOL", false, "Maintenance mode", "Shows a banner on every page.", true, null, null),
            new Def("maintenance.message", "access", "TEXT", "We're making improvements. Some things may be slow for a short while.", "Maintenance message", null, true, null, 300),
            new Def("maintenance.pauseBookings", "access", "BOOL", false, "Pause new online bookings during maintenance", "Customers can't book while maintenance mode is on. Businesses can still add bookings.", true, null, null),
            // Booking rules
            new Def("booking.maxAdvanceDays", "booking", "INT", 90, "Furthest ahead customers can book (days)", "Stops bookings too far in the future.", false, 1, 730),
            new Def("booking.defaultFreeCancelHours", "booking", "INT", 0, "Default free-cancellation window (hours)", "Used for businesses that haven't set their own cancellation policy. 0 = cancel any time.", false, 0, 336),
            new Def("booking.reminderHours", "booking", "INT", 24, "Send the customer a reminder (hours before)", "A second reminder always goes about 2 hours before.", false, 3, 72),
            new Def("booking.pendingReminderHours", "booking", "INT", 24, "Remind businesses about unconfirmed requests (hours before)", null, false, 1, 72),
            new Def("booking.defaultPayWindowMinutes", "booking", "INT", 60, "Default time to pay before the visit (minutes)", "For businesses that ask customers to pay when booking and haven't chosen their own.", false, 15, 1440),
            // Regional defaults
            new Def("region.operatingCountries", "region", "LIST", "", "Countries Duemet operates in", "Businesses can only sign up in these countries. Empty = everywhere.", true, null, 2000),
            new Def("region.defaultCountry", "region", "STRING", "PK", "Default country", "Pre-selected for new businesses and in searches.", true, null, 2),
            new Def("region.defaultTimezone", "region", "STRING", "Asia/Karachi", "Default timezone", "For new businesses.", true, null, 60),
            new Def("default_currency", "region", "STRING", "PKR", "Default currency", "For new businesses.", true, null, 3),
            new Def("supported_currencies", "region", "LIST", "USD,PKR,AED,EUR,GBP", "Currencies businesses can choose", null, true, null, 400),
            new Def("region.defaultLanguage", "region", "STRING", "en", "Default help language", "en = English, ur = Urdu. People can still switch.", true, null, 5)
    );

    public static final Map<String, Def> BY_KEY = new LinkedHashMap<>();
    static {
        DEFS.forEach(d -> BY_KEY.put(d.key(), d));
    }

    private final Map<String, Object> cache = new ConcurrentHashMap<>();
    private volatile long cacheAt;

    /** Current value of a setting (cached 30 s; saving clears it). */
    public Object value(String key) {
        if (System.currentTimeMillis() - cacheAt > 30_000) {
            cache.clear();
            cacheAt = System.currentTimeMillis();
        }
        Def d = BY_KEY.get(key);
        if (d == null) {
            throw new IllegalArgumentException("Unknown setting " + key);
        }
        return cache.computeIfAbsent(key, k -> switch (d.type()) {
            case "BOOL" -> readBoolean(k, (Boolean) d.fallback());
            case "INT" -> {
                String raw = readString(k, String.valueOf(d.fallback()));
                try {
                    yield Integer.parseInt(raw.trim());
                } catch (RuntimeException e) {
                    yield d.fallback();
                }
            }
            default -> readString(k, String.valueOf(d.fallback()));
        });
    }

    public boolean bool(String key) {
        return Boolean.TRUE.equals(value(key));
    }

    public int integer(String key) {
        Object v = value(key);
        return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v));
    }

    public String text(String key) {
        Object v = value(key);
        return v == null ? "" : String.valueOf(v);
    }

    /** Operating countries (ISO codes, upper case); empty = everywhere. */
    public List<String> operatingCountries() {
        List<String> out = new ArrayList<>();
        for (String c : text("region.operatingCountries").split(",")) {
            if (!c.isBlank()) out.add(c.trim().toUpperCase(Locale.ROOT));
        }
        return out;
    }

    /**
     * Sign-up switches (Admin → Settings → Sign-ups & access). accountType: CUSTOMER, BUSINESS or INDIVIDUAL.
     * {@code newAccount} also applies the master switch (an existing customer opening a listing is not a new account).
     */
    public void requireSignupOpen(String accountType, boolean newAccount) {
        if (newAccount && !bool("registration_open")) {
            throw new IllegalStateException("New sign-ups are paused right now. Please try again later.");
        }
        String key = switch (accountType == null ? "CUSTOMER" : accountType.toUpperCase(Locale.ROOT)) {
            case "BUSINESS" -> "signup.businesses";
            case "INDIVIDUAL" -> "signup.providers";
            default -> "signup.customers";
        };
        if (!bool(key)) {
            throw new IllegalStateException(switch (key) {
                case "signup.businesses" -> "New business sign-ups are paused right now. Please try again later.";
                case "signup.providers" -> "New solo provider sign-ups are paused right now. Please try again later.";
                default -> "New customer sign-ups are paused right now. Please try again later.";
            });
        }
    }

    /** Businesses may only be set up in the operating countries (empty list = everywhere). */
    public void requireOperatingCountry(String countryCode) {
        List<String> allowed = operatingCountries();
        if (allowed.isEmpty() || countryCode == null || countryCode.isBlank()) {
            return;
        }
        if (!allowed.contains(countryCode.trim().toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Duemet isn't available in that country yet. We currently operate in: "
                    + String.join(", ", allowed) + ".");
        }
    }

    /** Admin view: every setting with its definition and current value, in display order. */
    public List<Map<String, Object>> catalogue() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Def d : DEFS) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", d.key());
            row.put("group", d.group());
            row.put("type", d.type());
            row.put("label", d.label());
            row.put("help", d.help());
            row.put("min", d.min());
            row.put("max", d.max());
            row.put("value", value(d.key()));
            row.put("defaultValue", d.fallback());
            out.add(row);
        }
        return out;
    }

    /** What the public site may read (brand, sign-up switches, maintenance, regional defaults). */
    public Map<String, Object> publicValues() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Def d : DEFS) {
            if (d.isPublic()) out.put(d.key(), value(d.key()));
        }
        return out;
    }

    /** Saves any number of settings ({key: value}); each is checked against its definition. */
    @Transactional
    public List<Map<String, Object>> saveAll(Map<String, Object> values, User actor) {
        for (Map.Entry<String, Object> e : values.entrySet()) {
            Def d = BY_KEY.get(e.getKey());
            if (d == null) {
                continue; // ignore fields the admin page doesn't manage (e.g. legacy ones)
            }
            write(d.key(), clean(d, e.getValue()), actor);
        }
        cache.clear();
        return catalogue();
    }

    private static Object clean(Def d, Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).trim();
        switch (d.type()) {
            case "BOOL":
                return raw instanceof Boolean b ? b : Boolean.parseBoolean(s);
            case "INT": {
                int n;
                try {
                    n = new java.math.BigDecimal(s).intValueExact();
                } catch (RuntimeException ex) {
                    throw new IllegalArgumentException(d.label() + ": enter a whole number.");
                }
                if ((d.min() != null && n < d.min()) || (d.max() != null && n > d.max())) {
                    throw new IllegalArgumentException(d.label() + ": choose between " + d.min() + " and " + d.max() + ".");
                }
                return n;
            }
            case "EMAIL":
                if (!s.isEmpty() && !s.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
                    throw new IllegalArgumentException(d.label() + ": enter a valid email address.");
                }
                return s;
            case "URL":
                if (!s.isEmpty() && !s.matches("https://\\S+")) {
                    throw new IllegalArgumentException(d.label() + ": links must start with https://");
                }
                return s;
            case "LIST": {
                List<String> parts = new ArrayList<>();
                for (String p : s.split(",")) {
                    String v = p.trim().toUpperCase(Locale.ROOT);
                    if (v.isEmpty()) continue;
                    if (!v.matches("[A-Z]{2,3}")) {
                        throw new IllegalArgumentException(d.label() + ": use codes like PK, AE or PKR.");
                    }
                    if (!parts.contains(v)) parts.add(v);
                }
                return String.join(",", parts);
            }
            default:
                if (d.max() != null && s.length() > d.max()) {
                    throw new IllegalArgumentException(d.label() + ": keep it to " + d.max() + " characters.");
                }
                if ("region.defaultCountry".equals(d.key()) && !s.matches("[A-Za-z]{2}")) {
                    throw new IllegalArgumentException("Default country: use a 2-letter code like PK.");
                }
                if ("region.defaultLanguage".equals(d.key()) && !s.matches("en|ur")) {
                    throw new IllegalArgumentException("Default help language: en or ur.");
                }
                if ("region.defaultTimezone".equals(d.key())) {
                    try {
                        java.time.ZoneId.of(s);
                    } catch (RuntimeException ex) {
                        throw new IllegalArgumentException("Default timezone: use a name like Asia/Karachi.");
                    }
                }
                return "region.defaultCountry".equals(d.key()) || "default_currency".equals(d.key()) ? s.toUpperCase(Locale.ROOT) : s;
        }
    }

    public SystemSettingService(SystemSettingRepository systemSettingRepository, ObjectMapper objectMapper) {
        this.systemSettingRepository = systemSettingRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> asAdminSettings() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("defaultCommissionRate", 0.0);
        body.put("supportedCurrencies", readString("supported_currencies", "USD,PKR,AED,EUR,GBP"));
        body.put("registrationOpen", readBoolean("registration_open", true));
        body.put("defaultCurrency", readString("default_currency", "PKR"));
        return body;
    }

    public String defaultCurrency() {
        String value = readString("default_currency", "PKR");
        return value == null || value.isBlank() ? "PKR" : value.trim().toUpperCase();
    }

    public String supportedCurrencyCodes() {
        return readString("supported_currencies", "USD,PKR,AED,EUR,GBP");
    }

    @Transactional
    public Map<String, Object> updateAdminSettings(
            boolean registrationOpen, String supportedCurrencies, String defaultCurrency, User actor) {
        cache.clear();
        write("registration_open", registrationOpen, actor);
        write("supported_currencies", supportedCurrencies, actor);
        if (defaultCurrency != null && !defaultCurrency.isBlank()) {
            write("default_currency", defaultCurrency.trim().toUpperCase(), actor);
        }
        return asAdminSettings();
    }

    private boolean readBoolean(String key, boolean fallback) {
        return systemSettingRepository.findById(key)
                .map(setting -> {
                    try {
                        JsonNode node = objectMapper.readTree(setting.getValue());
                        if (node.isBoolean()) {
                            return node.booleanValue();
                        }
                        return Boolean.parseBoolean(node.asText(String.valueOf(fallback)));
                    } catch (Exception e) {
                        return fallback;
                    }
                })
                .orElse(fallback);
    }

    private String readString(String key, String fallback) {
        return systemSettingRepository.findById(key)
                .map(setting -> {
                    try {
                        JsonNode node = objectMapper.readTree(setting.getValue());
                        return node.isTextual() ? node.asText() : node.toString().replace("\"", "");
                    } catch (Exception e) {
                        return fallback;
                    }
                })
                .orElse(fallback);
    }

    private void write(String key, Object value, User actor) {
        try {
            SystemSetting setting = systemSettingRepository.findById(key)
                    .orElse(SystemSetting.builder().key(key).build());
            setting.setValue(objectMapper.writeValueAsString(value));
            setting.setUpdatedBy(actor);
            systemSettingRepository.save(setting);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to persist setting " + key, e);
        }
    }
}
