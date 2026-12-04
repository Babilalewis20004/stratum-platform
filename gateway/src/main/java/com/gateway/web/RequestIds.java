package com.gateway.web;

import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.web.server.ServerWebExchange;

/** The request-ID convention shared by the gateway and the ledger. */
public final class RequestIds {

    public static final String HEADER = "X-Request-Id";
    static final String ATTRIBUTE = RequestIds.class.getName();
    static final String PATH_ATTRIBUTE = RequestIds.class.getName() + ".path";
    static final String START_ATTRIBUTE = RequestIds.class.getName() + ".start";

    /**
     * What a caller may supply: short and log-safe. Anything else (too long, spaces, newlines that
     * could forge log lines) is replaced with a fresh ID.
     */
    private static final Pattern ACCEPTED = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private RequestIds() {}

    public static boolean acceptable(String candidate) {
        return candidate != null && ACCEPTED.matcher(candidate).matches();
    }

    public static String generate() {
        return UUID.randomUUID().toString();
    }

    /**
     * The path the client asked for, recorded before any routing. A circuit-breaker fallback is
     * served by forwarding, which rewrites the request path; responses and logs should still
     * name the original.
     */
    public static String originalPath(ServerWebExchange exchange) {
        String path = exchange.getAttribute(PATH_ATTRIBUTE);
        return path != null ? path : exchange.getRequest().getPath().value();
    }

    /** {@link System#nanoTime()} when the request arrived. */
    static long startNanos(ServerWebExchange exchange) {
        Long start = exchange.getAttribute(START_ATTRIBUTE);
        return start != null ? start : System.nanoTime();
    }

    /** The ID assigned to this exchange by {@link RequestIdFilter}, or {@code null} before it ran. */
    public static String of(ServerWebExchange exchange) {
        return exchange.getAttribute(ATTRIBUTE);
    }
}
