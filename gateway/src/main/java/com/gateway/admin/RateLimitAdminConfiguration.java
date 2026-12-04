package com.gateway.admin;

import com.gateway.ratelimit.PolicyStore;
import java.net.URI;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.autoconfigure.web.ManagementContextConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.ManagementContextType;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;

/**
 * Admin API for rate limits, served <b>only on the management port</b>:
 *
 * <pre>
 * GET    /admin/ratelimits             every policy in force, marking overridden ones
 * GET    /admin/ratelimits/{policy}
 * PUT    /admin/ratelimits/{policy}    {"limits":[{"key":"client","algorithm":"sliding-window","capacity":5,"window":"PT1M"}]}
 * DELETE /admin/ratelimits/{policy}    back to the configured default
 * </pre>
 *
 * A change reaches every gateway instance at once (see {@link PolicyStore}).
 *
 * <p>Registered as a CHILD management-context configuration, so these routes exist only when
 * the management server runs on its own port. If that port were merged into the public one,
 * the API would disappear rather than become public. The management port must stay
 * private: anyone who can reach it can change the limits.
 */
@ManagementContextConfiguration(value = ManagementContextType.CHILD, proxyBeanMethods = false)
public class RateLimitAdminConfiguration {

    private static final Logger log = LoggerFactory.getLogger(RateLimitAdminConfiguration.class);
    private static final String BASE = "/admin/ratelimits";

    @Bean
    RouterFunction<ServerResponse> rateLimitAdminRoutes(PolicyStore store) {
        return RouterFunctions.route()
                .GET(BASE, req -> ServerResponse.ok().bodyValue(store.snapshot()))
                .GET(BASE + "/{policy}", req -> {
                    String policy = req.pathVariable("policy");
                    return store.exists(policy)
                            ? ServerResponse.ok().bodyValue(store.snapshot().get(policy))
                            : unknown(req, policy);
                })
                .PUT(BASE + "/{policy}", req -> override(store, req))
                .DELETE(BASE + "/{policy}", req -> {
                    String policy = req.pathVariable("policy");
                    if (!store.exists(policy)) {
                        return unknown(req, policy);
                    }
                    log.info("Rate-limit override for '{}' removed; default in force", policy);
                    return store.reset(policy).then(Mono.defer(() -> current(store, policy)));
                })
                .build();
    }

    private static Mono<ServerResponse> override(PolicyStore store, ServerRequest req) {
        String policy = req.pathVariable("policy");
        if (!store.exists(policy)) {
            return unknown(req, policy);
        }
        return req.bodyToMono(Object.class)
                .switchIfEmpty(Mono.error(new IllegalArgumentException("A JSON body with \"limits\" is required")))
                .map(body -> {
                    // Accept {"limits":[...]} or a bare array.
                    Object limits = body instanceof Map<?, ?> m ? m.get("limits") : body;
                    return store.parse(policy, limits);
                })
                .flatMap(rules -> {
                    log.info("Rate-limit override for '{}' set to {}", policy, rules);
                    return store.override(policy, rules).then(Mono.defer(() -> current(store, policy)));
                })
                .onErrorResume(IllegalArgumentException.class, e -> {
                    log.warn("Rejected rate-limit override for '{}': {}", policy, e.getMessage());
                    return problem(req, HttpStatus.BAD_REQUEST, e.getMessage());
                })
                .onErrorResume(ServerWebInputException.class,
                        e -> problem(req, HttpStatus.BAD_REQUEST, "The body is not valid JSON"));
    }

    /** Deferred by callers: the snapshot must be taken after the change, not when the chain is built. */
    private static Mono<ServerResponse> current(PolicyStore store, String policy) {
        return ServerResponse.ok().bodyValue(store.snapshot().get(policy));
    }

    private static Mono<ServerResponse> unknown(ServerRequest req, String policy) {
        return problem(req, HttpStatus.NOT_FOUND, "No rate-limit policy named '" + policy + "'");
    }

    private static Mono<ServerResponse> problem(ServerRequest req, HttpStatus status, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setInstance(URI.create(req.path()));
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).bodyValue(pd);
    }
}
