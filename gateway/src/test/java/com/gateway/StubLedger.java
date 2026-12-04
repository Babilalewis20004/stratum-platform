package com.gateway;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import io.netty.handler.codec.http.HttpHeaders;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * A stand-in for the ledger. By default it answers every request with 200 JSON; tests can make
 * it slow or failing. It counts what reached it and remembers the last request's headers.
 */
public final class StubLedger implements AutoCloseable {

    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicReference<HttpHeaders> lastHeaders = new AtomicReference<>();
    private volatile int status = 200;
    private volatile Duration delay = Duration.ZERO;
    private final Map<String, Integer> hitsByPath = new ConcurrentHashMap<>();
    private final DisposableServer server;

    public StubLedger() {
        server = HttpServer.create()
                .host("localhost")
                .port(0)
                .handle((req, res) -> {
                    hits.incrementAndGet();
                    hitsByPath.merge(req.path(), 1, Integer::sum);
                    lastHeaders.set(req.requestHeaders().copy());
                    int s = status;
                    Duration d = delay;
                    String body = s >= 400
                            ? "{\"type\":\"https://ledger.example/problems/stub-" + s + "\",\"status\":" + s + "}"
                            : "{\"upstream\":\"ledger\",\"uri\":\"" + req.uri() + "\"}";
                    // Echo the request ID like the real ledger does.
                    String requestId = req.requestHeaders().get("X-Request-Id");
                    return Mono.delay(d).then(Mono.defer(() -> {
                        var out = res.status(s).header("Content-Type", s >= 400 ? "application/problem+json" : "application/json");
                        if (requestId != null) {
                            out = out.header("X-Request-Id", requestId);
                        }
                        return out.sendString(Mono.just(body)).then();
                    }));
                })
                .bindNow();
    }

    public String uri() {
        return "http://localhost:" + server.port();
    }

    public int hits() {
        return hits.get();
    }

    public int hits(String path) {
        return hitsByPath.getOrDefault(path, 0);
    }

    public HttpHeaders lastHeaders() {
        return lastHeaders.get();
    }

    /** Every later request is answered with this status (after {@link #slow} delay, if any). */
    public StubLedger respond(int status) {
        this.status = status;
        return this;
    }

    public StubLedger slow(Duration delay) {
        this.delay = delay;
        return this;
    }

    public void reset() {
        hits.set(0);
        hitsByPath.clear();
        lastHeaders.set(null);
        status = 200;
        delay = Duration.ZERO;
    }

    @Override
    public void close() {
        server.disposeNow();
    }
}
