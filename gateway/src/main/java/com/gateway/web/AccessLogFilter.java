package com.gateway.web;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

import com.gateway.identity.CallerResolver;
import com.gateway.ratelimit.RateLimitGatewayFilterFactory;
import com.gateway.upstream.UpstreamFallback;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * One line per request on the {@code gateway.access} logger, as {@code key=value} pairs that log
 * tools can parse:
 *
 * <pre>
 * requestId=… method=POST path=/api/v1/transfers status=429 durationMs=3 route=ledger-money
 *   client=sub:operator ip=172.19.0.1 ratelimit=money:limited upstream=-
 * </pre>
 *
 * The line is written when the response is committed, which happens however the request ends:
 * proxied, refused by the gateway (401, 429), answered by the fallback (503, 504), or turned into
 * an error page by Spring's error handler. {@code durationMs} is time to the response headers,
 * which for a proxy is the latency that matters. A request the client abandons before any
 * response gets {@code status=499}, the de facto code for "client closed request".
 *
 * <p>The query string is left out on purpose: it can carry cursors and identifiers. Credentials
 * appear only as the caller's bucket identity ({@code sub:<user>}, a credential hash, or an IP).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // just after RequestIdFilter
public class AccessLogFilter implements WebFilter {

    private static final Logger access = LoggerFactory.getLogger("gateway.access");

    private final CallerResolver callers;

    public AccessLogFilter(CallerResolver callers) {
        this.callers = callers;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        AtomicBoolean logged = new AtomicBoolean();
        exchange.getResponse().beforeCommit(() -> {
            if (logged.compareAndSet(false, true)) {
                log(exchange, exchange.getResponse().getStatusCode());
            }
            return Mono.empty();
        });
        return chain.filter(exchange).doFinally(signal -> {
            if (signal == SignalType.CANCEL && logged.compareAndSet(false, true)) {
                log(exchange, HttpStatusCode.valueOf(499));
            }
        });
    }

    private void log(ServerWebExchange exchange, HttpStatusCode status) {
        if (!access.isInfoEnabled()) {
            return;
        }
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - RequestIds.startNanos(exchange));
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        var caller = callers.resolve(exchange);
        access.info("requestId={} method={} path={} status={} durationMs={} route={} client={} ip={} ratelimit={} upstream={}",
                RequestIds.of(exchange),
                exchange.getRequest().getMethod().name(),
                RequestIds.originalPath(exchange),
                status == null ? 200 : status.value(),
                durationMs,
                route == null ? "-" : route.getId(),
                caller.clientId(),
                caller.ip(),
                orDash(exchange.getAttribute(RateLimitGatewayFilterFactory.OUTCOME_ATTRIBUTE)),
                orDash(exchange.getAttribute(UpstreamFallback.OUTCOME_ATTRIBUTE)));
    }

    private static String orDash(Object value) {
        return value == null ? "-" : value.toString();
    }
}
