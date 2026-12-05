package com.labelling.project;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A labelling job. {@code kind} and {@code labels} are its schema, fixed at creation.
 * {@code overlap}: how many different labellers annotate each item independently.
 * {@code goldEvery}: one task in this many is a gold question, if the project has any.
 */
public record Project(UUID id, String name, Kind kind, List<String> labels, int overlap, int goldEvery,
                      String instructions, OffsetDateTime createdAt) {

    public enum Kind {
        /** One label per item. */
        CLASSIFICATION,
        /** Labelled stretches of the text (entities, say): zero or more per item, never overlapping. */
        SPANS
    }
}
