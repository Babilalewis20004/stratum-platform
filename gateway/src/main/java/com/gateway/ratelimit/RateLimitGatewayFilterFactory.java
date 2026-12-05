package com.gateway.ratelimit;

import com.gateway.identity.Caller;
import com.gateway.identity.CallerResolver;
import com.gateway.ratelimit.MultiLimitRateLimiter.Limit;
import com.gateway.web.Problems;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter.MeterProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Route filter {@code - RateLimit=<policy>}. It checks the request against every limit in the
 * policy that applies to the caller, then either forwards it with {@code RateLimit-*} headers,
 * or answers {@code 429} with {@code Retry-After} and an RFC 9457 problem body, without the
 * request reaching the upstream.
 *
 * <p>The policy's limits are looked up on every request, so runtime overrides
 * ({@link PolicyStore}) take effect immediately.
 */
@Component
public class RateLimitGatewayFilterFactory extends AbstractGatewayFilterFactory<RateLimitGatewayFilterFactory.Config> {

    public static final String LIMIT = "RateLimit-Limit";
    public static final String REMAINING = "RateLimit-Remaining";
    public static final String RESET = "RateLimit-Reset";
    /**
     * Which policy answered, useful when debugging why a call was limited. Not
     * {@code RateLimit-Policy}: the IETF draft gives that name a different meaning.
     */
    public static final String POLICY = "Gateway-RateLimit-Policy";

    private static final Logger log = LoggerFactory.getLogger(RateLimitGatewayFilterFactory.class);
    /** Exchange attribute "<policy>:<outcome>" for the access log; outcome is allowed, limited, bypassed or unavailable. */
    public static final String OUTCOME_ATTRIBUTE = RateLimitGatewayFilterFactory.class.getName() + ".outcome";

    /** Sentinels for "Redis couldn't answer" (compared by identity). */
    private static final RateLimitDecision BYPASS = new RateLimitDecision(true, 0, 0, 0, 0);
    private static final RateLimitDecision UNAVAILABLE = new RateLimitDecision(false, 0, 0, 0, 0);

    private final MultiLimitRateLimiter limiter;
    private final PolicyStore policies;
    private final CallerResolver callers;
    private final RateLimitProperties props;
    private final Problems problems;
    private final MeterRegistry registry;
    /** gateway.ratelimit.decisions{policy,outcome}: one count per request a policy judged. */
    private final MeterProvider<Counter> decisions;
    /** gateway.ratelimit.check{policy,result}: the Redis round trip, ok / error / timeout. */
    private final MeterProvider<Timer> checks;

    public RateLimitGatewayFilterFactory(MultiLimitRateLimiter limiter, PolicyStore policies, CallerResolver callers,
            RateLimitProperties props, Problems problems, MeterRegistry registry) {
        super(Config.class);
        this.limiter = limiter;
        this.policies = policies;
        this.callers = callers;
        this.props = props;
        this.problems = problems;
        this.registry = registry;
        this.decisions = Counter.builder("gateway.ratelimit.decisions")
                .description("Rate-limit decisions: allowed, limited, bypassed (Redis down, fail-open) or unavailable (fail-closed)")
                .withRegistry(registry);
        this.checks = Timer.builder("gateway.ratelimit.check")
                .description("Time for the atomic Redis check of all of a request's limits")
                .withRegistry(registry);
    }

    public static class Config {
        private String policy;

        public String getPolicy() {
            return policy;
        }

        public void setPolicy(String policy) {
            this.policy = policy;
        }
    }

    @Override
    public List<String> shortcutFieldOrder() {
        return List.of("policy");
    }

    @Override
    public GatewayFilter apply(Config config) {
        String policy = config.getPolicy();
        if (!policies.exists(policy)) {
            // Fails at startup on a typo in a route, not on the first request.
            throw new IllegalArgumentException("Unknown rate-limit policy '" + policy + "'");
        }

        return (exchange, chain) -> {
            Caller caller = callers.resolve(exchange);
            List<Limit> limits = limitsFor(policy, caller);
            if (limits.isEmpty()) {
                return chain.filter(exchange); // no limit in this policy applies to this caller
            }

            // Only the limiter's own failures (Redis down or slow) are handled here; anything the
            // upstream does later in chain.filter() is outside this onErrorResume.
            Mono<RateLimitDecision> check = Mono.defer(() -> {
                        Timer.Sample sample = Timer.start(registry);
                        return limiter.tryConsume(limits)
                                .timeout(props.redisTimeout())
                                .doOnSuccess(d -> sample.stop(checks.withTags("policy", policy, "result", "ok")))
                                .doOnError(e -> sample.stop(checks.withTags("policy", policy,
                                        "result", e instanceof TimeoutException ? "timeout" : "error")));
                    })
                    .onErrorResume(e -> {
                        log.warn("Rate limiter unavailable for policy '{}', failing {}: {}",
                                policy, props.failOpen() ? "open" : "closed", e.toString());
                        return Mono.just(props.failOpen() ? BYPASS : UNAVAILABLE);
                    });

            return check.flatMap(d -> {
                String outcome = d == BYPASS ? "bypassed" : d == UNAVAILABLE ? "unavailable" : d.allowed() ? "allowed" : "limited";
                exchange.getAttributes().put(OUTCOME_ATTRIBUTE, policy + ":" + outcome);
                decisions.withTags("policy", policy, "outcome", outcome).increment();
                if (d == BYPASS) {
                    return chain.filter(exchange); // degraded: unlimited, no headers
                }
                if (d == UNAVAILABLE) {
                    return unavailable(exchange);
                }
                if (!d.allowed()) {
                    return tooManyRequests(exchange, policy, d);
                }
                // Set at commit time so nothing the upstream response does can drop them.
                exchange.getResponse().beforeCommit(() -> {
                    setRateLimitHeaders(exchange.getResponse().getHeaders(), policy, d);
                    return Mono.empty();
                });
                return chain.filter(exchange);
            });
        };
    }

    /**
     * Redis keys are {@code <prefix>:b:<policy>:<index>:<algorithm>:<who>}. Keeping the
     * algorithm in the key means an override that switches algorithm starts fresh, rather than
     * reading a token-bucket hash as a sliding-window set.
     */
    private List<Limit> limitsFor(String policy, Caller caller) {
        List<LimitRule> rules = policies.rules(policy);
        List<Limit> limits = new ArrayList<>(rules.size());
        for (int i = 0; i < rules.size(); i++) {
            LimitRule rule = rules.get(i);
            if (!rule.appliesTo(caller.roles())) {
                continue;
            }
            String who = switch (rule.key()) {
                case IP -> "ip:" + caller.ip();
                case CLIENT -> caller.clientId();
                case GLOBAL -> "global";
            };
            limits.add(new Limit(
                    props.keyPrefix() + ":b:" + policy + ":" + i + ":" + rule.algorithm().code + ":" + who, rule));
        }
        return limits;
    }

    private static void setRateLimitHeaders(HttpHeaders headers, String policy, RateLimitDecision d) {
        headers.set(POLICY, policy);
        headers.set(LIMIT, Long.toString(d.limit()));
        headers.set(REMAINING, Long.toString(d.remaining()));
        headers.set(RESET, Long.toString(ceilSeconds(d.resetMillis())));
    }

    private Mono<Void> tooManyRequests(ServerWebExchange exchange, String policy, RateLimitDecision d) {
        long retryAfter = Math.max(1, ceilSeconds(d.retryAfterMillis()));
        ServerHttpResponse response = exchange.getResponse();
        setRateLimitHeaders(response.getHeaders(), policy, d);
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
        return problems.write(exchange, HttpStatus.TOO_MANY_REQUESTS, "rate-limited", "Too many requests",
                "Rate limit exceeded. Retry after " + retryAfter + " second" + (retryAfter == 1 ? "" : "s") + ".");
    }

    private Mono<Void> unavailable(ServerWebExchange exchange) {
        exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, "1");
        return problems.write(exchange, HttpStatus.SERVICE_UNAVAILABLE, "rate-limiter-unavailable",
                "Service unavailable", "Rate limiting is temporarily unavailable. Try again shortly.");
    }

    private static long ceilSeconds(long millis) {
        return (millis + 999) / 1000;
    }
}
