package com.workflow;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A small HTTP client for the integration tests. */
public class Api {

    public static final String ADMIN_TOKEN = "dev-only-admin-token-change-me";
    public record Response(int status, JsonNode body, HttpResponse<String> raw) {}

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();
    private final int port;

    public Api(int port) {
        this.port = port;
    }

    /** Creates a tenant and returns its API key. */
    public String tenant(String name) {
        Response r = send("POST", "/admin/tenants", "{\"name\": \"" + name + "\"}", "X-Admin-Token", ADMIN_TOKEN);
        if (r.status() != 201) {
            throw new IllegalStateException("tenant creation failed: " + r.status() + " " + r.raw().body());
        }
        return r.body().get("apiKey").asString();
    }

    public Response get(String path, String apiKey) {
        return send("GET", path, null, "Authorization", "Bearer " + apiKey);
    }

    public Response post(String path, String body, String apiKey) {
        return send("POST", path, body, "Authorization", "Bearer " + apiKey);
    }

    public Response send(String method, String path, String body, String... headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        if (headers.length > 0) {
            b.headers(headers);
        }
        try {
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode node = res.body().isBlank() ? null : json.readTree(res.body());
            return new Response(res.statusCode(), node, res);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
