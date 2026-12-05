package com.labelling.auth;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

/**
 * Verifies the ledger's access tokens, for operators signing in to {@code /admin/**} from the
 * portal. The ledger signs them (HS256) with the secret the gateway also verifies; only tokens
 * carrying the OPERATOR role are accepted here. Without a configured secret this is off, and
 * {@code /admin/**} takes only the shared {@code X-Admin-Token}.
 */
@Component
public class OperatorAuth {

    /**
     * @param secret the ledger's JWT signing secret (at least 32 bytes), or unset to turn this off
     * @param issuer the ledger's {@code iss}
     * @param role   the role a token needs
     */
    @ConfigurationProperties("labelling.operator-jwt")
    public record Properties(String secret, @DefaultValue("ledger") String issuer,
                             @DefaultValue("OPERATOR") String role) {}

    private static final Logger log = LoggerFactory.getLogger(OperatorAuth.class);
    private static final String ROLES_CLAIM = "roles";

    private final NimbusJwtDecoder decoder;
    private final String role;

    public OperatorAuth(Properties props) {
        this.role = props.role();
        if (props.secret() == null || props.secret().isBlank()) {
            this.decoder = null;
            log.info("labelling.operator-jwt.secret is not set: /admin accepts only X-Admin-Token");
            return;
        }
        byte[] key = props.secret().getBytes(StandardCharsets.UTF_8);
        if (key.length < 32) {
            throw new IllegalArgumentException("labelling.operator-jwt.secret must be at least 32 bytes for HS256");
        }
        this.decoder = NimbusJwtDecoder.withSecretKey(new SecretKeySpec(key, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256).build();
        this.decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(props.issuer()));
    }

    public enum Failure { NOT_A_TOKEN, INVALID, NOT_OPERATOR }

    public sealed interface Outcome {
        record Operator(String name) implements Outcome {}
        record Rejected(Failure why) implements Outcome {}
    }

    /** {@code token}: what followed "Bearer ", or empty. */
    public Outcome verify(Optional<String> token) {
        if (decoder == null || token.isEmpty()) {
            return new Outcome.Rejected(Failure.NOT_A_TOKEN);
        }
        Jwt jwt;
        try {
            jwt = decoder.decode(token.get());
        } catch (JwtException e) {
            return new Outcome.Rejected(Failure.INVALID);
        }
        List<String> roles = jwt.getClaimAsStringList(ROLES_CLAIM);
        if (roles == null || roles.stream().noneMatch(role::equalsIgnoreCase) || jwt.getSubject() == null) {
            return new Outcome.Rejected(Failure.NOT_OPERATOR);
        }
        return new Outcome.Operator(jwt.getSubject());
    }
}
