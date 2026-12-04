package com.gateway;

import java.util.concurrent.atomic.AtomicInteger;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/** A stand-in for the ledger: answers every request with 200 JSON and counts what reached it. */
public final class StubLedger implements AutoCloseable {

    private final AtomicInteger hits = new AtomicInteger();
    private final DisposableServer server;

    public StubLedger() {
        server = HttpServer.create()
                .host("localhost")
                .port(0)
                .handle((req, res) -> {
                    hits.incrementAndGet();
                    return res.header("Content-Type", "application/json")
                            .sendString(Mono.just("{\"upstream\":\"ledger\",\"uri\":\"" + req.uri() + "\"}"));
                })
                .bindNow();
    }

    public String uri() {
        return "http://localhost:" + server.port();
    }

    public int hits() {
        return hits.get();
    }

    public void reset() {
        hits.set(0);
    }

    @Override
    public void close() {
        server.disposeNow();
    }
}
