package com.gateway;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/** Mints tokens the way the ledger's TokenService does (HS256, issuer "ledger", roles claim). */
public final class TestTokens {

    /** The development default shared by the ledger and gateway (application.yml). */
    public static final String SECRET = "dev-only-secret-change-me-0123456789abcdef";

    private TestTokens() {}

    public static String valid(String subject, String... roles) {
        return sign(SECRET, "ledger", subject, Instant.now(), Duration.ofHours(1), roles);
    }

    public static String signedWith(String secret, String subject, String... roles) {
        return sign(secret, "ledger", subject, Instant.now(), Duration.ofHours(1), roles);
    }

    public static String fromIssuer(String issuer, String subject, String... roles) {
        return sign(SECRET, issuer, subject, Instant.now(), Duration.ofHours(1), roles);
    }

    public static String expired(String subject, String... roles) {
        return sign(SECRET, "ledger", subject, Instant.now().minus(Duration.ofHours(3)), Duration.ofHours(1), roles);
    }

    public static String sign(String secret, String issuer, String subject, Instant issuedAt, Duration ttl, String... roles) {
        var key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        var encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(subject)
                .id(UUID.randomUUID().toString()) // every token distinct, like separate logins
                .issuedAt(issuedAt)
                .expiresAt(issuedAt.plus(ttl))
                .claim("roles", List.of(roles))
                .build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
}
