package com.chiroot.personal;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Central allowlist of origins the WebView is allowed to load.
 *
 * <p>Trusted origins (derived from the live site and its Supabase auth config):
 * <ul>
 *   <li>{@code chiroot.my.id} and its subdomains (the Chiroot website)</li>
 *   <li>{@code accounts.google.com} (Google OAuth sign-in)</li>
 *   <li>{@code astuagdezahmuuwjoghf.supabase.co} (Supabase auth callbacks/redirects)</li>
 * </ul>
 *
 * <p>All WebView navigation must be HTTPS. Plain HTTP to a trusted host is upgraded
 * to HTTPS; any other scheme/origin is handed to the system or blocked.
 */
public final class TrustedOrigins {

    private TrustedOrigins() {
    }

    private static final class Rule {
        final String host;
        final boolean allowSubdomains;

        Rule(String host, boolean allowSubdomains) {
            this.host = host;
            this.allowSubdomains = allowSubdomains;
        }
    }

    private static final Rule[] RULES = {
            new Rule("chiroot.my.id", true),
            new Rule("accounts.google.com", false),
            new Rule("astuagdezahmuuwjoghf.supabase.co", false),
    };

    /** Returns true when the host matches a trusted rule (exact or subdomain). */
    public static boolean isTrustedHost(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        String h = host.toLowerCase(java.util.Locale.ROOT);
        // Normalize accidental trailing dot ("example.com.").
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isEmpty()) {
            return false;
        }
        for (Rule rule : RULES) {
            if (h.equals(rule.host)) {
                return true;
            }
            if (rule.allowSubdomains && h.endsWith("." + rule.host)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true when the URL may be loaded inside the WebView:
     * HTTPS scheme only, and host on the allowlist.
     */
    public static boolean isTrustedUrl(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null || !scheme.equalsIgnoreCase("https")) {
            return false;
        }
        return isTrustedHost(uri.getHost());
    }

    /**
     * Upgrades plain-HTTP URLs for trusted hosts to HTTPS. Returns the original
     * string when no upgrade applies (the caller then treats it as untrusted).
     */
    public static String upgradeToHttps(String url) {
        if (url == null || url.isEmpty()) {
            return url;
        }
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://")) {
            return url;
        }
        String withoutScheme = url.substring("http://".length());
        int slash = withoutScheme.indexOf('/');
        String authority = slash >= 0 ? withoutScheme.substring(0, slash) : withoutScheme;
        String hostPart = authority;
        int colon = hostPart.indexOf(':');
        if (colon >= 0) {
            hostPart = hostPart.substring(0, colon);
        }
        if (!isTrustedHost(hostPart)) {
            return url;
        }
        return "https://" + withoutScheme;
    }

    /** True for the Chiroot site itself (used for cookie/session related checks). */
    public static boolean isChirootHost(String host) {
        return isTrustedHost(host) && host != null
                && host.toLowerCase(java.util.Locale.ROOT).endsWith("chiroot.my.id");
    }
}
