package com.ledger.idempotency;

import com.ledger.common.LedgerExceptions.IdempotencyKeyReusedException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exactly-once execution of a money-moving operation per (client, Idempotency-Key).
 *
 * <p>Must run inside the caller's transaction ({@link Propagation#MANDATORY}): the key row is
 * claimed with {@code INSERT ... ON CONFLICT DO NOTHING} in the same DB transaction as the
 * posting, so:
 * <ul>
 *   <li>a successful posting and its stored response commit atomically;</li>
 *   <li>if the posting fails, the claim rolls back too and a retry re-executes;</li>
 *   <li>a concurrent duplicate blocks on the unique index until the first commits, then
 *       sees the stored response and replays it (no "in progress" state, no lost update).</li>
 * </ul>
 */
@Service
public class IdempotencyService {

    public record Result<T>(T body, int status, boolean replayed) {
    }

    /** What an executed operation returns: the response body, HTTP status and (optional) journal transaction. */
    public record Outcome<T>(T body, int status, UUID transactionId) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public IdempotencyService(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public <T> Result<T> execute(String clientId, String key, String canonicalRequest, Class<T> bodyType,
                                 Supplier<Outcome<T>> operation) {
        String hash = sha256(canonicalRequest);

        int claimed = jdbc.sql("""
                        insert into idempotency_keys (client_id, idempotency_key, request_hash)
                        values (?, ?, ?)
                        on conflict (client_id, idempotency_key) do nothing""")
                .params(clientId, key, hash)
                .update();

        if (claimed == 0) {
            return replay(clientId, key, hash, bodyType);
        }

        Outcome<T> outcome = operation.get();
        jdbc.sql("""
                        update idempotency_keys
                           set response_status = ?, response_body = ?, transaction_id = ?
                         where client_id = ? and idempotency_key = ?""")
                .params(outcome.status(), json.writeValueAsString(outcome.body()), outcome.transactionId(),
                        clientId, key)
                .update();
        return new Result<>(outcome.body(), outcome.status(), false);
    }

    private <T> Result<T> replay(String clientId, String key, String hash, Class<T> bodyType) {
        record Stored(String requestHash, int responseStatus, String responseBody) {
        }
        // The conflicting row is committed (ON CONFLICT waited for it), so it always has a response.
        Stored stored = jdbc.sql("""
                        select request_hash, response_status, response_body
                          from idempotency_keys
                         where client_id = ? and idempotency_key = ?""")
                .params(clientId, key)
                .query(Stored.class)
                .single();
        if (!stored.requestHash().equals(hash)) {
            throw new IdempotencyKeyReusedException(
                    "Idempotency-Key '" + key + "' was already used with a different request");
        }
        return new Result<>(json.readValue(stored.responseBody(), bodyType), stored.responseStatus(), true);
    }

    static String sha256(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Joins request fields into an unambiguous canonical string for hashing. */
    public static String canonical(String operation, Object... fields) {
        StringBuilder sb = new StringBuilder(operation);
        for (Object f : fields) {
            sb.append('|');
            if (f == null) {
                sb.append('~');   // can't collide: real values always start with a digit
            } else {
                String v = f.toString();
                sb.append(v.length()).append(':').append(v);   // length-prefixed: no delimiter ambiguity
            }
        }
        return sb.toString();
    }
}
