package com.gateway.web;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes the gateway's own error responses as RFC 9457 problem JSON, in the ledger's format
 * (same type URIs), so clients can't tell, and needn't care, which tier answered. Each carries
 * the request ID for support.
 */
@Component
public class Problems {

    public static final String TYPE_BASE = "https://ledger.example/problems/";

    private final JsonMapper json;

    public Problems(JsonMapper json) {
        this.json = json;
    }

    public Mono<Void> write(ServerWebExchange exchange, HttpStatus status, String type, String title,
            String detail, String instance) {
        byte[] body = json.writeValueAsString(body(exchange, status, type, title, detail, instance))
                .getBytes(StandardCharsets.UTF_8);
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        response.getHeaders().setContentLength(body.length);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    /**
     * The problem body, for handlers that build their own response.
     *
     * @param instance the path to report: the original request path, even when answering from
     *                 a forwarded fallback
     */
    public Map<String, Object> body(ServerWebExchange exchange, HttpStatus status, String type, String title,
            String detail, String instance) {
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", TYPE_BASE + type);
        problem.put("title", title);
        problem.put("status", status.value());
        problem.put("detail", detail);
        problem.put("instance", instance);
        String requestId = RequestIds.of(exchange);
        if (requestId != null) {
            problem.put("requestId", requestId);
        }
        return problem;
    }

    public Mono<Void> write(ServerWebExchange exchange, HttpStatus status, String type, String title, String detail) {
        return write(exchange, status, type, title, detail, RequestIds.originalPath(exchange));
    }
}
