package com.workflow.db;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Whose rows the current thread may see in Postgres, enforced there by row-level security (see
 * {@code V3__tenancy_quotas_sagas.sql}). {@link ScopedDataSource} applies the scope to every
 * connection the thread checks out.
 *
 * <p>A scope is set only at a trust boundary, never by a store:
 * <ul>
 *   <li>{@link #asTenant}: the tenant an API key authenticated as ({@code TenantAuthFilter}), or
 *       the tenant of the instance a worker is running ({@code Engine});</li>
 *   <li>{@link #asSystem}: cross-tenant work: claiming due instances, Kafka intake, operator
 *       endpoints.</li>
 * </ul>
 * Code running with no scope sees no rows and cannot write: a missed boundary fails closed.
 */
public final class DbScope {

    public record Scope(UUID tenantId, boolean system) {
        static final Scope NONE = new Scope(null, false);
        static final Scope SYSTEM = new Scope(null, true);
    }

    private static final ThreadLocal<Scope> CURRENT = ThreadLocal.withInitial(() -> Scope.NONE);

    private DbScope() {}

    public static Scope current() {
        return CURRENT.get();
    }

    public static <T> T asTenant(UUID tenantId, Supplier<T> work) {
        return in(new Scope(Objects.requireNonNull(tenantId, "tenantId"), false), work);
    }

    public static void asTenant(UUID tenantId, Runnable work) {
        asTenant(tenantId, () -> {
            work.run();
            return null;
        });
    }

    public static <T> T asSystem(Supplier<T> work) {
        return in(Scope.SYSTEM, work);
    }

    public static void asSystem(Runnable work) {
        asSystem(() -> {
            work.run();
            return null;
        });
    }

    private static <T> T in(Scope scope, Supplier<T> work) {
        Scope previous = CURRENT.get();
        if (!scope.equals(previous) && TransactionSynchronizationManager.isActualTransactionActive()) {
            // The transaction's connection was scoped when it began; a new scope can't reach it.
            throw new IllegalStateException("Cannot change the database scope inside a transaction");
        }
        CURRENT.set(scope);
        try {
            return work.get();
        } finally {
            CURRENT.set(previous);
        }
    }
}
