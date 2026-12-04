package com.gateway.identity;

import com.gateway.web.Problems;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Refuses requests carrying an invalid Bearer token (forged, expired, wrong issuer, malformed)
 * with 401 before they cost anything: no Redis round trip, no upstream call. The response
 * matches the ledger's own 401 (body type and {@code WWW-Authenticate: Bearer}, never
 * {@code Basic}, which would make browsers show a login pop-up), so the portal handles both
 * alike and signs the user out.
 *
 * <p>Runs before every route filter, including rate limiting. A flood of garbage tokens is
 * therefore answered from an HMAC check alone (microseconds), and an attacker can't spend
 * anyone's allowance with them. Basic credentials and anonymous requests pass through: only
 * the ledger can check passwords, and some endpoints need no authentication.
 */
@Component
public class EdgeAuthenticationFilter implements GlobalFilter, Ordered {

    /** Before route filters (which start at order 1) and before Spring Cloud Gateway's own. */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    private final CallerResolver callers;
    private final Problems problems;
    private final JwtProperties jwt;

    public EdgeAuthenticationFilter(CallerResolver callers, Problems problems, JwtProperties jwt) {
        this.callers = callers;
        this.problems = problems;
        this.jwt = jwt;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!jwt.rejectInvalid() || !callers.resolve(exchange).invalidToken()) {
            return chain.filter(exchange);
        }
        exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE,
                "Bearer realm=\"ledger\", error=\"invalid_token\"");
        return problems.write(exchange, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                "The access token is invalid or has expired. Sign in again.");
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
