package com.workflow;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Just enough of the ledger's API for the engine: sign-in, transfers, reversals and reading a
 * transaction's status. Responses can be scripted (503 twice, then 200, ...). Like the real
 * ledger, a repeated idempotency key replays the first result.
 */
public class StubLedger implements AutoCloseable {

    public record Call(UUID transactionId, String idempotencyKey, String authorization, String body) {}
    public record Reply(int status, String body, Map<String, String> headers) {
        public static Reply of(int status) {
            return new Reply(status, "{\"detail\": \"stubbed " + status + "\"}", Map.of());
        }
    }

    private final HttpServer server;
    private final List<Call> reversals = new CopyOnWriteArrayList<>();
    private final Map<UUID, Deque<Reply>> scripts = new ConcurrentHashMap<>();
    private final Map<UUID, String> statuses = new ConcurrentHashMap<>();
    private final Map<String, UUID> replays = new ConcurrentHashMap<>();
    private volatile int tokensIssued;

    public StubLedger() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/api/v1/auth/token", ex -> {
            tokensIssued++;
            send(ex, 200, "{\"accessToken\": \"stub-token\", \"expiresIn\": 3600, \"roles\": [\"OPERATOR\"]}", Map.of());
        });
        server.createContext("/api/v1/transactions/", this::transactions);
        server.createContext("/api/v1/transfers", this::transfers);
        server.start();
    }

    /** A transfer the engine posted: who it debited, and the transaction the stub created (or replayed). */
    public record Transfer(UUID debitAccountId, String idempotencyKey, String body, UUID transactionId) {}

    private final List<Transfer> transfers = new CopyOnWriteArrayList<>();
    private final Map<UUID, Deque<Reply>> transferScripts = new ConcurrentHashMap<>();
    private final Map<String, UUID> transferReplays = new ConcurrentHashMap<>();

    /** The next replies for transfers debiting this account, in order; after them, 201. */
    public void scriptTransfers(UUID debitAccountId, Reply... replies) {
        transferScripts.put(debitAccountId, new ArrayDeque<>(List.of(replies)));
    }

    /** Every call debiting this account, replays included. */
    public List<Transfer> transfersFrom(UUID debitAccountId) {
        return transfers.stream().filter(t -> t.debitAccountId().equals(debitAccountId)).toList();
    }

    private void transfers(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"debitAccountId\":\"([^\"]+)\"").matcher(body);
        UUID debit = m.find() ? UUID.fromString(m.group(1)) : null;
        Deque<Reply> script = debit == null ? null : transferScripts.get(debit);
        Reply reply = script == null ? null : script.poll();
        if (reply != null) {
            transfers.add(new Transfer(debit, key, body, null));
            send(ex, reply.status(), reply.body(), reply.headers());
            return;
        }
        // Like the ledger: the same key replays the same transaction.
        UUID tx = transferReplays.computeIfAbsent(key, k -> UUID.randomUUID());
        transfers.add(new Transfer(debit, key, body, tx));
        send(ex, 201, "{\"id\": \"" + tx + "\", \"status\": \"POSTED\"}", Map.of());
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** The next replies for reversals of this transaction, in order; after them, 200. */
    public void script(UUID transactionId, Reply... replies) {
        scripts.put(transactionId, new ArrayDeque<>(List.of(replies)));
    }

    public void status(UUID transactionId, String status) {
        statuses.put(transactionId, status);
    }

    public List<Call> reversalsOf(UUID transactionId) {
        return reversals.stream().filter(c -> c.transactionId().equals(transactionId)).toList();
    }

    public int tokensIssued() {
        return tokensIssued;
    }

    private void transactions(HttpExchange ex) throws IOException {
        String[] parts = ex.getRequestURI().getPath().split("/"); // ["", api, v1, transactions, {id}, reversals?]
        UUID id = UUID.fromString(parts[4]);
        if (ex.getRequestMethod().equals("GET")) {
            send(ex, 200, "{\"id\": \"" + id + "\", \"status\": \"" + statuses.getOrDefault(id, "POSTED") + "\"}", Map.of());
            return;
        }
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        reversals.add(new Call(id, key, ex.getRequestHeaders().getFirst("Authorization"),
                new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        Deque<Reply> script = scripts.get(id);
        Reply reply = script == null ? null : script.poll();
        if (reply != null) {
            send(ex, reply.status(), reply.body(), reply.headers());
            return;
        }
        // Like the ledger: the same key replays the same reversal.
        UUID reversal = replays.computeIfAbsent(key, k -> UUID.randomUUID());
        send(ex, 200, "{\"id\": \"" + reversal + "\", \"status\": \"POSTED\", \"reversesTransactionId\": \"" + id + "\"}", Map.of());
    }

    private static void send(HttpExchange ex, int status, String body, Map<String, String> headers) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", status >= 400 ? "application/problem+json" : "application/json");
        headers.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
