package com.workflow.metrics;

import static com.workflow.engine.InstanceRuntime.ts;

import com.workflow.db.DbScope;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Per-tenant queue state as gauges: how many instances are due (the backlog), running (leased)
 * and waiting (for a person). Read from the database every few seconds, not on each scrape, so
 * a scrape never queries Postgres.
 */
@Component
public class BacklogGauges {

    private final JdbcClient jdbc;
    private final Clock clock;
    private final MultiGauge gauge;

    public BacklogGauges(JdbcClient jdbc, Clock clock, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.gauge = MultiGauge.builder("workflow.instances.current")
                .description("Instances per tenant that are due, running, or waiting for a person").register(registry);
    }

    @Scheduled(fixedDelayString = "${workflow.metrics.backlog-refresh:5s}", initialDelayString = "${workflow.metrics.backlog-refresh:5s}")
    public void refresh() {
        record Row(String tenant, long due, long running, long waiting) {}
        var now = ts(clock.instant());
        List<Row> rows = DbScope.asSystem(() -> jdbc.sql("""
                        select t.name as tenant,
                               count(*) filter (where i.status in ('PENDING', 'WAITING', 'RUNNING') and i.due_at <= :now) as due,
                               count(*) filter (where i.status = 'RUNNING' and i.due_at > :now) as running,
                               count(*) filter (where i.status = 'WAITING' and (i.due_at is null or i.due_at > :now)) as waiting
                          from tenants t left join workflow_instances i
                            on i.tenant_id = t.id and i.status in ('PENDING', 'WAITING', 'RUNNING')
                         group by t.name""")
                .param("now", now).query(Row.class).list());
        List<MultiGauge.Row<?>> out = new ArrayList<>();
        for (Row r : rows) {
            out.add(MultiGauge.Row.of(Tags.of("tenant", r.tenant(), "state", "due"), r.due()));
            out.add(MultiGauge.Row.of(Tags.of("tenant", r.tenant(), "state", "running"), r.running()));
            out.add(MultiGauge.Row.of(Tags.of("tenant", r.tenant(), "state", "waiting"), r.waiting()));
        }
        gauge.register(out, true);
    }
}
