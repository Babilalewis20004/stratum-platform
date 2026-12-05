package com.gateway.upstream;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR;

import com.gateway.web.Problems;
import com.gateway.web.RequestIds;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter.MeterProvider;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.TimeoutException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Where the circuit breaker forwards a failed ledger call ({@code fallbackUri:
 * forward:/fallback/ledger}). It explains what went wrong, as problem JSON with the request ID:
 *
 * <ul>
 *   <li><b>circuit open:</b> 503 with {@code Retry-After}. The ledger has been failing, and calls
 *       are refused at once rather than piling up on it.</li>
 *   <li><b>timeout:</b> 504. For anything but a read, the detail says the request may already have
 *       been applied, and that retrying with the same {@code Idempotency-Key} is safe. The
 *       ledger's idempotency keys are what make a gateway timeout recoverable for money.</li>
 *   <li><b>unreachable, or the ledger answered 502/503/504:</b> 503.</li>
 * </ul>
 *
 * Reached directly (no failure recorded on the exchange), it is a plain 404.
 */
@Configuration(proxyBeanMethods = false)
public class UpstreamFallback {

    public static final String PATH = "/fallback/ledger";
    /** Exchange attribute for the access log: circuit-open, timeout, unreachable or upstream-<status>. */
    public static final String OUTCOME_ATTRIBUTE = UpstreamFallback.class.getName() + ".outcome";

    private final Problems problems;
    private final UpstreamProperties props;
    /** gateway.upstream.fallbacks{outcome}: requests the gateway answered because the ledger could not. */
    private final MeterProvider<Counter> fallbacks;

    public UpstreamFallback(Problems problems, UpstreamProperties props, MeterRegistry registry) {
        this.problems = problems;
        this.props = props;
        this.fallbacks = Counter.builder("gateway.upstream.fallbacks")
                .description("Ledger calls answered by the gateway's fallback, by reason")
                .withRegistry(registry);
    }

    @Bean
    RouterFunction<ServerResponse> ledgerFallbackRoute() {
        return RouterFunctions.route(RequestPredicates.path(PATH), this::handle);
    }

    Mono<ServerResponse> handle(ServerRequest request) {
        ServerWebExchange exchange = request.exchange();
        Throwable failure = exchange.getAttribute(CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);
        if (failure == null) {
            return ServerResponse.notFound().build();
        }
        String instance = RequestIds.originalPath(exchange);

        if (find(failure, CallNotPermittedException.class) != null) {
            exchange.getAttributes().put(OUTCOME_ATTRIBUTE, "circuit-open");
            long retryAfter = Math.max(1, props.openFor().toSeconds());
            return respond(exchange, HttpStatus.SERVICE_UNAVAILABLE, "upstream-unavailable", "Service unavailable",
                    "The ledger is failing, so requests are paused briefly to let it recover. Retry after "
                            + retryAfter + " seconds.", instance, retryAfter);
        }

        HttpStatusCode upstreamStatus = statusOf(failure);
        if (find(failure, TimeoutException.class) != null
                || (upstreamStatus != null && upstreamStatus.value() == 504 && !(failure instanceof HttpStatusCodeException))) {
            exchange.getAttributes().put(OUTCOME_ATTRIBUTE, "timeout");
            boolean read = HttpMethod.GET.equals(request.method()) || HttpMethod.HEAD.equals(request.method());
            String detail = read
                    ? "The ledger did not respond in time."
                    : "The ledger did not respond in time. The request may still have been applied: retry with the "
                            + "same Idempotency-Key, which makes a retry safe.";
            return respond(exchange, HttpStatus.GATEWAY_TIMEOUT, "upstream-timeout", "Gateway timeout", detail, instance, 0);
        }

        exchange.getAttributes().put(OUTCOME_ATTRIBUTE,
                upstreamStatus != null ? "upstream-" + upstreamStatus.value() : "unreachable");
        return respond(exchange, HttpStatus.SERVICE_UNAVAILABLE, "upstream-unavailable", "Service unavailable",
                "The ledger is unavailable. Try again shortly.", instance, 0);
    }

    private Mono<ServerResponse> respond(ServerWebExchange exchange, HttpStatus status, String type, String title,
            String detail, String instance, long retryAfterSeconds) {
        fallbacks.withTags("outcome", String.valueOf(exchange.getAttributes().get(OUTCOME_ATTRIBUTE))).increment();
        ServerResponse.BodyBuilder builder = ServerResponse.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (retryAfterSeconds > 0) {
            builder.header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        }
        return builder.bodyValue(problems.body(exchange, status, type, title, detail, instance));
    }

    /**
     * The status behind a failure: the ledger's own 502/503/504 (which the breaker turns into an
     * exception carrying that status), or the gateway's 504 for a route response timeout.
     */
    private static HttpStatusCode statusOf(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof HttpStatusCodeException e) {
                return e.getStatusCode();
            }
            if (t instanceof ResponseStatusException e) {
                return e.getStatusCode();
            }
        }
        return null;
    }

    private static <T extends Throwable> T find(Throwable failure, Class<T> type) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }
}
