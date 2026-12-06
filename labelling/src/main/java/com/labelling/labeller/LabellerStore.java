package com.labelling.labeller;

import com.labelling.auth.ApiKeys;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class LabellerStore {

    public record Created(Labeller labeller, String apiKey) {}

    public static class NameTakenException extends RuntimeException {
        NameTakenException(String name) {
            super("A labeller named '" + name + "' already exists.");
        }
    }

    private final JdbcClient jdbc;
    private final Clock clock;

    public LabellerStore(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** The key is returned once; only its hash is stored. */
    public Created create(String name) {
        String key = ApiKeys.generate();
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("insert into labellers (id, name, api_key_hash, created_at) values (?, ?, ?, ?)")
                    .params(id, name, ApiKeys.hash(key), Timestamp.from(clock.instant())).update();
        } catch (DuplicateKeyException e) {
            throw new NameTakenException(name);
        }
        return new Created(get(id), key);
    }

    public Labeller get(UUID id) {
        return jdbc.sql("select id, name, created_at, ledger_account_id from labellers where id = ?").param(id)
                .query(Labeller.class).optional()
                .orElseThrow(() -> new java.util.NoSuchElementException("No labeller " + id + "."));
    }

    public List<Labeller> list() {
        return jdbc.sql("select id, name, created_at, ledger_account_id from labellers order by name").query(Labeller.class).list();
    }

    /** Where their pay goes. Changing it affects payouts created afterwards; each payout keeps the account it was created with. */
    public Labeller setLedgerAccount(UUID id, UUID accountId) {
        get(id);
        jdbc.sql("update labellers set ledger_account_id = ? where id = ?").params(accountId, id).update();
        return get(id);
    }

    public Optional<Labeller> findByApiKey(String key) {
        return jdbc.sql("select id, name, created_at, ledger_account_id from labellers where api_key_hash = ?")
                .param(ApiKeys.hash(key)).query(Labeller.class).optional();
    }
}
