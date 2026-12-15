package com.chiroot.personal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Automated unit tests for the WebView trusted-origin allowlist. */
public class TrustedOriginsTest {

    // ---------------------------------------------------------- trusted hosts

    @Test
    public void chirootApexIsTrusted() {
        assertTrue(TrustedOrigins.isTrustedUrl("https://chiroot.my.id/"));
        assertTrue(TrustedOrigins.isTrustedUrl("https://chiroot.my.id/Main.html"));
    }

    @Test
    public void chirootWwwAndSubdomainsAreTrusted() {
        assertTrue(TrustedOrigins.isTrustedUrl("https://www.chiroot.my.id/Main.html"));
        assertTrue(TrustedOrigins.isTrustedUrl("https://www.chiroot.my.id/welcome.html"));
        assertTrue(TrustedOrigins.isTrustedUrl("https://api.chiroot.my.id/anything"));
    }

    @Test
    public void googleAccountsOAuthIsTrusted() {
        assertTrue(TrustedOrigins.isTrustedUrl(
                "https://accounts.google.com/o/oauth2/v2/auth?client_id=x"));
        assertTrue(TrustedOrigins.isTrustedHost("accounts.google.com"));
    }

    @Test
    public void supabaseAuthCallbackHostIsTrusted() {
        assertTrue(TrustedOrigins.isTrustedUrl(
                "https://astuagdezahmuuwjoghf.supabase.co/auth/v1/verify?token=abc"));
    }

    // ------------------------------------------------------- untrusted hosts

    @Test
    public void lookalikeDomainsAreRejected() {
        assertFalse(TrustedOrigins.isTrustedUrl("https://chiroot.my.id.evil.com/"));
        assertFalse(TrustedOrigins.isTrustedUrl("https://evilchiroot.my.id/"));
        assertFalse(TrustedOrigins.isTrustedUrl("https://www.chiroot.my.id.evil.com/"));
        assertFalse(TrustedOrigins.isTrustedUrl("https://notgoogle.com/"));
        assertFalse(TrustedOrigins.isTrustedUrl("https://google.com/"));
        assertFalse(TrustedOrigins.isTrustedUrl("https://evil.supabase.co/"));
    }

    @Test
    public void queryStringsCannotSpoofTrust() {
        assertFalse(TrustedOrigins.isTrustedUrl("https://evil.com/?x=chiroot.my.id"));
        assertFalse(TrustedOrigins.isTrustedUrl("https://evil.com/chiroot.my.id"));
    }

    @Test
    public void googleSubdomainsOtherThanAccountsAreRejected() {
        assertFalse(TrustedOrigins.isTrustedUrl("https://mail.google.com/"));
        assertFalse(TrustedOrigins.isTrustedUrl("https://accounts.google.com.evil.com/"));
    }

    // ------------------------------------------------------------- schemes

    @Test
    public void nonHttpsSchemesAreRejected() {
        assertFalse(TrustedOrigins.isTrustedUrl("http://www.chiroot.my.id/Main.html"));
        assertFalse(TrustedOrigins.isTrustedUrl("ftp://www.chiroot.my.id/"));
        assertFalse(TrustedOrigins.isTrustedUrl("javascript:alert(1)"));
        assertFalse(TrustedOrigins.isTrustedUrl("file:///etc/passwd"));
        assertFalse(TrustedOrigins.isTrustedUrl("intent://scan/#Intent;end"));
        assertFalse(TrustedOrigins.isTrustedUrl("chiroot://auth/callback"));
    }

    @Test
    public void nullEmptyAndMalformedAreRejected() {
        assertFalse(TrustedOrigins.isTrustedUrl(null));
        assertFalse(TrustedOrigins.isTrustedUrl(""));
        assertFalse(TrustedOrigins.isTrustedUrl("https://"));
        assertFalse(TrustedOrigins.isTrustedUrl("not a url at all"));
        assertFalse(TrustedOrigins.isTrustedHost(null));
        assertFalse(TrustedOrigins.isTrustedHost(""));
    }

    // ------------------------------------------------------ https upgrade

    @Test
    public void httpChirootUpgradesToHttps() {
        assertEquals("https://www.chiroot.my.id/Main.html",
                TrustedOrigins.upgradeToHttps("http://www.chiroot.my.id/Main.html"));
        assertEquals("https://chiroot.my.id/welcome.html",
                TrustedOrigins.upgradeToHttps("http://chiroot.my.id/welcome.html"));
        assertTrue(TrustedOrigins.isTrustedUrl(
                TrustedOrigins.upgradeToHttps("http://chiroot.my.id/Main.html")));
    }

    @Test
    public void httpUntrustedStaysUntrusted() {
        String evil = "http://evil.com/phish";
        assertEquals(evil, TrustedOrigins.upgradeToHttps(evil));
        assertFalse(TrustedOrigins.isTrustedUrl(evil));
    }

    @Test
    public void httpsUrlsAreNotModifiedByUpgrade() {
        String url = "https://www.chiroot.my.id/Main.html";
        assertEquals(url, TrustedOrigins.upgradeToHttps(url));
    }

    // ---------------------------------------------------------- host rules

    @Test
    public void hostMatchingIsCaseInsensitive() {
        assertTrue(TrustedOrigins.isTrustedHost("WWW.Chiroot.MY.ID"));
        assertTrue(TrustedOrigins.isTrustedUrl("https://WWW.CHIROOT.MY.ID/Main.html"));
    }

    @Test
    public void chirootHostHelperOnlyMatchesChiroot() {
        assertTrue(TrustedOrigins.isChirootHost("www.chiroot.my.id"));
        assertFalse(TrustedOrigins.isChirootHost("accounts.google.com"));
        assertFalse(TrustedOrigins.isChirootHost(null));
    }

    @Test
    public void trailingDotHostIsNormalized() {
        assertTrue(TrustedOrigins.isTrustedHost("www.chiroot.my.id."));
        assertFalse(TrustedOrigins.isTrustedHost("chiroot.my.id.evil.com."));
    }
}
