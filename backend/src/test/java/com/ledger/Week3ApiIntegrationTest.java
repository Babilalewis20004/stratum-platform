package com.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledger.reconciliation.WebhookController;
import com.ledger.reconciliation.WebhookVerifier;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Week 3 over real HTTP: tokens, role separation, webhooks, CSV upload and pagination. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class Week3ApiIntegrationTest {

    private static final String OPERATOR = basic("operator", "operator");
    private static final String RECONCILER = basic("reconciler", "reconciler");
    private static final String AUDITOR = basic("auditor", "auditor");
    private static final String WEBHOOK_SECRET = "dev-webhook-secret";

    @Value("${local.server.port}")
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    // --- auth ----------------------------------------------------------------------------

    @Test
    void basicCredentialsCanBeExchangedForABearerToken() throws Exception {
        HttpResponse<String> token = send("POST", "/api/v1/auth/token", AUDITOR, null, null);
        assertThat(token.statusCode()).isEqualTo(200);
        assertThat(token.body()).contains("\"tokenType\":\"Bearer\"", "\"roles\":[\"AUDITOR\"]");
        String bearer = "Bearer " + field(token.body(), "accessToken");

        assertThat(send("GET", "/api/v1/accounts?limit=1", bearer, null, null).statusCode()).isEqualTo(200);
        // The token carries AUDITOR only: still no writes.
        assertThat(send("POST", "/api/v1/accounts", bearer, "application/json",
                "{\"ownerName\":\"X\",\"accountType\":\"ASSET\",\"currency\":\"GBP\"}").statusCode()).isEqualTo(403);
    }

    @Test
    void wrongPasswordNeverTriggersTheBrowsersBasicAuthPopup() throws Exception {
        for (HttpResponse<String> res : List.of(
                send("POST", "/api/v1/auth/token", basic("operator", "wrong"), null, null),
                send("GET", "/api/v1/accounts", null, null, null))) {
            assertThat(res.statusCode()).isEqualTo(401);
            assertThat(res.headers().allValues("WWW-Authenticate")).noneMatch(v -> v.startsWith("Basic"));
            assertThat(res.headers().firstValue("Content-Type")).hasValueSatisfying(
                    ct -> assertThat(ct).contains("application/problem+json"));
        }
    }

    @Test
    void forgedOrBadCredentialsAreRejected() throws Exception {
        assertThat(send("GET", "/api/v1/accounts", "Bearer not.a.jwt", null, null).statusCode()).isEqualTo(401);
        assertThat(send("POST", "/api/v1/auth/token", basic("operator", "wrong"), null, null).statusCode())
                .isEqualTo(401);
        assertThat(send("POST", "/api/v1/auth/token", null, null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void rolesSeparateMovingMoneyFromSigningOffReconciliation() throws Exception {
        String transfer = """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinorUnits":1,"currency":"GBP","referenceCode":"R"}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID());
        HttpRequest reconcilerTransfer = request("POST", "/api/v1/transfers", RECONCILER, "application/json", transfer)
                .header("Idempotency-Key", UUID.randomUUID().toString()).build();
        assertThat(http.send(reconcilerTransfer, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(send("POST", "/api/v1/reconciliation/runs", OPERATOR, null, null).statusCode()).isEqualTo(403);
        assertThat(send("POST", "/api/v1/reconciliation/runs", AUDITOR, null, null).statusCode()).isEqualTo(403);
        assertThat(send("POST", "/api/v1/reconciliation/runs", RECONCILER, null, null).statusCode()).isEqualTo(200);
    }

    // --- reconciliation end to end ---------------------------------------------------------

    @Test
    void csvUploadImportsAndMatchesAgainstTheLedger() throws Exception {
        String cash = createAccount("Cash", "ASSET");
        String alice = createAccount("Alice", "LIABILITY");
        long amount = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
        String ref = "CSV-" + UUID.randomUUID().toString().substring(0, 8);
        String txId = id(transfer(cash, alice, amount, ref));

        String csv = "external_reference,ledger_reference,currency,amount_minor_units,settlement_date\n"
                + "BANK-" + UUID.randomUUID() + "," + ref + ",GBP," + amount + "," + LocalDate.now(ZoneOffset.UTC) + "\n"
                + "BANK-" + UUID.randomUUID() + ",,GBP,not-a-number,2026-12-01\n";
        HttpResponse<String> res = multipart("/api/v1/settlements/imports?source=HTTP_BANK", RECONCILER, "bank.csv", csv);

        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        assertThat(res.body()).contains("\"acceptedRows\":1", "\"rejectedRows\":1", "\"matchedByReference\":");

        HttpResponse<String> matched = send("GET", "/api/v1/settlements?status=MATCHED&limit=200", AUDITOR, null, null);
        assertThat(matched.body()).contains("\"matchedTransactionId\":\"" + txId + "\"");

        assertThat(multipart("/api/v1/settlements/imports?source=HTTP_BANK", OPERATOR, "bank.csv", csv).statusCode())
                .isEqualTo(403);
    }

    @Test
    void signedWebhookIsAcceptedOnceAndReDeliveryIsAcknowledged() throws Exception {
        String body = """
                {"externalReference":"WH-%s","currency":"GBP","amountMinorUnits":4321,"settlementDate":"2026-12-01"}"""
                .formatted(UUID.randomUUID());

        HttpResponse<String> first = webhook("DEMO_BANK", body, WEBHOOK_SECRET);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        assertThat(first.body()).contains("\"duplicate\":false");

        HttpResponse<String> again = webhook("DEMO_BANK", body, WEBHOOK_SECRET);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.body()).contains("\"duplicate\":true");
        assertThat(field(again.body(), "settlementId")).isEqualTo(field(first.body(), "settlementId"));
    }

    @Test
    void webhookWithBadSignatureIsRejectedWithoutDetail() throws Exception {
        String body = "{\"externalReference\":\"WH-BAD\",\"currency\":\"GBP\",\"amountMinorUnits\":1,\"settlementDate\":\"2026-12-01\"}";
        HttpResponse<String> res = webhook("DEMO_BANK", body, "wrong-secret");
        assertThat(res.statusCode()).isEqualTo(401);
        assertThat(res.body()).contains("signature verification failed").doesNotContain("mismatch");

        assertThat(webhook("UNKNOWN_BANK", body, WEBHOOK_SECRET).statusCode()).isEqualTo(401);
    }

    @Test
    void webhookWithChangedDetailsForSameReferenceIsAConflict() throws Exception {
        String ref = "WH-" + UUID.randomUUID();
        String template = "{\"externalReference\":\"%s\",\"currency\":\"GBP\",\"amountMinorUnits\":%d,\"settlementDate\":\"2026-12-01\"}";
        assertThat(webhook("DEMO_BANK", template.formatted(ref, 100), WEBHOOK_SECRET).statusCode()).isEqualTo(201);
        assertThat(webhook("DEMO_BANK", template.formatted(ref, 999), WEBHOOK_SECRET).statusCode()).isEqualTo(409);
    }

    @Test
    void webhookValidatesItsPayload() throws Exception {
        assertThat(webhook("DEMO_BANK", "{\"externalReference\":\"\",\"currency\":\"gbp\"}", WEBHOOK_SECRET)
                .statusCode()).isEqualTo(400);
        assertThat(webhook("DEMO_BANK", "not json", WEBHOOK_SECRET).statusCode()).isEqualTo(400);
    }

    @Test
    void discrepancyCanBeResolvedOverHttpWithOptimisticLocking() throws Exception {
        String body = """
                {"externalReference":"WH-%s","currency":"GBP","amountMinorUnits":77,"settlementDate":"2020-01-01"}"""
                .formatted(UUID.randomUUID());
        String settlementId = field(webhook("DEMO_BANK", body, WEBHOOK_SECRET).body(), "settlementId");

        String stale = send("POST", "/api/v1/settlements/" + settlementId + "/write-off", RECONCILER,
                "application/json", "{\"expectedVersion\":99,\"note\":\"x\"}").body();
        assertThat(stale).contains("modified by someone else");

        HttpResponse<String> ok = send("POST", "/api/v1/settlements/" + settlementId + "/write-off", RECONCILER,
                "application/json", "{\"expectedVersion\":0,\"note\":\"bank test line\"}");
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
        assertThat(ok.body()).contains("\"status\":\"WRITTEN_OFF\"", "\"resolvedBy\":\"reconciler\"");

        HttpResponse<String> events = send("GET", "/api/v1/settlements/" + settlementId + "/events", AUDITOR, null, null);
        assertThat(events.body()).contains("IMPORTED", "WRITTEN_OFF");
    }

    // --- pagination ------------------------------------------------------------------------

    @Test
    void ledgerHistoryPagesWithoutGapsOrOverlaps() throws Exception {
        String cash = createAccount("Cash", "ASSET");
        String alice = createAccount("Alice", "LIABILITY");
        for (int i = 0; i < 5; i++) {
            assertThat(transfer(cash, alice, 100 + i, "PG-" + i).statusCode()).isEqualTo(201);
        }

        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            String url = "/api/v1/accounts/" + alice + "/entries?limit=2" + (cursor == null ? "" : "&cursor=" + cursor);
            HttpResponse<String> page = send("GET", url, AUDITOR, null, null);
            assertThat(page.statusCode()).isEqualTo(200);
            Matcher m = Pattern.compile("\"entryId\":\"([0-9a-f-]{36})\"").matcher(page.body());
            while (m.find()) {
                seen.add(m.group(1));
            }
            cursor = page.body().contains("\"nextCursor\":null") ? null : field(page.body(), "nextCursor");
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(3);
        assertThat(seen).hasSize(5);
        Set<String> unique = new HashSet<>(seen);
        assertThat(unique).hasSize(5);
    }

    @Test
    void newestEntriesComeFirstWithSignedAmounts() throws Exception {
        String cash = createAccount("Cash", "ASSET");
        String alice = createAccount("Alice", "LIABILITY");
        transfer(cash, alice, 1000, "FIRST");
        transfer(alice, cash, 300, "SECOND");

        String body = send("GET", "/api/v1/accounts/" + alice + "/entries", AUDITOR, null, null).body();
        assertThat(body.indexOf("SECOND")).isLessThan(body.indexOf("FIRST"));
        assertThat(body).contains("\"signedAmountMinorUnits\":-300", "\"signedAmountMinorUnits\":1000");
    }

    @Test
    void badPaginationParametersAre400() throws Exception {
        assertThat(send("GET", "/api/v1/accounts?cursor=!!!", AUDITOR, null, null).statusCode()).isEqualTo(400);
        assertThat(send("GET", "/api/v1/accounts?cursor=bm9wZQ", AUDITOR, null, null).statusCode()).isEqualTo(400);
        assertThat(send("GET", "/api/v1/accounts?limit=0", AUDITOR, null, null).statusCode()).isEqualTo(400);
        assertThat(send("GET", "/api/v1/accounts?limit=201", AUDITOR, null, null).statusCode()).isEqualTo(400);
    }

    // --- helpers -----------------------------------------------------------------------------

    private String createAccount(String owner, String type) throws IOException, InterruptedException {
        return id(send("POST", "/api/v1/accounts", OPERATOR, "application/json",
                "{\"ownerName\":\"%s\",\"accountType\":\"%s\",\"currency\":\"GBP\"}".formatted(owner, type)));
    }

    private HttpResponse<String> transfer(String debit, String credit, long amount, String ref)
            throws IOException, InterruptedException {
        HttpRequest req = request("POST", "/api/v1/transfers", OPERATOR, "application/json", """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinorUnits":%d,"currency":"GBP","referenceCode":"%s"}"""
                .formatted(debit, credit, amount, ref))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> webhook(String source, String body, String secret)
            throws IOException, InterruptedException {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        HttpRequest req = request("POST", "/api/v1/webhooks/settlements/" + source, null, "application/json", body)
                .header(WebhookController.TIMESTAMP_HEADER, ts)
                .header(WebhookController.SIGNATURE_HEADER, WebhookVerifier.signatureHeader(secret, ts, body))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> multipart(String path, String auth, String fileName, String content)
            throws IOException, InterruptedException {
        String boundary = "----ledger" + UUID.randomUUID();
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n"
                + "Content-Type: text/csv\r\n\r\n"
                + content + "\r\n"
                + "--" + boundary + "--\r\n";
        return send("POST", path, auth, "multipart/form-data; boundary=" + boundary, body);
    }

    private HttpResponse<String> send(String method, String path, String auth, String contentType, String body)
            throws IOException, InterruptedException {
        return http.send(request(method, path, auth, contentType, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String method, String path, String auth, String contentType, String body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (auth != null) {
            b.header("Authorization", auth);
        }
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        return b;
    }

    private static String id(HttpResponse<String> res) {
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return field(res.body(), "id");
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        assertThat(m.find()).as(name + " in " + json).isTrue();
        return m.group(1);
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }
}
