package com.labelling.task;

import com.labelling.LabellingProperties;
import com.labelling.metrics.LabellingMetrics;
import com.labelling.outbox.Outbox;
import com.labelling.quality.Votes;
import com.labelling.project.Project;
import com.labelling.project.ProjectStore;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Hands out items and takes annotations back, so that every item gets exactly its project's
 * overlap of annotations, each from a different labeller, however many labellers ask at once.
 *
 * <p>The item row is the lock. Everything that changes who holds an item's slots (a lease, its
 * expiry, a submission) happens while holding it, and slots are counted only after it is taken,
 * in a separate statement, so the count includes every commit made under earlier holders. (A
 * count in the locking statement itself would use a snapshot from before the lock and could
 * miss them.) The database's own trigger re-checks the overlap when an annotation is written.
 */
@Service
public class TaskService {

    public static class StateConflictException extends RuntimeException {
        private final String code;

        public StateConflictException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** Candidates locked per round: enough that a busy project rarely needs a second round. */
    private static final int BATCH = 10;

    private final JdbcClient jdbc;
    private final ProjectStore projects;
    private final LabellingProperties props;
    private final JsonMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Outbox outbox;
    private final LabellingMetrics metrics;

    public TaskService(JdbcClient jdbc, ProjectStore projects, LabellingProperties props, JsonMapper json, Clock clock,
            PlatformTransactionManager transactions, Outbox outbox, LabellingMetrics metrics) {
        this.metrics = metrics;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.jdbc = jdbc;
        this.projects = projects;
        this.props = props;
        this.json = json;
        this.clock = clock;
    }

    /**
     * The labeller's next task in the project, or empty when nothing is left for them. A labeller
     * holds at most one live lease per project: asking again (a page reload, say) returns it.
     *
     * <p>First without waiting ({@code SKIP LOCKED}: items other requests are working on are
     * passed over). That can find nothing while items still have room, if every one of them
     * happens to be locked at that moment; "nothing left" would then be wrong. So if eligible
     * items remain, it tries again in a new transaction that waits for the locks instead. That
     * attempt takes locks oldest item first, the same order every request uses, so two waiting
     * requests can't deadlock.
     */
    public Optional<Task> next(UUID projectId, UUID labellerId) {
        Project project = projects.get(projectId);
        long started = System.nanoTime();
        Optional<Task> task = tx.execute(s -> attempt(project, labellerId, true));
        if (task.isEmpty() && anyEligible(project, labellerId)) {
            task = tx.execute(s -> attempt(project, labellerId, false));
        }
        metrics.next(project.name(), task.isPresent(), java.time.Duration.ofNanos(System.nanoTime() - started));
        return task;
    }

    /** Without locks: is there an item this labeller could still get? (May be stale; only decides whether to wait.) */
    private boolean anyEligible(Project project, UUID labellerId) {
        return jdbc.sql(CANDIDATES.formatted(""))
                .params(project.id(), new UUID[0], labellerId, labellerId, ts(clock.instant()), 1)
                .query(UUID.class).optional().isPresent();
    }

    /**
     * Items with apparently free slots that this labeller hasn't done, skipped or holding. %s: the
     * lock clause. The anti-join reads the labeller's finished assignments in this project from
     * assignments_finished_idx (V5); without the project condition and that index it scanned every
     * assignment ever made, so each request got slower as the platform's history grew.
     */
    private static final String CANDIDATES = """
            select i.id from items i
             where i.project_id = ? and i.status = 'OPEN' and i.gold is null and i.id <> all(?)
               and not exists (select 1 from assignments a
                                where a.item_id = i.id and a.labeller_id = ? and a.project_id = i.project_id
                                  and a.status in ('SUBMITTED', 'RELEASED'))
               and (select count(*) from assignments a
                     where a.item_id = i.id and a.labeller_id <> ?
                       and (a.status = 'SUBMITTED' or (a.status = 'LEASED' and a.leased_until > ?))) < i.required_annotations
             order by i.created_at, i.id
             limit ?
             %s""";

    private Optional<Task> attempt(Project project, UUID labellerId, boolean skipLocked) {
        UUID projectId = project.id();
        Instant now = clock.instant();
        // One request per labeller and project at a time, so two tabs can't take two leases.
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))").param(labellerId + "/" + projectId)
                .query((rs, n) -> 1).single();

        Optional<Task> held = jdbc.sql("""
                        select a.id from assignments a
                         where a.labeller_id = ? and a.project_id = ? and a.status = 'LEASED' and a.leased_until > ?""")
                .params(labellerId, projectId, ts(now)).query(UUID.class).optional().map(id -> task(id, project));
        if (held.isPresent()) {
            return held;
        }
        if (goldDue(project, labellerId) && anyEligible(project, labellerId)) {
            Optional<UUID> gold = leaseGold(project, labellerId, now);
            if (gold.isPresent()) {
                return Optional.of(task(gold.get(), project));
            }
        }

        List<UUID> tried = new ArrayList<>();
        while (true) {
            // Items with apparently free slots that this labeller hasn't done, skipped or holding.
            // Only a prefilter: the slot count is re-checked below, after the lock.
            // Positional parameters: a named one would expand the array into a list. Waiting, one
            // item at a time, so the locks are taken strictly in order.
            List<UUID> candidates = jdbc.sql(CANDIDATES.formatted(skipLocked ? "for no key update of i skip locked" : "for no key update of i"))
                    .params(projectId, tried.toArray(UUID[]::new), labellerId, labellerId, ts(now), skipLocked ? BATCH : 1)
                    .query(UUID.class).list();
            if (candidates.isEmpty()) {
                return Optional.empty();
            }
            for (UUID item : candidates) {
                Optional<UUID> leased = leaseIfFree(item, project, labellerId, now);
                if (leased.isPresent()) {
                    return Optional.of(task(leased.get(), project));
                }
                tried.add(item);
            }
        }
    }

    /**
     * Is a gold question due? At least one in every {@code goldEvery} of the labeller's
     * submissions, starting with the first, so accuracy is measured from the start. Only while
     * there is ordinary work left for them: gold alone would measure people who produce nothing.
     */
    private boolean goldDue(Project project, UUID labellerId) {
        record Done(long gold, long total) {}
        Done done = jdbc.sql("""
                        select count(*) filter (where i.gold is not null) as gold, count(*) as total
                          from assignments a join items i on i.id = a.item_id
                         where a.labeller_id = ? and a.project_id = ? and a.status = 'SUBMITTED'""")
                .params(labellerId, project.id()).query(Done.class).single();
        return done.gold() * project.goldEvery() <= done.total();
    }

    /**
     * A gold question this labeller hasn't answered or skipped. They have no overlap limit, so no
     * slot to count and no item lock: the labeller's advisory lock is enough. The order is
     * shuffled per labeller (but stable), so labellers can't compare notes on "the first gold".
     */
    private Optional<UUID> leaseGold(Project project, UUID labellerId, Instant now) {
        return jdbc.sql("""
                        select i.id from items i
                         where i.project_id = ? and i.gold is not null
                           and not exists (select 1 from assignments a
                                            where a.item_id = i.id and a.labeller_id = ? and a.project_id = i.project_id
                                              and a.status in ('SUBMITTED', 'RELEASED'))
                         order by md5(i.id::text || ?)
                         limit 1""")
                .params(project.id(), labellerId, labellerId.toString()).query(UUID.class).optional()
                .flatMap(item -> upsertLease(item, project, labellerId, now));
    }

    /** Under the item's row lock: expire stale leases, count what is left, take a slot if there is one. */
    private Optional<UUID> leaseIfFree(UUID item, Project project, UUID labellerId, Instant now) {
        int expired = jdbc.sql("""
                        update assignments set status = 'EXPIRED', finished_at = ?
                         where item_id = ? and labeller_id <> ? and status = 'LEASED' and leased_until <= ?""")
                .params(ts(now), item, labellerId, ts(now)).update();
        metrics.leasesExpired(project.name(), expired);
        long taken = jdbc.sql("""
                        select count(*) from assignments
                         where item_id = ? and labeller_id <> ? and status in ('LEASED', 'SUBMITTED')""")
                .params(item, labellerId).query(Long.class).single();
        int required = jdbc.sql("select required_annotations from items where id = ?").param(item).query(Integer.class).single();
        if (taken >= required) {
            return Optional.empty();
        }
        return upsertLease(item, project, labellerId, now);
    }

    private Optional<UUID> upsertLease(UUID item, Project project, UUID labellerId, Instant now) {
        // New, or this labeller's own earlier lease that ran out: give it a new token, so a
        // submission still carrying the old one is refused.
        return jdbc.sql("""
                        insert into assignments (id, item_id, project_id, labeller_id, status, lease_token, leased_at, leased_until)
                        values (?, ?, ?, ?, 'LEASED', ?, ?, ?)
                        on conflict (item_id, labeller_id) do update
                           set status = 'LEASED', lease_token = excluded.lease_token, leased_at = excluded.leased_at,
                               leased_until = excluded.leased_until, finished_at = null
                         where assignments.status in ('LEASED', 'EXPIRED')
                        returning id""")
                .params(UUID.randomUUID(), item, project.id(), labellerId, UUID.randomUUID(), ts(now),
                        ts(now.plus(props.lease())))
                .query(UUID.class).optional();
    }

    /**
     * Records the labeller's annotation. Accepted while the lease is still theirs: even after
     * {@code leasedUntil}, as long as nobody has been given the slot since (claims mark a stale
     * lease EXPIRED, under the same lock, before reusing it). Submitting the same annotation
     * again with the same token returns the stored one, so a retry after a lost response is safe.
     */
    @Transactional
    public Annotation submit(UUID assignmentId, UUID labellerId, UUID leaseToken, JsonNode annotation) {
        Assignment a = assignment(assignmentId, labellerId);
        jdbc.sql("select id from items where id = ? for no key update").param(a.itemId()).query(UUID.class).single();
        a = assignment(assignmentId, labellerId); // re-read under the lock
        Instant now = clock.instant();
        Project project = projects.get(a.projectId());
        String text = jdbc.sql("select text from items where id = ?").param(a.itemId()).query(String.class).single();
        boolean gold = jdbc.sql("select gold is not null from items where id = ?").param(a.itemId()).query(Boolean.class).single();

        switch (a.status()) {
            case "SUBMITTED" -> {
                Annotation stored = annotationFor(assignmentId);
                JsonNode normalised = AnnotationValidator.validate(project, text, annotation, json);
                if (a.leaseToken().equals(leaseToken) && stored.payload().equals(normalised)) {
                    return stored;
                }
                throw new StateConflictException("already-submitted",
                        "This task was already submitted; annotations can't be changed.");
            }
            case "RELEASED" -> throw new StateConflictException("released", "This task was skipped; it can't be submitted.");
            case "EXPIRED" -> throw new StateConflictException("lease-expired",
                    "The lease ran out and the item went to another labeller. Ask for a new task.");
            default -> { }
        }
        if (!a.leaseToken().equals(leaseToken)) {
            throw new StateConflictException("stale-lease",
                    "This lease token is out of date: the task was leased to you again since. Use the newest task.");
        }
        JsonNode payload = AnnotationValidator.validate(project, text, annotation, json);

        UUID id = UUID.randomUUID();
        jdbc.sql("insert into annotations (id, item_id, labeller_id, assignment_id, payload, created_at) values (?, ?, ?, ?, cast(? as jsonb), ?)")
                .params(id, a.itemId(), labellerId, assignmentId, json.writeValueAsString(payload), ts(now)).update();
        jdbc.sql("update assignments set status = 'SUBMITTED', finished_at = ? where id = ?")
                .params(ts(now), assignmentId).update();
        metrics.submitted(project.name(), gold);
        if (gold) {
            // Gold questions take an answer from everyone and are never complete.
            jdbc.sql("update items set annotation_count = annotation_count + 1 where id = ?").param(a.itemId()).update();
            return annotationFor(assignmentId);
        }
        record Counts(int annotationCount, int requiredAnnotations) {}
        Counts counts = jdbc.sql("update items set annotation_count = annotation_count + 1 where id = ? returning annotation_count, required_annotations")
                .param(a.itemId()).query(Counts.class).single();
        if (counts.annotationCount() >= counts.requiredAnnotations()) {
            settle(project, a.itemId(), counts.requiredAnnotations(), now);
        }
        return annotationFor(assignmentId);
    }

    public static final String EVENT_DISPUTED = "labelling.item.disputed";

    /**
     * An item has the annotations it needs (under its row lock). Without a {@code minAgreement}
     * it is simply complete. Otherwise its votes decide:
     * <ul>
     *   <li>the most popular answer has at least {@code minAgreement} of them (and isn't tied):
     *       complete;</li>
     *   <li>it doesn't, and the item may have more: it needs one more annotation, and goes back
     *       to being handed out;</li>
     *   <li>it doesn't, at {@code maxOverlap}: disputed. An event for the workflow engine is
     *       written in this same transaction, so it exists exactly when the dispute does.</li>
     * </ul>
     */
    private void settle(Project project, UUID itemId, int required, Instant now) {
        Votes votes = null;
        if (project.minAgreement() != null) {
            List<JsonNode> payloads = jdbc.sql("select payload::text from annotations where item_id = ? order by created_at, id")
                    .param(itemId).query(String.class).list().stream().map(p -> (JsonNode) json.readTree(p)).toList();
            votes = Votes.of(project.kind(), payloads, json);
            // A small tolerance: 2/3 must reach a minAgreement entered as 0.667, give or take rounding.
            boolean agreed = !votes.tie() && votes.agreement() >= project.minAgreement() - 1e-9;
            if (!agreed && required < project.maxOverlap()) {
                jdbc.sql("update items set required_annotations = required_annotations + 1 where id = ?").param(itemId).update();
                metrics.settled(project.name(), "extended");
                return;
            }
            if (!agreed) {
                jdbc.sql("update items set status = 'DISPUTED', completed_at = ? where id = ?").params(ts(now), itemId).update();
                outbox.write(EVENT_DISPUTED, "item", itemId, disputeEvent(project, itemId, votes, required));
                metrics.settled(project.name(), "disputed");
                return;
            }
        }
        jdbc.sql("update items set status = 'COMPLETE', completed_at = ? where id = ?").params(ts(now), itemId).update();
        metrics.settled(project.name(), "complete");
    }

    private JsonNode disputeEvent(Project project, UUID itemId, Votes votes, int annotations) {
        String externalId = jdbc.sql("select external_id from items where id = ?").param(itemId).query(String.class).single();
        ObjectNode e = json.createObjectNode();
        e.put("projectId", project.id().toString());
        e.put("projectName", project.name());
        e.put("itemId", itemId.toString());
        e.put("externalId", externalId);
        e.put("annotations", annotations);
        e.put("agreement", votes.agreement());
        e.put("minAgreement", project.minAgreement());
        e.put("tie", votes.tie());
        e.set("votes", votes.votes());
        e.put("reason", votes.tie()
                ? "a tie after " + annotations + " annotations"
                : "the most popular answer had %.0f%% of %d annotations; %.0f%% was needed"
                        .formatted(votes.agreement() * 100, annotations, project.minAgreement() * 100));
        return e;
    }

    /** Skips the task: its slot is free again at once, and this item is never offered to this labeller again. */
    @Transactional
    public void release(UUID assignmentId, UUID labellerId, UUID leaseToken) {
        Assignment a = assignment(assignmentId, labellerId);
        jdbc.sql("select id from items where id = ? for no key update").param(a.itemId()).query(UUID.class).single();
        a = assignment(assignmentId, labellerId);
        if (!a.status().equals("LEASED")) {
            throw new StateConflictException("not-leased", "This task is " + a.status().toLowerCase() + "; only a leased task can be skipped.");
        }
        if (!a.leaseToken().equals(leaseToken)) {
            throw new StateConflictException("stale-lease", "This lease token is out of date.");
        }
        jdbc.sql("update assignments set status = 'RELEASED', finished_at = ? where id = ?")
                .params(ts(clock.instant()), assignmentId).update();
    }

    record Assignment(UUID id, UUID itemId, UUID projectId, String status, UUID leaseToken) {}

    private Assignment assignment(UUID id, UUID labellerId) {
        return jdbc.sql("select id, item_id, project_id, status, lease_token from assignments where id = ? and labeller_id = ?")
                .params(id, labellerId).query(Assignment.class).optional()
                .orElseThrow(() -> new NoSuchElementException("No task " + id + "."));
    }

    private Task task(UUID assignmentId, Project project) {
        return jdbc.sql("""
                        select a.id, a.lease_token, a.leased_until, i.id as item_id, i.external_id, i.text
                          from assignments a join items i on i.id = a.item_id where a.id = ?""")
                .param(assignmentId)
                .query((rs, n) -> new Task(rs.getObject("id", UUID.class), rs.getObject("lease_token", UUID.class),
                        rs.getObject("leased_until", OffsetDateTime.class), rs.getObject("item_id", UUID.class),
                        rs.getString("external_id"), rs.getString("text"), project))
                .single();
    }

    private Annotation annotationFor(UUID assignmentId) {
        return jdbc.sql("select id, item_id, labeller_id, payload::text as payload, created_at from annotations where assignment_id = ?")
                .param(assignmentId)
                .query((rs, n) -> new Annotation(rs.getObject("id", UUID.class), rs.getObject("item_id", UUID.class),
                        rs.getObject("labeller_id", UUID.class), json.readTree(rs.getString("payload")),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .single();
    }

    static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }
}
