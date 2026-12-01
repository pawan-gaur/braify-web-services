package com.braify.feature.traffic.service;

import java.util.Locale;
import java.util.regex.Pattern;

/** Small, dependency-free User-Agent classifier: device type, browser and OS for traffic reports. */
public final class UserAgents {

    private UserAgents() {}

    public record Info(String deviceType, String browser, String os) {}

    private static final Pattern BOT = Pattern.compile(
            "bot|crawl|spider|slurp|preview|headless|lighthouse|pingdom|uptime|monitor|facebookexternalhit|embedly|"
                    + "whatsapp|telegram|discord|skypeuripreview|bingpreview|google-inspectiontool|ahrefs|semrush|mj12|yandex",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SERVER_CLIENT = Pattern.compile(
            "^(java|okhttp|python|curl|wget|go-http|node|axios|postman|insomnia|apache-httpclient|ruby|php|guzzle|dart|"
                    + "\\.net|restsharp|powershell|got|undici|n8n|zapier|make)", Pattern.CASE_INSENSITIVE);

    public static boolean isBot(String ua) {
        return ua == null || ua.isBlank() || BOT.matcher(ua).find();
    }

    public static Info parse(String ua) {
        if (ua == null || ua.isBlank()) return new Info("UNKNOWN", null, null);
        String s = ua.trim();
        if (BOT.matcher(s).find()) return new Info("BOT", botName(s), null);
        if (SERVER_CLIENT.matcher(s).find()) return new Info("SERVER", firstToken(s), null);
        return new Info(device(s), browser(s), os(s));
    }

    private static String device(String s) {
        if (s.contains("iPad") || s.contains("Tablet") || (s.contains("Android") && !s.contains("Mobile"))) return "TABLET";
        if (s.contains("Mobi") || s.contains("iPhone") || s.contains("iPod")) return "MOBILE";
        if (s.contains("Mozilla/") || s.contains("Windows") || s.contains("Macintosh") || s.contains("X11")) return "DESKTOP";
        return "UNKNOWN";
    }

    private static String browser(String s) {
        if (s.contains("Edg/") || s.contains("EdgA/") || s.contains("EdgiOS/")) return "Edge";
        if (s.contains("OPR/") || s.contains("Opera")) return "Opera";
        if (s.contains("SamsungBrowser/")) return "Samsung Internet";
        if (s.contains("Firefox/") || s.contains("FxiOS/")) return "Firefox";
        if (s.contains("CriOS/") || (s.contains("Chrome/") && !s.contains("Chromium/"))) return "Chrome";
        if (s.contains("Chromium/")) return "Chromium";
        if (s.contains("Safari/") && s.contains("Version/")) return "Safari";
        return "Other";
    }

    private static String os(String s) {
        if (s.contains("iPhone") || s.contains("iPad") || s.contains("iPod")) return "iOS";
        if (s.contains("Android")) return "Android";
        if (s.contains("Windows")) return "Windows";
        if (s.contains("CrOS")) return "ChromeOS";
        if (s.contains("Mac OS X") || s.contains("Macintosh")) return "macOS";
        if (s.contains("Linux")) return "Linux";
        return "Other";
    }

    private static String botName(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        for (String n : new String[]{"googlebot", "bingbot", "facebookexternalhit", "whatsapp", "linkedinbot", "twitterbot",
                "slackbot", "ahrefsbot", "semrushbot", "yandexbot", "lighthouse", "headlesschrome"}) {
            if (lower.contains(n)) return n;
        }
        return "bot";
    }

    private static String firstToken(String s) {
        String t = s.split("[\\s;(]", 2)[0];
        return t.length() > 40 ? t.substring(0, 40) : t;
    }
}
