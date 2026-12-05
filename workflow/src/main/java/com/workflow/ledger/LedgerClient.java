package com.workflow.ledger;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The ledger operations workflows use. Every call reports a {@link Result} instead of throwing,
 * so the step decides between done, retry and fail.
 */
@Component
public class LedgerClient {

    public sealed interface Result {
        /** The ledger posted the transaction (or replayed it, for a repeated idempotency key). */
        record Posted(UUID transactionId) implements Result {}
        /** A reversal whose transaction someone else had already reversed: the goal is met, but not by this call. */
        record AlreadyReversed() implements Result {}
        /** The ledger refused for good (insufficient funds, not found, not reversible). */
        record Refused(int status, String reason) implements Result {}
        /** Worth retrying: the ledger is down, slow, overloaded or the token expired. */
        record Unavailable(String reason, Duration retryAfter) implements Result {}
    }

    private static final Logger log = LoggerFactory.getLogger(LedgerClient.class);
    /** Refresh the token this long before it expires. */
    private static final Duration TOKEN_MARGIN = Duration.ofSeconds(60);

    private final RestClient http;
    private final LedgerProperties props;
    private final JsonMapper json;
    private final Clock clock;
    private volatile String token;
    private volatile Instant tokenExpires = Instant.EPOCH;

    private final com.workflow.metrics.WorkflowMetrics metrics;

    public LedgerClient(LedgerProperties props, JsonMapper json, Clock clock, com.workflow.metrics.WorkflowMetrics metrics) {
        this.metrics = metrics;
        HttpClient jdk = HttpClient.newBuilder().connectTimeout(props.connectTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(props.readTimeout());
        this.http = RestClient.builder().baseUrl(props.baseUrl()).requestFactory(factory).build();
        this.props = props;
        this.json = json;
        this.clock = clock;
    }

    /**
     * Reverses a posted transaction. {@code idempotencyKey} must be the same on every retry of
     * the same step: if an earlier try reached the ledger but its response was lost, the ledger
     * replays that result instead of reversing twice.
     */
    public Result reverse(UUID transactionId, UUID idempotencyKey, String referenceCode, String description) {
        return timed("reverse", () -> post("/api/v1/transactions/" + transactionId + "/reversals", idempotencyKey,
                json.createObjectNode().put("referenceCode", referenceCode).put("description", description),
                () -> "REVERSED".equals(transactionStatus(transactionId))));
    }

    private Result timed(String operation, java.util.function.Supplier<Result> call) {
        long started = System.nanoTime();
        Result r = call.get();
        String result = switch (r) {
            case Result.Posted p -> "posted";
            case Result.AlreadyReversed a -> "already_reversed";
            case Result.Refused f -> "refused";
            case Result.Unavailable u -> "unavailable";
        };
        metrics.ledgerCall(operation, result, Duration.ofNanos(System.nanoTime() - started));
        return r;
    }

    /**
     * Posts a two-leg transfer. As with reversals, {@code idempotencyKey} must be the same on every
     * retry, so a transfer whose response was lost is replayed, not posted twice.
     */
    public Result transfer(UUID idempotencyKey, UUID debitAccountId, UUID creditAccountId, long amountMinorUnits,
            String currency, String referenceCode, String description) {
        return timed("transfer", () -> post("/api/v1/transfers", idempotencyKey, json.createObjectNode()
                .put("debitAccountId", debitAccountId.toString())
                .put("creditAccountId", creditAccountId.toString())
                .put("amountMinorUnits", amountMinorUnits)
                .put("currency", currency)
                .put("referenceCode", referenceCode)
                .put("description", description), () -> false));
    }

    /** {@code goalMet}: on a 409, whether what the call wanted is true anyway. */
    private Result post(String uri, UUID idempotencyKey, JsonNode body, java.util.function.BooleanSupplier goalMet) {
        try {
            var res = http.post().uri(uri)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                    .header("Idempotency-Key", idempotencyKey.toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json.writeValueAsString(body))
                    .exchange((req, response) -> new Response(response.getStatusCode(),
                            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8),
                            response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)), true);
            int status = res.status().value();
            if (res.status().is2xxSuccessful()) {
                return new Result.Posted(UUID.fromString(json.readTree(res.body()).get("id").asString()));
            }
            if (status == 409) {
                // A reversal: either already reversed (goal met) or not reversible. Ask the ledger which.
                return goalMet.getAsBoolean() ? new Result.AlreadyReversed() : new Result.Refused(status, detail(res.body()));
            }
            if (status == 401) {
                token = null; // expired or rotated secret: sign in again next try
                return new Result.Unavailable("ledger rejected the service token", Duration.ZERO);
            }
            if (status == 429 || status == 408 || status >= 500) {
                return new Result.Unavailable("ledger answered " + status + ": " + detail(res.body()),
                        retryAfter(res.retryAfter()));
            }
            return new Result.Refused(status, detail(res.body()));
        } catch (ResourceAccessException e) {
            return new Result.Unavailable("ledger unreachable: " + e.getMostSpecificCause().getMessage(), null);
        }
    }

    private String transactionStatus(UUID id) {
        JsonNode tx = json.readTree(http.get().uri("/api/v1/transactions/{id}", id)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                .retrieve().body(String.class));
        return tx.get("status").asString();
    }

    private String token() {
        Instant now = clock.instant();
        if (token != null && now.isBefore(tokenExpires.minus(TOKEN_MARGIN))) {
            return token;
        }
        synchronized (this) {
            if (token == null || !now.isBefore(tokenExpires.minus(TOKEN_MARGIN))) {
                String basic = Base64.getEncoder().encodeToString(
                        (props.username() + ":" + props.password()).getBytes(StandardCharsets.UTF_8));
                JsonNode body = json.readTree(http.post().uri("/api/v1/auth/token")
                        .header(HttpHeaders.AUTHORIZATION, "Basic " + basic)
                        .retrieve().body(String.class));
                token = body.get("accessToken").asString();
                tokenExpires = now.plusSeconds(body.get("expiresIn").asLong());
                log.info("Signed in to the ledger as '{}' until {}", props.username(), tokenExpires);
            }
            return token;
        }
    }

    private String detail(String body) {
        try {
            JsonNode n = json.readTree(body);
            return n.has("detail") ? n.get("detail").asString() : body;
        } catch (RuntimeException e) {
            return body.length() > 200 ? body.substring(0, 200) : body;
        }
    }

    private static Duration retryAfter(String header) {
        try {
            return header == null ? null : Duration.ofSeconds(Long.parseLong(header.trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record Response(HttpStatusCode status, String body, String retryAfter) {}
}
