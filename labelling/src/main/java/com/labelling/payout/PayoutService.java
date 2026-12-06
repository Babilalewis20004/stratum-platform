package com.labelling.payout;

import com.labelling.metrics.LabellingMetrics;
import com.labelling.project.Project;
import com.labelling.project.ProjectStore;
import com.labelling.quality.QualityService;
import com.labelling.task.TaskService.StateConflictException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pays labellers for their annotations through the ledger.
 *
 * <p>Two steps, never one transaction around an HTTP call:
 * <ol>
 *   <li><b>Create</b> (one database transaction): for each labeller, their annotations not yet in
 *       any payout become a new PENDING payout. The database refuses to list an annotation twice.</li>
 *   <li><b>Send</b>: each PENDING payout is posted to the ledger as a transfer whose
 *       Idempotency-Key is the payout's id, then marked PAID (or FAILED if the ledger refuses).</li>
 * </ol>
 * A crash between the ledger posting and the PAID mark leaves the payout PENDING; sending it
 * again with the same key makes the ledger replay its first answer, not pay twice. So a payout is
 * sent as often as it takes and paid exactly once.
 */
@Service
public class PayoutService {

    public record Payout(UUID id, UUID projectId, UUID labellerId, String labellerName, int annotations, long perAnnotation,
                        long amount, String currency, String status, int attempts, UUID ledgerTransactionId, String failure,
                        String createdBy, OffsetDateTime createdAt, OffsetDateTime finishedAt) {}

    /** A labeller with unpaid work who got no payout this time, and why. */
    public record Skipped(UUID labellerId, String name, long annotations, String reason) {}

    /** What a payout run did: payouts created or sent again, and who was left out. */
    public record Run(List<Payout> payouts, List<Skipped> skipped) {}

    private static final Logger log = LoggerFactory.getLogger(PayoutService.class);
    private static final String COLUMNS = """
            p.id, p.project_id, p.labeller_id, l.name as labeller_name, p.annotations, p.per_annotation, p.amount, p.currency,
            p.status, p.attempts, p.ledger_transaction_id, p.failure, p.created_by, p.created_at, p.finished_at""";

    private final JdbcClient jdbc;
    private final ProjectStore projects;
    private final QualityService quality;
    private final LedgerClient ledger;
    private final LabellingMetrics metrics;
    private final Clock clock;
    private final TransactionTemplate tx;

    public PayoutService(JdbcClient jdbc, ProjectStore projects, QualityService quality, LedgerClient ledger,
            LabellingMetrics metrics, Clock clock, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.quality = quality;
        this.ledger = ledger;
        this.metrics = metrics;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    /** Creates payouts for everyone's unpaid work in the project, then sends every pending payout of the project. */
    public Run run(UUID projectId, String operator) {
        Project project = projects.get(projectId);
        if (project.pay() == null) {
            throw new IllegalArgumentException("This project has no pay terms.");
        }
        List<Skipped> skipped = new ArrayList<>();
        tx.executeWithoutResult(s -> create(project, operator, skipped));
        List<UUID> pending = jdbc.sql("select id from payouts where project_id = ? and status = 'PENDING' order by created_at, id")
                .param(projectId).query(UUID.class).list();
        pending.forEach(this::send);
        return new Run(pending.stream().map(this::get).toList(), skipped);
    }

    private void create(Project project, String operator, List<Skipped> skipped) {
        // One run per project at a time: two runs would otherwise race for the same annotations
        // (the database would refuse the second, but as an error rather than a clean result).
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))").param("payouts/" + project.id()).query((rs, n) -> 1).single();

        record Unpaid(UUID labellerId, String name, UUID account, List<UUID> annotations) {}
        Map<UUID, Unpaid> unpaid = new LinkedHashMap<>();
        jdbc.sql("""
                        select a.id, a.labeller_id, l.name, l.ledger_account_id
                          from annotations a join items i on i.id = a.item_id join labellers l on l.id = a.labeller_id
                         where i.project_id = ?
                           and not exists (select 1 from payout_annotations pa where pa.annotation_id = a.id)
                         order by l.name, a.created_at, a.id""")
                .param(project.id())
                .query(rs -> {
                    UUID labeller = rs.getObject("labeller_id", UUID.class);
                    String name = rs.getString("name");
                    UUID account = rs.getObject("ledger_account_id", UUID.class);
                    unpaid.computeIfAbsent(labeller, x -> new Unpaid(labeller, name, account, new ArrayList<>()))
                            .annotations().add(rs.getObject("id", UUID.class));
                });

        Map<UUID, QualityService.Gold> gold = project.pay().minGoldAccuracy() == null ? Map.of() : quality.gold(project);
        Project.Pay pay = project.pay();
        for (Unpaid u : unpaid.values()) {
            int n = u.annotations().size();
            if (u.account() == null) {
                skipped.add(new Skipped(u.labellerId(), u.name(), n, "no ledger account to pay into"));
                continue;
            }
            QualityService.Gold g = gold.get(u.labellerId());
            if (g != null && g.interval().high() < pay.minGoldAccuracy()) {
                skipped.add(new Skipped(u.labellerId(), u.name(), n, ("held: %d of %d gold questions right; with 95%% confidence "
                        + "at most %.0f%%, below the project's %.0f%%").formatted(g.exact(), g.answered(), g.interval().high() * 100,
                        pay.minGoldAccuracy() * 100)));
                metrics.held();
                continue;
            }
            UUID id = UUID.randomUUID();
            jdbc.sql("""
                            insert into payouts (id, project_id, labeller_id, annotations, per_annotation, amount, currency,
                                                 debit_account_id, credit_account_id, status, created_by, created_at)
                            values (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)""")
                    .params(id, project.id(), u.labellerId(), n, pay.perAnnotation(), Math.multiplyExact(n, pay.perAnnotation()),
                            pay.currency(), pay.fundingAccountId(), u.account(), operator, Timestamp.from(clock.instant()))
                    .update();
            jdbc.sql("insert into payout_annotations (annotation_id, payout_id) select unnest(cast(? as uuid[])), ?")
                    .params(u.annotations().toArray(UUID[]::new), id).update();
        }
    }

    /** Sends a pending payout to the ledger. Safe to call again at any time, from anywhere: the key makes it idempotent. */
    public void send(UUID payoutId) {
        record Row(UUID id, String status, long amount, String currency, UUID debitAccountId, UUID creditAccountId,
                   int annotations, String projectName) {}
        Row p = jdbc.sql("""
                        select p.id, p.status, p.amount, p.currency, p.debit_account_id, p.credit_account_id, p.annotations,
                               pr.name as project_name
                          from payouts p join projects pr on pr.id = p.project_id where p.id = ?""")
                .param(payoutId).query(Row.class).single();
        if (!p.status().equals("PENDING")) {
            return;
        }
        jdbc.sql("update payouts set attempts = attempts + 1 where id = ? and status = 'PENDING'").param(payoutId).update();
        LedgerClient.Result result = ledger.transfer(p.id(), p.debitAccountId(), p.creditAccountId(), p.amount(), p.currency(),
                "PAYOUT-" + p.id().toString().substring(0, 8),
                "Labelling payout: %d annotation(s) in %s".formatted(p.annotations(), p.projectName()));
        Timestamp now = Timestamp.from(clock.instant());
        switch (result) {
            case LedgerClient.Result.Posted posted -> {
                jdbc.sql("update payouts set status = 'PAID', ledger_transaction_id = ?, failure = null, finished_at = ? where id = ? and status = 'PENDING'")
                        .params(posted.transactionId(), now, payoutId).update();
                metrics.paid(p.currency(), p.amount());
            }
            case LedgerClient.Result.Refused refused -> {
                jdbc.sql("update payouts set status = 'FAILED', failure = ?, finished_at = ? where id = ? and status = 'PENDING'")
                        .params("the ledger refused (" + refused.status() + "): " + refused.reason(), now, payoutId).update();
                metrics.failed();
                log.warn("Payout {} refused by the ledger: {}", payoutId, refused.reason());
            }
            case LedgerClient.Result.Unavailable unavailable -> {
                jdbc.sql("update payouts set failure = ? where id = ? and status = 'PENDING'")
                        .params("will retry: " + unavailable.reason(), payoutId).update();
                metrics.unavailable();
            }
        }
    }

    /** A failed payout, sent again (after the funding account was topped up, say), with the same key. */
    public Payout retry(UUID payoutId) {
        Payout p = get(payoutId);
        if (p.status().equals("PAID")) {
            throw new StateConflictException("already-paid", "This payout is already paid.");
        }
        jdbc.sql("update payouts set status = 'PENDING', finished_at = null where id = ? and status = 'FAILED'").param(payoutId).update();
        send(payoutId);
        return get(payoutId);
    }

    /** Pending payouts left behind (a crash, the ledger down during a run) are sent again in the background. */
    @Scheduled(fixedDelayString = "${labelling.payouts.resend-interval:1m}", initialDelayString = "${labelling.payouts.resend-interval:1m}")
    public void resendPending() {
        List<UUID> pending = jdbc.sql("select id from payouts where status = 'PENDING' order by created_at limit 100").query(UUID.class).list();
        for (UUID id : pending) {
            try {
                send(id);
            } catch (RuntimeException e) {
                log.warn("Resending payout {} failed: {}", id, e.getMessage());
            }
        }
    }

    public Payout get(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from payouts p join labellers l on l.id = p.labeller_id where p.id = ?")
                .param(id).query(Payout.class).optional()
                .orElseThrow(() -> new NoSuchElementException("No payout " + id + "."));
    }

    public List<Payout> forProject(UUID projectId) {
        projects.get(projectId);
        return jdbc.sql("select " + COLUMNS + " from payouts p join labellers l on l.id = p.labeller_id where p.project_id = ? order by p.created_at desc, l.name limit 500")
                .param(projectId).query(Payout.class).list();
    }

    public List<Payout> forLabeller(UUID labellerId) {
        return jdbc.sql("select " + COLUMNS + " from payouts p join labellers l on l.id = p.labeller_id where p.labeller_id = ? order by p.created_at desc limit 500")
                .param(labellerId).query(Payout.class).list();
    }
}
