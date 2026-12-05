package com.workflow.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** What a step decided. The engine turns each into a checkpoint. */
public sealed interface Outcome {

    /**
     * Go to another step at once, in the same claim. {@code note} explains why (e.g. "approved by
     * ana"). {@code undo}, if not null, is how to compensate this step's effect should the workflow
     * later fail or be cancelled; it is recorded in the same checkpoint.
     */
    record Advance(String next, String note, Undo undo) implements Outcome {
        public Advance(String next, String note) {
            this(next, note, null);
        }
    }

    /** The workflow finished. */
    record Complete() implements Outcome {}

    /** Run this step again at {@code until} (a wait step's timer). */
    record Sleep(Instant until, String note) implements Outcome {}

    /** Wait for a signal; run the step again then, or at {@code deadline} if there is one. */
    record Await(Instant deadline, String note) implements Outcome {}

    /** A failure that may pass (the ledger unavailable). {@code after} overrides the backoff, e.g. from Retry-After. */
    record Retry(String error, Duration after) implements Outcome {}

    /** A failure that retrying can't fix (insufficient funds): the instance fails, compensating first. */
    record Fail(String error) implements Outcome {}

    /** How to undo a step: today, reversing the ledger transaction it posted. */
    record Undo(String action, UUID transactionId) {
        public static Undo reverse(UUID transactionId) {
            return new Undo("ledger.reverse", transactionId);
        }
    }

    /** A compensation's result. */
    sealed interface Compensated {
        record Done(String note) implements Compensated {}
        record Retry(String error, Duration after) implements Compensated {}
        /** It can't be undone automatically: an operator must step in. */
        record Stuck(String error) implements Compensated {}
    }
}
