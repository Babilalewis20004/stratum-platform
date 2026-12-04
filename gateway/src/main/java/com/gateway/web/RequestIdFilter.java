package com.gateway.web;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Gives every request an ID, first thing. A well-formed {@code X-Request-Id} from the caller is
 * kept, so a client's own trace ID carries through; otherwise a fresh one is generated. The ID
 * is forwarded to the ledger, which logs it and includes it in its error bodies, and is returned
 * on every response, including those the gateway answers itself (429, 401, 503, 504).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String supplied = exchange.getRequest().getHeaders().getFirst(RequestIds.HEADER);
        String id = RequestIds.acceptable(supplied) ? supplied : RequestIds.generate();
        exchange.getAttributes().put(RequestIds.ATTRIBUTE, id);
        exchange.getAttributes().put(RequestIds.PATH_ATTRIBUTE, exchange.getRequest().getPath().value());
        exchange.getAttributes().put(RequestIds.START_ATTRIBUTE, System.nanoTime());

        // At commit time, so it replaces (not duplicates) the copy the ledger echoes back.
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set(RequestIds.HEADER, id);
            return Mono.empty();
        });

        ServerWebExchange forwarded = exchange.mutate()
                .request(r -> r.headers(h -> h.set(RequestIds.HEADER, id)))
                .build();
        return chain.filter(forwarded);
    }
}
