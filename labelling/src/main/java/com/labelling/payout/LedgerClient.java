package com.labelling.payout;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Posts transfers to the ledger, service to service, as an OPERATOR. Every call reports a
 * {@link Result} rather than throwing, so the payout decides between paid, failed and try again.
 */
@Component
public class LedgerClient {

    /** How the labelling platform reaches the ledger (directly, not through the public gateway). */
    @ConfigurationProperties("labelling.ledger")
    public record Properties(
            @DefaultValue("http://localhost:8080") String baseUrl,
            @DefaultValue("operator") String username,
            @DefaultValue("operator") String password,
            @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("10s") Duration readTimeout) {}

    public sealed interface Result {
        /** Posted, or replayed for a key the ledger has seen: either way the money moved once. */
        record Posted(UUID transactionId) implements Result {}
        /** Refused for good, as asked (insufficient funds, unknown account, wrong currency). */
        record Refused(int status, String reason) implements Result {}
        /** Unknown or transient: send again, with the same key. */
        record Unavailable(String reason) implements Result {}
    }

    private static final Duration TOKEN_MARGIN = Duration.ofSeconds(60);

    private final RestClient http;
    private final Properties props;
    private final JsonMapper json;
    private final Clock clock;
    private volatile String token;
    private volatile Instant tokenExpires = Instant.EPOCH;

    public LedgerClient(Properties props, JsonMapper json, Clock clock) {
        HttpClient jdk = HttpClient.newBuilder().connectTimeout(props.connectTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(props.readTimeout());
        this.http = RestClient.builder().baseUrl(props.baseUrl()).requestFactory(factory).build();
        this.props = props;
        this.json = json;
        this.clock = clock;
    }

    /**
     * A two-leg transfer. {@code idempotencyKey} must be the same on every retry: if an earlier
     * try reached the ledger but its answer was lost, the ledger replays it instead of paying twice.
     */
    public Result transfer(UUID idempotencyKey, UUID debitAccountId, UUID creditAccountId, long amount, String currency,
            String referenceCode, String description) {
        JsonNode body = json.createObjectNode()
                .put("debitAccountId", debitAccountId.toString())
                .put("creditAccountId", creditAccountId.toString())
                .put("amountMinorUnits", amount)
                .put("currency", currency)
                .put("referenceCode", referenceCode)
                .put("description", description);
        try {
            record Response(int status, String body) {}
            Response res = http.post().uri("/api/v1/transfers")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                    .header("Idempotency-Key", idempotencyKey.toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json.writeValueAsString(body))
                    .exchange((req, r) -> new Response(r.getStatusCode().value(),
                            new String(r.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
            if (res.status() >= 200 && res.status() < 300) {
                return new Result.Posted(UUID.fromString(json.readTree(res.body()).get("id").asString()));
            }
            if (res.status() == 401) {
                token = null; // expired or rotated: sign in again next time
                return new Result.Unavailable("the ledger rejected the service token");
            }
            if (res.status() == 408 || res.status() == 429 || res.status() >= 500) {
                return new Result.Unavailable("the ledger answered " + res.status() + ": " + detail(res.body()));
            }
            return new Result.Refused(res.status(), detail(res.body()));
        } catch (ResourceAccessException e) {
            return new Result.Unavailable("the ledger is unreachable: " + e.getMostSpecificCause().getMessage());
        } catch (RuntimeException e) {
            // Signing in failed, or an unreadable answer: the transfer may or may not have happened.
            return new Result.Unavailable("calling the ledger failed: " + e.getMessage());
        }
    }

    private String token() {
        Instant now = clock.instant();
        if (token != null && now.isBefore(tokenExpires.minus(TOKEN_MARGIN))) {
            return token;
        }
        synchronized (this) {
            if (token == null || !now.isBefore(tokenExpires.minus(TOKEN_MARGIN))) {
                String basic = Base64.getEncoder().encodeToString((props.username() + ":" + props.password()).getBytes(StandardCharsets.UTF_8));
                JsonNode body = json.readTree(http.post().uri("/api/v1/auth/token")
                        .header(HttpHeaders.AUTHORIZATION, "Basic " + basic).retrieve().body(String.class));
                token = body.get("accessToken").asString();
                tokenExpires = now.plusSeconds(body.get("expiresIn").asLong());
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
}
