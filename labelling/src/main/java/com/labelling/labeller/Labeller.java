package com.labelling.labeller;

import java.time.OffsetDateTime;
import java.util.UUID;

/** {@code ledgerAccountId}: the ledger account their pay goes to, or null until an operator sets one. */
public record Labeller(UUID id, String name, OffsetDateTime createdAt, UUID ledgerAccountId) {}
