package com.workflow.engine;

import java.time.Duration;
import java.time.Instant;

/** What a step decided. The engine turns each into a checkpoint. */
public sealed interface Outcome {

    /** Go to another step at once, in the same claim. {@code note} explains why (e.g. "approved by ana"). */
    record Advance(String next, String note) implements Outcome {}

    /** The workflow finished. */
    record Complete() implements Outcome {}

    /** Run this step again at {@code until} (a wait step's timer). */
    record Sleep(Instant until, String note) implements Outcome {}

    /** Wait for a signal; run the step again then, or at {@code deadline} if there is one. */
    record Await(Instant deadline, String note) implements Outcome {}

    /** A failure that may pass (the ledger unavailable). {@code after} overrides the backoff, e.g. from Retry-After. */
    record Retry(String error, Duration after) implements Outcome {}

    /** A failure that retrying can't fix (insufficient funds): the instance fails. */
    record Fail(String error) implements Outcome {}
}
