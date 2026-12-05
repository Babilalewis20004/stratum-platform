package com.labelling;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A small HTTP client for the integration tests. */
public class Api {

    public static final String ADMIN_TOKEN = "dev-only-admin-token-change-me";
    public static final String JWT_SECRET = "dev-only-secret-change-me-0123456789abcdef";

    public record Response(int status, JsonNode body, HttpResponse<String> raw) {
        public Response expect(int expected) {
            if (status != expected) {
                throw new AssertionError("expected " + expected + " but got " + status + ": " + raw.body());
            }
            return this;
        }
    }

    public record Labeller(UUID id, String key) {}

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();
    private final int port;

    public Api(int port) {
        this.port = port;
    }

    public static String token(String subject, List<String> roles, String issuer, String secret, Instant expires) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                    .subject(subject).issuer(issuer).claim("roles", roles)
                    .issueTime(new Date()).expirationTime(Date.from(expires)).build());
            jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String operatorToken(String subject) {
        return token(subject, List.of("OPERATOR"), "ledger", JWT_SECRET, Instant.now().plusSeconds(600));
    }

    public Response admin(String method, String path, String body) {
        return send(method, path, body, "application/json", "X-Admin-Token", ADMIN_TOKEN);
    }

    public Labeller labeller(String name) {
        JsonNode b = admin("POST", "/admin/labellers", "{\"name\": \"" + name + "\"}").expect(201).body();
        return new Labeller(UUID.fromString(b.get("id").asString()), b.get("apiKey").asString());
    }

    /** Creates a project and returns its id. */
    public UUID project(String name, String kind, List<String> labels, int overlap) {
        String body = json.createObjectNode().put("name", name).put("kind", kind).put("overlap", overlap)
                .set("labels", json.valueToTree(labels)).toString();
        return UUID.fromString(admin("POST", "/admin/projects", body).expect(201).body().get("id").asString());
    }

    public Response importItems(UUID project, String jsonl) {
        return send("POST", "/admin/projects/" + project + "/items", jsonl, "application/x-ndjson", "X-Admin-Token", ADMIN_TOKEN);
    }

    public Response next(UUID project, Labeller l) {
        return send("POST", "/api/v1/projects/" + project + "/tasks/next", null, null, "Authorization", "Bearer " + l.key());
    }

    public Response submit(JsonNode task, Labeller l, String annotation) {
        return submit(task.get("assignmentId").asString(), task.get("leaseToken").asString(), l, annotation);
    }

    public Response submit(String assignmentId, String leaseToken, Labeller l, String annotation) {
        return send("POST", "/api/v1/tasks/" + assignmentId + "/annotation",
                "{\"leaseToken\": \"" + leaseToken + "\", \"annotation\": " + annotation + "}", "application/json",
                "Authorization", "Bearer " + l.key());
    }

    public Response release(JsonNode task, Labeller l) {
        return send("POST", "/api/v1/tasks/" + task.get("assignmentId").asString() + "/release",
                "{\"leaseToken\": \"" + task.get("leaseToken").asString() + "\"}", "application/json",
                "Authorization", "Bearer " + l.key());
    }

    public Response send(String method, String path, String body, String contentType, String... headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null && contentType != null) {
            b.header("Content-Type", contentType);
        }
        if (headers.length > 0) {
            b.headers(headers);
        }
        try {
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            String type = res.headers().firstValue("Content-Type").orElse("");
            // JSON Lines are left to the test to read line by line.
            JsonNode node = res.body().isBlank() || type.startsWith("application/x-ndjson") ? null : json.readTree(res.body());
            return new Response(res.statusCode(), node, res);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
