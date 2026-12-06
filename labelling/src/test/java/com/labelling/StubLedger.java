package com.labelling;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Just enough of the ledger for payouts: sign-in and transfers. Like the real ledger, a repeated
 * Idempotency-Key replays the first transaction instead of posting another. Replies can be
 * scripted per funding (debit) account: an error, or a transfer that posts but whose answer is lost.
 */
public class StubLedger implements AutoCloseable {

    /** A call, and the transaction it posted or replayed (null when the reply was a scripted error). */
    public record Transfer(UUID debitAccountId, UUID creditAccountId, long amount, String idempotencyKey, UUID transactionId) {}

    public sealed interface Reply {
        /** Answer with this status and nothing posted. */
        record Error(int status) implements Reply {}
        /** Post the transfer, then answer 500 as if the response were lost on the way back. */
        record PostedButLost() implements Reply {}
    }

    private final HttpServer server;
    private final List<Transfer> transfers = new CopyOnWriteArrayList<>();
    private final Map<UUID, Deque<Reply>> scripts = new ConcurrentHashMap<>();
    private final Map<String, UUID> posted = new ConcurrentHashMap<>();

    public StubLedger() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/api/v1/auth/token", ex -> send(ex, 200, "{\"accessToken\": \"stub\", \"expiresIn\": 3600}"));
        server.createContext("/api/v1/transfers", this::transfer);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8));
        server.start();
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    public void script(UUID debitAccountId, Reply... replies) {
        scripts.put(debitAccountId, new ArrayDeque<>(List.of(replies)));
    }

    public List<Transfer> from(UUID debitAccountId) {
        return transfers.stream().filter(t -> t.debitAccountId().equals(debitAccountId)).toList();
    }

    /** Distinct transactions actually posted from this account: the money that moved. */
    public long postedFrom(UUID debitAccountId) {
        return from(debitAccountId).stream().map(Transfer::transactionId).filter(java.util.Objects::nonNull).distinct().count();
    }

    private void transfer(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        UUID debit = UUID.fromString(field(body, "debitAccountId"));
        UUID credit = UUID.fromString(field(body, "creditAccountId"));
        long amount = Long.parseLong(field(body, "amountMinorUnits"));
        Deque<Reply> script = scripts.get(debit);
        Reply reply = script == null ? null : script.poll();
        if (reply instanceof Reply.Error(int status)) {
            transfers.add(new Transfer(debit, credit, amount, key, null));
            send(ex, status, "{\"detail\": \"stubbed " + status + "\"}");
            return;
        }
        UUID tx = posted.computeIfAbsent(key, k -> UUID.randomUUID());
        transfers.add(new Transfer(debit, credit, amount, key, tx));
        if (reply instanceof Reply.PostedButLost) {
            send(ex, 500, "{\"detail\": \"connection reset\"}");
            return;
        }
        send(ex, 201, "{\"id\": \"" + tx + "\", \"status\": \"POSTED\"}");
    }

    private static String field(String body, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"?([^\",}]+)").matcher(body);
        if (!m.find()) {
            throw new IllegalArgumentException("no " + name + " in " + body);
        }
        return m.group(1);
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", status >= 400 ? "application/problem+json" : "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
