package com.ledger.reconciliation;

import com.ledger.common.LedgerExceptions.WebhookAuthenticationException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Verifies bank webhooks: {@code X-Webhook-Signature: sha256=<hex HMAC-SHA256(secret, timestamp + "." + body)>}
 * with {@code X-Webhook-Timestamp: <epoch seconds>}. Signing the timestamp and rejecting stale
 * ones prevents replaying a captured request; the comparison is constant-time.
 */
@Component
public class WebhookVerifier {

    private static final String PREFIX = "sha256=";

    private final ReconciliationProperties props;
    private final Clock clock;

    @Autowired
    public WebhookVerifier(ReconciliationProperties props) {
        this(props, Clock.systemUTC());
    }

    WebhookVerifier(ReconciliationProperties props, Clock clock) {
        this.props = props;
        this.clock = clock;
    }

    public void verify(String source, String timestampHeader, String signatureHeader, String rawBody) {
        String secret = props.webhookSecrets().get(source);
        if (secret == null) {
            throw new WebhookAuthenticationException("no webhook secret configured for source " + source);
        }
        if (timestampHeader == null || signatureHeader == null || !signatureHeader.startsWith(PREFIX)) {
            throw new WebhookAuthenticationException("missing or malformed signature headers");
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader);
        } catch (NumberFormatException e) {
            throw new WebhookAuthenticationException("malformed timestamp");
        }
        Duration age = Duration.between(Instant.ofEpochSecond(timestamp), clock.instant()).abs();
        if (age.compareTo(props.webhookTolerance()) > 0) {
            throw new WebhookAuthenticationException("timestamp outside tolerance: " + age);
        }
        byte[] expected = sign(secret, timestampHeader + "." + rawBody);
        byte[] provided;
        try {
            provided = HexFormat.of().parseHex(signatureHeader.substring(PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new WebhookAuthenticationException("signature is not hex");
        }
        if (!MessageDigest.isEqual(expected, provided)) {
            throw new WebhookAuthenticationException("signature mismatch for source " + source);
        }
    }

    /** Computes the signature a sender must send; public so tests and tooling can produce valid requests. */
    public static byte[] sign(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String signatureHeader(String secret, String timestamp, String body) {
        return PREFIX + HexFormat.of().formatHex(sign(secret, timestamp + "." + body));
    }
}
