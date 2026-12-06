package com.labelling.quality;

import com.labelling.project.Project;
import com.labelling.project.ProjectStore;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * How good a project's labels are: agreement between labellers (Krippendorff's alpha), each
 * labeller's accuracy on gold questions, and the majority-vote answer per item.
 *
 * <p>Gold questions are left out of agreement and results: they are a measuring stick, answered
 * by everyone, not part of the dataset. Everything here is read-only and computed on request.
 */
@Service
public class QualityService {

    /** Agreement over a project's ordinary items. {@code unit}: "item" (classification) or "character" (spans). */
    public record Agreement(String metric, String unit, Double alpha, long items, double pairableValues,
                            double observedDisagreement, double expectedDisagreement) {}

    /**
     * One labeller's record in a project.
     *
     * @param goldAccuracy      share of gold questions answered exactly right, with its 95% Wilson interval
     * @param goldMeanScore     mean partial credit on gold (for spans, F1; for classification the same as accuracy)
     * @param majorityAgreement share of their annotations on complete items that match the item's
     *                          majority answer (their own vote included), over {@code majorityItems}
     */
    public record LabellerQuality(UUID labellerId, String name, long submitted, long goldAnswered, long goldExact,
                                  Double goldAccuracy, Double goldAccuracyLow, Double goldAccuracyHigh,
                                  Double goldMeanScore, long majorityItems, Double majorityAgreement) {}

    /** What Dawid-Skene thinks of one labeller: the chance they answer right, and how they err. */
    public record LabellerEstimate(UUID labellerId, String name, long annotations, double estimatedAccuracy,
                                   Map<String, Map<String, Double>> confusion) {}

    /**
     * @param changedFromMajority ordinary items where Dawid-Skene's answer differs from a clear majority's
     * @param tiesBroken          ordinary items with a tied vote that Dawid-Skene settles
     */
    public record DawidSkeneReport(int iterations, boolean converged, double logLikelihood, long items, long goldItems,
                                   Map<String, Double> priors, long changedFromMajority, long tiesBroken,
                                   List<LabellerEstimate> labellers) {}

    /** A fitted model and which item and labeller each of its rows is. */
    record Fit(DawidSkene.Model model, Map<UUID, Integer> items, List<UUID> labellers, List<String> names,
               long[] annotations, List<List<DawidSkene.Vote>> votes, List<Boolean> gold) {}

    private static final int PAGE = 500;

    private final JdbcClient jdbc;
    private final ProjectStore projects;
    private final JsonMapper json;

    public QualityService(JdbcClient jdbc, ProjectStore projects, JsonMapper json) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.json = json;
    }

    /**
     * Krippendorff's alpha over every ordinary item with at least two annotations, complete or not
     * (alpha handles items with different numbers of judgements).
     *
     * <ul>
     *   <li>Classification: each item is a unit, valued with each annotation's label. Nominal by
     *       default; {@code INTERVAL} when the labels are numbers on a scale (1 to 5 stars, say),
     *       so 4 against 5 counts as a smaller disagreement than 1 against 5.</li>
     *   <li>Spans: each character is a unit, valued with the label covering it or "none".
     *       Nominal only. Characters nobody labelled count as agreement on "none", as they
     *       should: agreeing where there is nothing to find is part of the job.</li>
     * </ul>
     */
    public Agreement agreement(UUID projectId, Krippendorff.Metric metric) {
        Project project = projects.get(projectId);
        boolean spans = project.kind() == Project.Kind.SPANS;
        if (metric == Krippendorff.Metric.INTERVAL) {
            if (spans) {
                throw new IllegalArgumentException("metric: span projects are nominal only");
            }
            for (String label : project.labels()) {
                if (number(label) == null) {
                    throw new IllegalArgumentException("metric: interval needs numeric labels; '" + label + "' isn't one");
                }
            }
        }
        Krippendorff alpha = new Krippendorff(metric);
        long[] items = {0};
        forEachItem(project, false, true, item -> {
            items[0]++;
            if (spans) {
                Span.addCharacters(alpha, item.text().length(), item.payloads().stream().map(Span::of).toList());
            } else {
                alpha.add(1, item.payloads().stream()
                        .map(p -> metric == Krippendorff.Metric.INTERVAL ? (Object) number(p.get("label").asString()) : p.get("label").asString())
                        .toList());
            }
        });
        Krippendorff.Result r = alpha.result();
        return new Agreement(metric.name().toLowerCase(), spans ? "character" : "item", r.alpha(), items[0],
                r.pairableValues(), r.observedDisagreement(), r.expectedDisagreement());
    }

    /** Fits Dawid-Skene to every annotation in a classification project, gold questions fixed to their answers. */
    public DawidSkeneReport dawidSkene(UUID projectId) {
        Project project = projects.get(projectId);
        Fit fit = fit(project);
        DawidSkene.Model m = fit.model();
        List<String> labels = project.labels();
        Map<String, Double> priors = new LinkedHashMap<>();
        for (int k = 0; k < labels.size(); k++) {
            priors.put(labels.get(k), m.priors()[k]);
        }
        long ordinary = 0;
        long changed = 0;
        long ties = 0;
        for (int i = 0; i < fit.votes().size(); i++) {
            if (fit.gold().get(i)) {
                continue;
            }
            ordinary++;
            int[] counts = new int[labels.size()];
            fit.votes().get(i).forEach(v -> counts[v.label()]++);
            int top = java.util.Arrays.stream(counts).max().orElseThrow();
            int leaders = (int) java.util.Arrays.stream(counts).filter(c -> c == top).count();
            if (leaders > 1) {
                ties++;
            } else if (counts[m.best(i)] != top) {
                changed++;
            }
        }
        List<LabellerEstimate> estimates = new ArrayList<>();
        for (int j = 0; j < fit.labellers().size(); j++) {
            Map<String, Map<String, Double>> confusion = new LinkedHashMap<>();
            for (int k = 0; k < labels.size(); k++) {
                Map<String, Double> row = new LinkedHashMap<>();
                for (int l = 0; l < labels.size(); l++) {
                    row.put(labels.get(l), m.confusion()[j][k][l]);
                }
                confusion.put(labels.get(k), row);
            }
            estimates.add(new LabellerEstimate(fit.labellers().get(j), fit.names().get(j), fit.annotations()[j], m.accuracy(j), confusion));
        }
        estimates.sort(java.util.Comparator.comparing(LabellerEstimate::name));
        return new DawidSkeneReport(m.iterations(), m.converged(), m.logLikelihood(), ordinary, fit.votes().size() - ordinary,
                priors, changed, ties, estimates);
    }

    Fit fit(Project project) {
        if (project.kind() != Project.Kind.CLASSIFICATION) {
            throw new IllegalArgumentException("Dawid-Skene is for classification projects");
        }
        Map<String, Integer> labelIndex = new HashMap<>();
        for (int k = 0; k < project.labels().size(); k++) {
            labelIndex.put(project.labels().get(k), k);
        }
        Map<UUID, Integer> items = new LinkedHashMap<>();
        Map<UUID, Integer> labellerIndex = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        List<List<DawidSkene.Vote>> votes = new ArrayList<>();
        List<Integer> known = new ArrayList<>();
        jdbc.sql("""
                        select i.id, i.gold->>'label' as gold, a.labeller_id, l.name, a.payload->>'label' as label
                          from annotations a join items i on i.id = a.item_id join labellers l on l.id = a.labeller_id
                         where i.project_id = ?
                         order by i.id, a.created_at, a.id""")
                .param(project.id())
                .query(rs -> {
                    int i = items.computeIfAbsent(rs.getObject("id", UUID.class), x -> {
                        votes.add(new ArrayList<>());
                        try {
                            String g = rs.getString("gold");
                            known.add(g == null ? null : labelIndex.get(g));
                        } catch (java.sql.SQLException e) {
                            throw new IllegalStateException(e);
                        }
                        return votes.size() - 1;
                    });
                    UUID labeller = rs.getObject("labeller_id", UUID.class);
                    if (!labellerIndex.containsKey(labeller)) {
                        labellerIndex.put(labeller, labellerIndex.size());
                        names.add(rs.getString("name"));
                    }
                    votes.get(i).add(new DawidSkene.Vote(labellerIndex.get(labeller), labelIndex.get(rs.getString("label"))));
                });
        List<DawidSkene.Item> input = new ArrayList<>();
        for (int i = 0; i < votes.size(); i++) {
            input.add(new DawidSkene.Item(votes.get(i), known.get(i)));
        }
        DawidSkene.Model model = DawidSkene.fit(project.labels().size(), labellerIndex.size(), input, 500, 1e-9);
        long[] annotations = new long[labellerIndex.size()];
        votes.forEach(vs -> vs.forEach(v -> annotations[v.labeller()]++));
        return new Fit(model, items, new ArrayList<>(labellerIndex.keySet()), names, annotations, votes,
                known.stream().map(k -> k != null).toList());
    }

    /** One labeller's gold answers: how many, how many exactly right, and the summed partial credit. */
    public record Gold(long answered, long exact, double score) {

        /** The 95% interval for their accuracy. */
        public Wilson interval() {
            return Wilson.of(exact, answered);
        }
    }

    /** Every labeller's record on the project's gold questions (labellers with none are absent). */
    public Map<UUID, Gold> gold(Project project) {
        Map<UUID, Gold> gold = new HashMap<>();
        jdbc.sql("""
                        select a.labeller_id, i.gold::text as gold, a.payload::text as payload
                          from annotations a join items i on i.id = a.item_id
                         where i.project_id = ? and i.gold is not null""")
                .param(project.id())
                .query(rs -> {
                    JsonNode expected = json.readTree(rs.getString("gold"));
                    JsonNode given = json.readTree(rs.getString("payload"));
                    Gold g = new Gold(1, GoldScore.exact(expected, given) ? 1 : 0, GoldScore.score(project.kind(), expected, given));
                    gold.merge(rs.getObject("labeller_id", UUID.class), g,
                            (x, y) -> new Gold(x.answered() + y.answered(), x.exact() + y.exact(), x.score() + y.score()));
                });
        return gold;
    }

    public List<LabellerQuality> labellers(UUID projectId) {
        Project project = projects.get(projectId);
        record Who(UUID id, String name, long submitted) {}
        List<Who> who = jdbc.sql("""
                        select l.id, l.name, count(*) filter (where i.gold is null) as submitted
                          from annotations a join items i on i.id = a.item_id join labellers l on l.id = a.labeller_id
                         where i.project_id = ?
                         group by l.id, l.name
                         order by l.name""")
                .param(projectId).query(Who.class).list();

        Map<UUID, Gold> gold = gold(project);

        Map<UUID, long[]> majority = new HashMap<>(); // labeller -> [items with a consensus, matched it]
        forEachItem(project, true, false, item -> {
            Votes v = Votes.of(project.kind(), item.payloads(), json);
            if (v.consensus() == null) {
                return;
            }
            for (int i = 0; i < item.payloads().size(); i++) {
                long[] m = majority.computeIfAbsent(item.labellers().get(i), x -> new long[2]);
                m[0]++;
                m[1] += v.consensus().equals(item.payloads().get(i)) ? 1 : 0;
            }
        });

        return who.stream().map(w -> {
            Gold g = gold.get(w.id());
            long[] m = majority.getOrDefault(w.id(), new long[2]);
            Wilson interval = g == null ? null : Wilson.of(g.exact(), g.answered());
            return new LabellerQuality(w.id(), w.name(), w.submitted(),
                    g == null ? 0 : g.answered(), g == null ? 0 : g.exact(),
                    g == null ? null : (double) g.exact() / g.answered(),
                    interval == null ? null : interval.low(), interval == null ? null : interval.high(),
                    g == null ? null : g.score() / g.answered(),
                    m[0], m[0] == 0 ? null : (double) m[1] / m[0]);
        }).toList();
    }

    /**
     * Writes the project's finished items (complete or disputed) as JSON Lines, in externalId
     * order: the text, every annotation with who made it, the majority vote, the operator's
     * resolution of a dispute, and for classification Dawid-Skene's answer and its probability.
     * Items are read a page at a time; Dawid-Skene, which needs the whole project, first holds
     * every vote in memory as two small integers.
     */
    public void writeResults(UUID projectId, OutputStream out) throws IOException {
        Project project = projects.get(projectId);
        Fit fit = project.kind() == Project.Kind.CLASSIFICATION ? fit(project) : null;
        String after = "";
        while (true) {
            List<Item> page = page(project, true, false, after);
            for (Item item : page) {
                Votes v = Votes.of(project.kind(), item.payloads(), json);
                ObjectNode line = json.createObjectNode();
                line.put("itemId", item.id().toString());
                line.put("externalId", item.externalId());
                line.put("text", item.text());
                line.set("consensus", v.consensus());
                line.put("agreement", v.agreement());
                line.put("tie", v.tie());
                line.set("votes", v.votes());
                line.put("status", item.status());
                line.set("resolution", item.resolution());
                Integer row = fit == null ? null : fit.items().get(item.id());
                if (row != null) {
                    int best = fit.model().best(row);
                    line.putObject("dawidSkene").put("label", project.labels().get(best))
                            .put("probability", fit.model().posteriors()[row][best]);
                }
                var annotations = line.putArray("annotations");
                for (int i = 0; i < item.payloads().size(); i++) {
                    annotations.addObject().put("labellerId", item.labellers().get(i).toString()).set("payload", item.payloads().get(i));
                }
                out.write(json.writeValueAsString(line).getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            }
            if (page.size() < PAGE) {
                out.flush();
                return;
            }
            after = page.getLast().externalId();
        }
    }

    record Item(UUID id, String externalId, String text, String status, JsonNode resolution, List<UUID> labellers,
                List<JsonNode> payloads) {}

    private void forEachItem(Project project, boolean completeOnly, boolean pairableOnly, java.util.function.Consumer<Item> each) {
        String after = "";
        while (true) {
            List<Item> page = page(project, completeOnly, pairableOnly, after);
            page.forEach(each);
            if (page.size() < PAGE) {
                return;
            }
            after = page.getLast().externalId();
        }
    }

    /** Ordinary items with their annotations (oldest annotation first), keyset-paged by externalId. */
    private List<Item> page(Project project, boolean completeOnly, boolean pairableOnly, String after) {
        Map<UUID, Item> items = new LinkedHashMap<>();
        jdbc.sql("""
                        select i.id, i.external_id, i.text, i.status, i.resolution, a.labeller_id, a.payload::text as payload
                          from (select id, external_id, text, status, resolution::text as resolution from items
                                 where project_id = ? and gold is null and external_id > ?
                                   and (not ? or status in ('COMPLETE', 'DISPUTED')) and annotation_count >= ?
                                 order by external_id limit ?) i
                          join annotations a on a.item_id = i.id
                         order by i.external_id, a.created_at, a.id""")
                .params(project.id(), after, completeOnly, pairableOnly ? 2 : 1, PAGE)
                .query(rs -> {
                    UUID id = rs.getObject("id", UUID.class);
                    Item item = items.computeIfAbsent(id, x -> {
                        try {
                            String resolution = rs.getString("resolution");
                            return new Item(id, rs.getString("external_id"), rs.getString("text"), rs.getString("status"),
                                    resolution == null ? null : json.readTree(resolution), new ArrayList<>(), new ArrayList<>());
                        } catch (java.sql.SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    });
                    item.labellers().add(rs.getObject("labeller_id", UUID.class));
                    item.payloads().add(json.readTree(rs.getString("payload")));
                });
        return new ArrayList<>(items.values());
    }

    /** A label that is a whole number ("1" to "5"); not Java's looser parsing, which reads "NaN" and "1d". */
    private static Double number(String label) {
        return NUMBER.matcher(label).matches() ? Double.valueOf(label) : null;
    }

    private static final java.util.regex.Pattern NUMBER = java.util.regex.Pattern.compile("[0-9]{1,9}");
}
