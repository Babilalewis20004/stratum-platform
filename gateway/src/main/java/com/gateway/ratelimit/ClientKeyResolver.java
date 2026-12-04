package com.gateway.ratelimit;

import com.gateway.ratelimit.RateLimitProperties.KeyType;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import org.springframework.cloud.gateway.support.ipresolver.RemoteAddressResolver;
import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

/**
 * Works out who a request belongs to, for bucketing.
 *
 * <p><b>Clients are identified by a hash of their {@code Authorization} header</b>, not by the
 * user name or JWT subject inside it. The gateway doesn't verify credentials yet (the ledger
 * does), so trusting a claimed identity would let anyone send {@code Basic operator:wrong} and
 * drain the real operator's bucket. With a hash, sharing a bucket means holding the exact same
 * credential. The flip side, that made-up credentials each get a fresh bucket, is why every
 * policy also has a per-IP bucket.
 *
 * <p><b>IP addresses</b> come from the TCP peer, or, behind {@code trustedProxies} reverse
 * proxies, from the {@code X-Forwarded-For} entry the outermost trusted proxy appended. Entries
 * further left are client-supplied and are never trusted.
 */
@Component
public class ClientKeyResolver {

    private final RemoteAddressResolver addresses;

    public ClientKeyResolver(RateLimitProperties props) {
        this.addresses = props.trustedProxies() > 0
                ? XForwardedRemoteAddressResolver.maxTrustedIndex(props.trustedProxies())
                : new RemoteAddressResolver() {};
    }

    public String resolve(KeyType type, ServerWebExchange exchange) {
        if (type == KeyType.CLIENT) {
            String auth = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
            if (auth != null && !auth.isBlank()) {
                return "cred:" + digest(auth.strip());
            }
        }
        return "ip:" + clientAddress(exchange);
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
