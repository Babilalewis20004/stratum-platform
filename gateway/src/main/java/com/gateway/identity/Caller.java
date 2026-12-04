package com.gateway.identity;

import java.util.Set;

/**
 * Who sent a request, as far as the gateway can prove it.
 *
 * @param subject  the verified JWT subject, or {@code null}
 * @param roles    the verified token's roles, or {@code {UNVERIFIED}} without a verified token
 * @param clientId bucketing identity: {@code sub:<subject>} when verified, otherwise
 *                 {@code cred:<hash>} for unverified credentials, otherwise {@code ip:<address>}
 * @param ip       client address (see {@link CallerResolver} for how proxies are handled)
 */
public record Caller(String subject, Set<String> roles, String clientId, String ip) {

    /** Pseudo-role for anonymous requests, HTTP Basic (which only the ledger can check) and bad tokens. */
    public static final String UNVERIFIED = "UNVERIFIED";

    public boolean verified() {
        return subject != null;
    }
}
