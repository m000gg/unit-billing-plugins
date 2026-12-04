package com.m000gg.plugins.servicesubscription.ui;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;

final class HtmlSupport {

    private static final DateTimeFormatter UTC_DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private HtmlSupport() {
    }

    static void putBannerVars(
            Map<String, Object> model,
            String statusFlag,
            Map<String, String> successKeys,
            Map<String, String> errorKeys
    ) {
        if (statusFlag != null && !statusFlag.isBlank()) {
            String successKey = successKeys.get(statusFlag);
            if (successKey != null) {
                model.put("hasBanner", true);
                model.put("bannerError", false);
                model.put("bannerKey", successKey);
                return;
            }
            String errorKey = errorKeys.get(statusFlag);
            if (errorKey != null) {
                model.put("hasBanner", true);
                model.put("bannerError", true);
                model.put("bannerKey", errorKey);
                return;
            }
        }
        model.put("hasBanner", false);
        model.put("bannerError", false);
        model.put("bannerKey", "");
    }

    //XSS defence
    static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    static String formatInstant(Instant instant) {
        return instant == null ? "—" : UTC_DATE_TIME.format(instant);
    }

    static String formatPrice(BigDecimal price) {
        return price == null ? "—" : price.stripTrailingZeros().toPlainString();
    }

    static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Missing identifier");
        }
        return UUID.fromString(raw.trim());
    }
}
