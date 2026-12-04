package com.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * End-to-end over real HTTP (security, validation, problem details), using the JDK client
 * so the test doesn't depend on any particular JSON or test-client library. Also exports
 * the OpenAPI spec to backend/openapi.json so it can be committed and diffed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ApiIntegrationTest {

    private static final String OPERATOR = basic("operator", "operator");
    private static final String AUDITOR = basic("auditor", "auditor");
    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-f-]{36})\"");

    @Value("${local.server.port}")
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void createAccountsTransferAndRead() throws Exception {
        String cash = id(post("/api/v1/accounts", OPERATOR,
                "{\"ownerName\":\"Cash\",\"accountType\":\"ASSET\",\"currency\":\"GBP\"}"));
        String alice = id(post("/api/v1/accounts", OPERATOR,
                "{\"ownerName\":\"Alice\",\"accountType\":\"LIABILITY\",\"currency\":\"GBP\"}"));

        HttpResponse<String> transfer = post("/api/v1/transfers", OPERATOR, newKey(), """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinorUnits":1234,
                 "currency":"GBP","referenceCode":"DEP-API-1"}""".formatted(cash, alice));
        assertThat(transfer.statusCode()).isEqualTo(201);
        assertThat(transfer.headers().firstValue("Location")).hasValueSatisfying(l -> l.startsWith("/api/v1/transactions/"));

        HttpResponse<String> account = get("/api/v1/accounts/" + alice, AUDITOR);
        assertThat(account.statusCode()).isEqualTo(200);
        assertThat(account.body()).contains("\"balanceMinorUnits\":1234");

        HttpResponse<String> txn = get("/api/v1/transactions/" + id(transfer), AUDITOR);
        assertThat(txn.statusCode()).isEqualTo(200);
        assertThat(txn.body()).contains("\"DEBIT\"", "\"CREDIT\"");
    }

    @Test
    void overdraftReturnsProblemDetail() throws Exception {
        String a = id(post("/api/v1/accounts", OPERATOR,
                "{\"ownerName\":\"A\",\"accountType\":\"LIABILITY\",\"currency\":\"GBP\"}"));
        String b = id(post("/api/v1/accounts", OPERATOR,
                "{\"ownerName\":\"B\",\"accountType\":\"LIABILITY\",\"currency\":\"GBP\"}"));

        HttpResponse<String> res = post("/api/v1/transfers", OPERATOR, newKey(), """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinorUnits":1,
                 "currency":"GBP","referenceCode":"OD-1"}""".formatted(a, b));
        assertThat(res.statusCode()).isEqualTo(422);
        assertThat(res.headers().firstValue("Content-Type")).hasValueSatisfying(
                ct -> assertThat(ct).contains("application/problem+json"));
        assertThat(res.body()).contains("insufficient-funds");
    }

    @Test
    void transferRequiresIdempotencyKey() throws Exception {
        HttpResponse<String> res = post("/api/v1/transfers", OPERATOR, """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinorUnits":1,
                 "currency":"GBP","referenceCode":"NOKEY"}""".formatted(UUID.randomUUID(), UUID.randomUUID()));
        assertThat(res.statusCode()).isEqualTo(400);
        assertThat(res.body()).contains("Idempotency-Key");
    }

    @Test
    void retryWithSameKeyReplaysOriginalResponseWithoutPostingAgain() throws Exception {
        String cash = createAccount("Cash", "ASSET");
        String alice = createAccount("Alice", "LIABILITY");
        String key = newKey();
        String body = """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinorUnits":500,
                 "currency":"GBP","referenceCode":"RETRY-1"}""".formatted(cash, alice);

        HttpResponse<String> first = post("/api/v1/transfers", OPERATOR, key, body);
        HttpResponse<String> retry = post("/api/v1/transfers", OPERATOR, key, body);

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(first.headers().firstValue("Idempotent-Replayed")).hasValue("false");
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(id(retry)).isEqualTo(id(first));
        assertThat(get("/api/v1/accounts/" + alice, AUDITOR).body()).contains("\"balanceMinorUnits\":500");
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() throws Exception {
        String cash = createAccount("Cash", "ASSET");
        String alice = createAccount("Alice", "LIABILITY");
        String key = newKey();
        String template = """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinorUnits":%d,
                 "currency":"GBP","referenceCode":"MISMATCH-1"}""";

        assertThat(post("/api/v1/transfers", OPERATOR, key, template.formatted(cash, alice, 100)).statusCode())
                .isEqualTo(201);
        HttpResponse<String> res = post("/api/v1/transfers", OPERATOR, key, template.formatted(cash, alice, 999));
        assertThat(res.statusCode()).isEqualTo(422);
        assertThat(res.body()).contains("idempotency-key-reused");
    }

    @Test
    void reverseOverHttp() throws Exception {
        String cash = createAccount("Cash", "ASSET");
        String alice = createAccount("Alice", "LIABILITY");
        String txId = id(post("/api/v1/transfers", OPERATOR, newKey(), """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinorUnits":700,
                 "currency":"GBP","referenceCode":"TO-REVERSE"}""".formatted(cash, alice)));

        HttpResponse<String> rev = post("/api/v1/transactions/" + txId + "/reversals", OPERATOR, newKey(), "");
        assertThat(rev.statusCode()).isEqualTo(201);
        assertThat(rev.body()).contains("\"reversesTransactionId\":\"" + txId + "\"", "REV-TO-REVERSE");

        assertThat(get("/api/v1/transactions/" + txId, AUDITOR).body()).contains("\"status\":\"REVERSED\"");
        assertThat(get("/api/v1/accounts/" + alice, AUDITOR).body()).contains("\"balanceMinorUnits\":0");

        HttpResponse<String> again = post("/api/v1/transactions/" + txId + "/reversals", OPERATOR, newKey(), "");
        assertThat(again.statusCode()).isEqualTo(409);
    }

    @Test
    void validationErrorsReturn400() throws Exception {
        HttpResponse<String> res = post("/api/v1/accounts", OPERATOR,
                "{\"ownerName\":\"\",\"accountType\":\"ASSET\",\"currency\":\"gbp\"}");
        assertThat(res.statusCode()).isEqualTo(400);
    }

    @Test
    void unknownAccountReturns404() throws Exception {
        assertThat(get("/api/v1/accounts/00000000-0000-0000-0000-000000000000", AUDITOR).statusCode())
                .isEqualTo(404);
    }

    @Test
    void requestIdsAreKeptOrGeneratedEchoedAndQuotedInProblems() throws Exception {
        HttpResponse<String> generated = get("/api/v1/accounts/00000000-0000-0000-0000-000000000000", AUDITOR);
        String id = generated.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(id).matches("[0-9a-f-]{36}");
        assertThat(generated.body()).contains("\"requestId\":\"" + id + "\"");

        HttpRequest.Builder fromGateway = HttpRequest.newBuilder(uri("/api/v1/accounts/00000000-0000-0000-0000-000000000000"))
                .header("Authorization", AUDITOR).header("X-Request-Id", "gw-trace.7");
        HttpResponse<String> kept = http.send(fromGateway.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(kept.headers().firstValue("X-Request-Id")).hasValue("gw-trace.7");
        assertThat(kept.body()).contains("\"requestId\":\"gw-trace.7\"");

        HttpRequest.Builder forged = HttpRequest.newBuilder(uri("/api/v1/accounts"))
                .header("X-Request-Id", "\"},\"injected\":\"x");
        HttpResponse<String> unauthorized = http.send(forged.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        String replaced = unauthorized.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(replaced).matches("[0-9a-f-]{36}");
        assertThat(unauthorized.body()).contains("\"requestId\":\"" + replaced + "\"").doesNotContain("injected");
    }

    @Test
    void securityRules() throws Exception {
        assertThat(get("/api/v1/accounts/00000000-0000-0000-0000-000000000000", null).statusCode()).isEqualTo(401);
        assertThat(post("/api/v1/accounts", AUDITOR,
                "{\"ownerName\":\"X\",\"accountType\":\"ASSET\",\"currency\":\"GBP\"}").statusCode()).isEqualTo(403);
        assertThat(get("/actuator/health", null).statusCode()).isEqualTo(200);
    }

    @Test
    void exportsOpenApiSpec() throws Exception {
        HttpResponse<String> res = get("/v3/api-docs", null);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("/api/v1/transfers", "/api/v1/accounts");
        Files.writeString(Path.of("openapi.json"), res.body(), StandardCharsets.UTF_8);
    }

    private HttpResponse<String> post(String path, String auth, String json) throws IOException, InterruptedException {
        return post(path, auth, null, json);
    }

    private HttpResponse<String> post(String path, String auth, String idempotencyKey, String json)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (auth != null) {
            b.header("Authorization", auth);
        }
        if (idempotencyKey != null) {
            b.header("Idempotency-Key", idempotencyKey);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String createAccount(String owner, String type) throws IOException, InterruptedException {
        return id(post("/api/v1/accounts", OPERATOR,
                "{\"ownerName\":\"%s\",\"accountType\":\"%s\",\"currency\":\"GBP\"}".formatted(owner, type)));
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private HttpResponse<String> get(String path, String auth) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).GET();
        if (auth != null) {
            b.header("Authorization", auth);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static String id(HttpResponse<String> res) {
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        Matcher m = ID.matcher(res.body());
        assertThat(m.find()).as(res.body()).isTrue();
        return m.group(1);
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }
}
