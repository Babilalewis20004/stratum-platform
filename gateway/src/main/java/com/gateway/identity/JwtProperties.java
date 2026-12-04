package com.gateway.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How to verify the ledger's access tokens: the same HS256 secret and issuer the ledger uses
 * ({@code JWT_SECRET}).
 *
 * @param rejectInvalid answer 401 at the edge for an invalid Bearer token, rather than forwarding
 *                      it for the ledger to refuse
 */
@ConfigurationProperties("gateway.jwt")
public record JwtProperties(
        String secret,
        @DefaultValue("ledger") String issuer,
        @DefaultValue("true") boolean rejectInvalid) {}
