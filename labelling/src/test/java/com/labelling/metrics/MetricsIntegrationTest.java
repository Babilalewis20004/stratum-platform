package com.labelling.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

/** The service's metrics, on the management port only. */
class MetricsIntegrationTest extends IntegrationTest {

    @Value("${local.management.port}")
    int managementPort;

    String get(int port, String path) throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.ofString());
        return r.statusCode() + " " + r.body();
    }

    @Test
    void workShowsUpInPrometheusOnTheManagementPortOnly() throws Exception {
        String name = unique("metered");
        String body = """
                {"name": "%s", "kind": "CLASSIFICATION", "labels": ["a", "b"], "overlap": 2, "minAgreement": 1.0}""".formatted(name);
        UUID project = UUID.fromString(api.admin("POST", "/admin/projects", body).expect(201).body().get("id").asString());
        api.importItems(project, jsonl(1, "t")).expect(200);
        for (String label : List.of("a", "b")) {
            Api.Labeller l = api.labeller(unique("m"));
            api.submit(api.next(project, l).expect(200).body(), l, "{\"label\": \"" + label + "\"}").expect(201);
        }
        api.next(project, api.labeller(unique("m"))).expect(204);

        String metrics = get(managementPort, "/actuator/prometheus");
        assertThat(metrics).startsWith("200 ");
        assertThat(metrics)
                .contains("labelling_annotations_submitted_total{application=\"labelling\",gold=\"false\",project=\"" + name + "\"} 2.0")
                .contains("labelling_items_settled_total{application=\"labelling\",outcome=\"disputed\",project=\"" + name + "\"} 1.0")
                .contains("labelling_tasks_next_seconds_count{application=\"labelling\",outcome=\"none\",project=\"" + name + "\"} 1")
                .contains("labelling_tasks_next_seconds_bucket{application=\"labelling\",outcome=\"task\",project=\"" + name + "\",le=")
                .contains("labelling_outbox_unpublished{application=\"labelling\"}")
                .contains("labelling_outbox_oldest_age_seconds{application=\"labelling\"}");

        assertThat(api.send("GET", "/actuator/prometheus", null, null).status()).as("not on the public port").isEqualTo(404);
        assertThat(get(managementPort, "/actuator/health")).startsWith("200 ");
    }
}
