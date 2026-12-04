package com.ledger.reconciliation;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledger.common.LedgerExceptions.WebhookAuthenticationException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WebhookVerifierTest {

    private static final String SECRET = "s3cret";
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");
    private static final String BODY = "{\"externalReference\":\"X1\"}";

    private final WebhookVerifier verifier = new WebhookVerifier(
            new ReconciliationProperties(100, 2, Map.of("BANK", SECRET), Duration.ofMinutes(5)),
            Clock.fixed(NOW, ZoneOffset.UTC));

    private static String ts(Instant i) {
        return String.valueOf(i.getEpochSecond());
    }

    @Test
    void acceptsValidSignature() {
        String t = ts(NOW);
        assertThatNoException().isThrownBy(() ->
                verifier.verify("BANK", t, WebhookVerifier.signatureHeader(SECRET, t, BODY), BODY));
    }

    @Test
    void rejectsTamperedBody() {
        String t = ts(NOW);
        String sig = WebhookVerifier.signatureHeader(SECRET, t, BODY);
        assertThatThrownBy(() -> verifier.verify("BANK", t, sig, BODY.replace("X1", "X2")))
                .isInstanceOf(WebhookAuthenticationException.class);
    }

    @Test
    void rejectsWrongSecret() {
        String t = ts(NOW);
        assertThatThrownBy(() -> verifier.verify("BANK", t, WebhookVerifier.signatureHeader("other", t, BODY), BODY))
                .isInstanceOf(WebhookAuthenticationException.class);
    }

    @Test
    void rejectsReplayOfOldRequest() {
        String old = ts(NOW.minus(Duration.ofMinutes(6)));
        assertThatThrownBy(() -> verifier.verify("BANK", old, WebhookVerifier.signatureHeader(SECRET, old, BODY), BODY))
                .isInstanceOf(WebhookAuthenticationException.class)
                .hasMessageContaining("tolerance");
    }

    @Test
    void rejectsTimestampNotCoveredBySignature() {
        // Attacker re-sends a captured body with a fresh timestamp: signature no longer matches.
        String old = ts(NOW.minus(Duration.ofMinutes(10)));
        String sig = WebhookVerifier.signatureHeader(SECRET, old, BODY);
        assertThatThrownBy(() -> verifier.verify("BANK", ts(NOW), sig, BODY))
                .isInstanceOf(WebhookAuthenticationException.class)
                .hasMessageContaining("mismatch");
    }

    @Test
    void rejectsUnknownSourceAndMalformedHeaders() {
        String t = ts(NOW);
        assertThatThrownBy(() -> verifier.verify("NOPE", t, WebhookVerifier.signatureHeader(SECRET, t, BODY), BODY))
                .isInstanceOf(WebhookAuthenticationException.class);
        assertThatThrownBy(() -> verifier.verify("BANK", null, "sha256=00", BODY))
                .isInstanceOf(WebhookAuthenticationException.class);
        assertThatThrownBy(() -> verifier.verify("BANK", t, "md5=00", BODY))
                .isInstanceOf(WebhookAuthenticationException.class);
        assertThatThrownBy(() -> verifier.verify("BANK", t, "sha256=zz", BODY))
                .isInstanceOf(WebhookAuthenticationException.class);
        assertThatThrownBy(() -> verifier.verify("BANK", "soon", "sha256=00", BODY))
                .isInstanceOf(WebhookAuthenticationException.class);
    }
}
