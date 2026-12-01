package com.duemet.notification.services;

import jakarta.mail.internet.MimeMessage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

@Service
public class MailService {

    private static final Logger log = LogManager.getLogger(MailService.class);

    @Autowired(required = false)
    private JavaMailSender mailSender;

    @Value("${app.frontend-base-url:http://localhost:3000}")
    private String frontendBaseUrl;

    @Value("${spring.mail.username:}")
    private String mailUsername;

    /** Sender address shown to recipients; defaults to the SMTP login. */
    @Value("${app.mail.from-address:}")
    private String mailFromAddress;

    /** Sender name shown in the inbox instead of the bare address. */
    @Value("${app.mail.from-name:Duemet}")
    private String mailFromName;

    /** Escape user/provider-controlled text before placing it in an HTML email. */
    private static String e(String value) {
        return value == null ? "" : org.springframework.web.util.HtmlUtils.htmlEscape(value);
    }

    public void sendEmail(String to, String subject, String contentHtml) {
        if (mailSender == null) {
            log.warn("Mail not configured — logging email instead. to={}, subject={}", to, subject);
            log.debug("Email body: {}", contentHtml);
            return;
        }

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            String fromAddress = mailFromAddress != null && !mailFromAddress.isBlank() ? mailFromAddress.trim()
                    : mailUsername != null ? mailUsername.trim() : "";
            if (!fromAddress.isBlank()) {
                String name = mailFromName == null ? "" : mailFromName.trim();
                if (name.isBlank()) {
                    helper.setFrom(fromAddress);
                } else {
                    helper.setFrom(fromAddress, name);
                }
            }
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText(contentHtml, true);
            mailSender.send(message);
            log.info("Email sent to={} subject={}", to, subject);
        } catch (Exception e) {
            log.error("Failed to send email to={}: {}", to, e.getMessage(), e);
        }
    }

    /**
     * A plain notice with an optional button into the app. Every line is escaped here; {@code path} is an
     * app path such as /profile/bookings/12.
     */
    public void sendNoticeEmail(String to, String subject, String heading, java.util.List<String> lines,
                                String buttonLabel, String path) {
        if (to == null || to.isBlank()) {
            return;
        }
        StringBuilder html = new StringBuilder("<div style=\"font-family:Arial,sans-serif;color:#0f1b33;max-width:560px\">")
                .append("<h2 style=\"margin:0 0 12px\">").append(e(heading)).append("</h2>");
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                html.append("<p style=\"margin:0 0 10px;line-height:1.5\">").append(e(line)).append("</p>");
            }
        }
        if (buttonLabel != null && path != null) {
            html.append("<p style=\"margin:18px 0\"><a href=\"").append(e(frontendBaseUrl + path))
                    .append("\" style=\"display:inline-block;padding:11px 20px;color:#fff;background:#2563eb;")
                    .append("border-radius:8px;text-decoration:none;font-weight:bold\">").append(e(buttonLabel))
                    .append("</a></p>");
        }
        html.append("<p style=\"color:#7a879f;font-size:12px\">Duemet keeps the record. Payments go directly to the business.</p></div>");
        sendEmail(to, subject, html.toString());
    }

    public void sendPasswordResetEmail(String email, String token) {
        String resetUrl = frontendBaseUrl + "/auth/reset-password?token=" + token;
        String subject = "Reset Your Password - Duemet";
        String html = "<h2>Password Reset Request</h2>"
                + "<p>Click the link below to set a new password:</p>"
                + "<p><a href=\"" + resetUrl + "\" style=\"display:inline-block;padding:10px 20px;"
                + "color:#fff;background-color:#1a8a8a;border-radius:4px;text-decoration:none;\">Reset Password</a></p>"
                + "<p>If you did not request this, you can ignore this email.</p>";
        sendEmail(email, subject, html);
    }

    public void sendBookingCreatedEmail(
            String email, String customerName, String serviceName, String timeStr, String branchName) {
        customerName = e(customerName);
        serviceName = e(serviceName);
        timeStr = e(timeStr);
        branchName = e(branchName);
        String subject = "Booking Confirmed - Duemet";
        String html = "<h2>Hello " + customerName + "!</h2>"
                + "<p>Your booking for <strong>" + serviceName + "</strong> at <strong>"
                + branchName + "</strong> is confirmed.</p>"
                + "<p><strong>Appointment time:</strong> " + timeStr + "</p>"
                + "<p>Thank you for booking with Duemet.</p>";
        sendEmail(email, subject, html);
    }

    public void sendBookingStatusEmail(
            String email, String customerName, String serviceName, String timeStr, String status) {
        customerName = e(customerName);
        serviceName = e(serviceName);
        timeStr = e(timeStr);
        status = e(status);
        String subject = "Booking Status Update - Duemet";
        String html = "<h2>Hello " + customerName + "!</h2>"
                + "<p>Your booking for <strong>" + serviceName + "</strong> on " + timeStr
                + " is now <strong>" + status + "</strong>.</p>";
        sendEmail(email, subject, html);
    }

    public void sendPackagePurchaseEmail(
            String email, String customerName, String packageName, double price, int sessions) {
        customerName = e(customerName);
        packageName = e(packageName);
        String subject = "Package Purchase Confirmed - Duemet";
        String html = "<h2>Package Purchased</h2>"
                + "<p>Hello " + customerName + ", your package <strong>" + packageName + "</strong> is active.</p>"
                + "<ul><li>Price: " + price + "</li><li>Sessions: " + sessions + "</li></ul>";
        sendEmail(email, subject, html);
    }

    public void sendStaffInviteEmail(
            String email, String displayName, String businessName, String branchName, String acceptUrl) {
        displayName = e(displayName);
        businessName = e(businessName);
        branchName = e(branchName);
        String subject = "You're invited to join " + businessName + " on Duemet";
        String html = "<h2>Staff invitation</h2>"
                + "<p>Hello " + displayName + ",</p>"
                + "<p>You have been invited to join <strong>" + businessName + "</strong>"
                + (branchName != null && !branchName.isBlank() ? " at <strong>" + branchName + "</strong>" : "")
                + ".</p>"
                + "<p><a href=\"" + acceptUrl + "\" style=\"display:inline-block;padding:10px 20px;"
                + "color:#fff;background-color:#1a8a8a;border-radius:4px;text-decoration:none;\">Accept invitation</a></p>"
                + "<p>This link expires in 7 days.</p>";
        sendEmail(email, subject, html);
    }

    public void sendAlreadyRegisteredEmail(String email) {
        String html = "<h2>You already have an account</h2>"
                + "<p>Someone (hopefully you) tried to sign up with this email address, but an account already exists.</p>"
                + "<p><a href=\"" + frontendBaseUrl + "/auth/login\">Sign in</a> or "
                + "<a href=\"" + frontendBaseUrl + "/auth/forgot-password\">reset your password</a>.</p>"
                + "<p>If this wasn't you, you can ignore this email.</p>";
        sendEmail(email, "You already have an account - Duemet", html);
    }

    public void sendLoginCodeEmail(String email, String code, int validMinutes) {
        String subject = code + " is your Duemet sign-in code";
        String html = "<h2>Your sign-in code</h2>"
                + "<p style=\"font-size:28px;font-weight:bold;letter-spacing:6px;\">" + code + "</p>"
                + "<p>Enter this code on Duemet to sign in. It expires in " + validMinutes + " minutes.</p>"
                + "<p>If you did not try to sign in, you can ignore this email — nobody can sign in without the code.</p>";
        sendEmail(email, subject, html);
    }

    public void sendEmailVerificationEmail(String email, String firstName, String token) {
        String verifyUrl = frontendBaseUrl + "/auth/verify-email?token=" + token;
        String subject = "Verify your email - Duemet";
        String html = "<h2>Welcome" + (firstName != null && !firstName.isBlank() ? ", " + firstName : "") + "!</h2>"
                + "<p>Please verify your email address to complete your Duemet account setup.</p>"
                + "<p><a href=\"" + verifyUrl + "\" style=\"display:inline-block;padding:10px 20px;"
                + "color:#fff;background-color:#1a8a8a;border-radius:4px;text-decoration:none;\">Verify email</a></p>"
                + "<p>If you did not create an account, you can ignore this email.</p>";
        sendEmail(email, subject, html);
    }

    public void sendBookingReminderEmail(
            String email, String customerName, String serviceName, String timeStr, String branchName, String code) {
        String subject = "Reminder: " + (serviceName == null ? "your appointment" : serviceName) + " at " + timeStr + " - Duemet";
        String html = "<h2>See you soon, " + e(customerName) + "!</h2>"
                + "<p>This is a reminder of your <strong>" + e(serviceName) + "</strong> at <strong>"
                + e(branchName) + "</strong>.</p>"
                + "<p><strong>When:</strong> " + e(timeStr) + "<br><strong>Booking:</strong> " + e(code) + "</p>"
                + "<p>Can't make it? <a href=\"" + frontendBaseUrl + "/profile/bookings\">Reschedule or cancel</a> "
                + "so someone else can take the slot.</p>";
        sendEmail(email, subject, html);
    }

    /** Reminder with one-click "I'll be there" / "I can't make it" links (no login needed). */
    public void sendBookingReminderEmail(String email, String customerName, String serviceName, String timeStr,
                                         String branchName, String code, String confirmToken) {
        if (confirmToken == null) {
            sendBookingReminderEmail(email, customerName, serviceName, timeStr, branchName, code);
            return;
        }
        String link = frontendBaseUrl + "/c/" + confirmToken;
        String btn = "display:inline-block;padding:10px 18px;border-radius:8px;text-decoration:none;font-weight:600;";
        String subject = "Reminder: " + (serviceName == null ? "your appointment" : serviceName) + " at " + timeStr + " - Duemet";
        String html = "<h2>See you soon, " + e(customerName) + "!</h2>"
                + "<p>This is a reminder of your <strong>" + e(serviceName) + "</strong> at <strong>"
                + e(branchName) + "</strong>.</p>"
                + "<p><strong>When:</strong> " + e(timeStr) + "<br><strong>Booking:</strong> " + e(code) + "</p>"
                + "<p>Please let us know if you're coming:</p>"
                + "<p><a href=\"" + link + "?answer=yes\" style=\"" + btn + "color:#fff;background:#2563eb;\">I'll be there</a>"
                + " &nbsp; <a href=\"" + link + "?answer=no\" style=\"" + btn + "color:#b42318;background:#fdecea;\">I can't make it</a></p>"
                + "<p style=\"color:#667085;font-size:13px\">Cancelling frees the slot for someone else.</p>";
        sendEmail(email, subject, html);
    }

    public void sendBookingCancelledEmail(
            String email, String customerName, String serviceName, String timeStr, String branchName) {
        customerName = e(customerName);
        serviceName = e(serviceName);
        timeStr = e(timeStr);
        branchName = e(branchName);
        String subject = "Booking Cancelled - Duemet";
        String html = "<h2>Hello " + customerName + "!</h2>"
                + "<p>Your booking for <strong>" + serviceName + "</strong> at <strong>"
                + branchName + "</strong> on " + timeStr + " has been cancelled.</p>"
                + "<p>If this was a mistake, you can book again from Duemet.</p>";
        sendEmail(email, subject, html);
    }
}
