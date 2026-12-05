package com.labelling.project;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A labelling job. {@code kind} and {@code labels} are its schema, fixed at creation.
 * {@code overlap}: how many different labellers annotate each item independently.
 */
public record Project(UUID id, String name, Kind kind, List<String> labels, int overlap, String instructions,
                      OffsetDateTime createdAt) {

    public enum Kind {
        /** One label per item. */
        CLASSIFICATION,
        /** Labelled stretches of the text (entities, say): zero or more per item, never overlapping. */
        SPANS
    }
}
