package com.gateway.identity;

import com.gateway.ratelimit.RateLimitProperties;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.cloud.gateway.support.ipresolver.RemoteAddressResolver;
import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

/**
 * Works out who sent a request, once per request (cached in an exchange attribute).
 *
 * <p><b>Bearer tokens are verified</b> with the ledger's HS256 secret and issuer. A valid
 * token gives a verified subject and roles, and the caller is bucketed by subject, so minting
 * more tokens doesn't buy more allowance. Verifying an HMAC is a few microseconds of CPU, which
 * is fine on the event loop.
 *
 * <p><b>Anything unverifiable</b> (HTTP Basic, whose password only the ledger can check, or an
 * invalid, expired or foreign token) is bucketed by a hash of the {@code Authorization} header,
 * never by the name inside it. Otherwise {@code Basic operator:wrong} could drain the real
 * operator's allowance. Such callers get the role {@value Caller#UNVERIFIED}, so claiming a role
 * in a forged token earns nothing. Basic credentials are forwarded for the ledger to check; an
 * invalid Bearer token is refused at the edge ({@link EdgeAuthenticationFilter}).
 *
 * <p><b>Addresses</b> come from the TCP peer, or, behind {@code trustedProxies} reverse
 * proxies, from the {@code X-Forwarded-For} entry the outermost trusted proxy appended. Entries
 * further left are client-supplied and never trusted.
 */
@Component
public class CallerResolver {

    private static final String ATTRIBUTE = Caller.class.getName();
    private static final String ROLES_CLAIM = "roles";
    private static final Set<String> UNVERIFIED_ROLES = Set.of(Caller.UNVERIFIED);

    private final RemoteAddressResolver addresses;
    private final JwtDecoder jwt;

    public CallerResolver(RateLimitProperties limits, JwtProperties jwtProps) {
        this.addresses = limits.trustedProxies() > 0
                ? XForwardedRemoteAddressResolver.maxTrustedIndex(limits.trustedProxies())
                : new RemoteAddressResolver() {};
        this.jwt = decoder(jwtProps);
    }

    private static JwtDecoder decoder(JwtProperties props) {
        byte[] secret = props.secret() == null ? new byte[0] : props.secret().getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) {
            throw new IllegalStateException("gateway.jwt.secret must be at least 32 bytes (the ledger's JWT_SECRET)");
        }
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(new SecretKeySpec(secret, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(props.issuer())); // also checks exp/nbf
        return decoder;
    }

    public Caller resolve(ServerWebExchange exchange) {
        Caller cached = exchange.getAttribute(ATTRIBUTE);
        if (cached == null) {
            cached = compute(exchange);
            exchange.getAttributes().put(ATTRIBUTE, cached);
        }
        return cached;
    }

    private Caller compute(ServerWebExchange exchange) {
        String ip = clientAddress(exchange);
        String auth = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (auth == null || auth.isBlank()) {
            return new Caller(null, UNVERIFIED_ROLES, "ip:" + ip, ip, false);
        }
        auth = auth.strip();
        boolean bearer = auth.regionMatches(true, 0, "Bearer ", 0, 7);
        if (bearer) {
            try {
                Jwt token = jwt.decode(auth.substring(7).strip());
                String subject = token.getSubject();
                if (subject != null && !subject.isBlank()) {
                    return new Caller(subject, roles(token), "sub:" + subject, ip, false);
                }
            } catch (JwtException | IllegalArgumentException invalid) {
                // fall through: an invalid token
            }
        }
        return new Caller(null, UNVERIFIED_ROLES, "cred:" + digest(auth), ip, bearer);
    }

    private static Set<String> roles(Jwt token) {
        List<String> claimed = token.getClaimAsStringList(ROLES_CLAIM);
        Set<String> roles = new TreeSet<>();
        if (claimed != null) {
            claimed.forEach(r -> roles.add(r.strip().toUpperCase(Locale.ROOT)));
        }
        roles.remove(Caller.UNVERIFIED);
        return Set.copyOf(roles);
    }

    private String clientAddress(ServerWebExchange exchange) {
        InetSocketAddress address = addresses.resolve(exchange);
        if (address == null) {
            return "unknown";
        }
        return address.getAddress() != null ? address.getAddress().getHostAddress() : address.getHostString();
    }

    /** 128 bits of SHA-256, base64url: unique per credential, and the secret never reaches Redis. */
    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash).substring(0, 22);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
