package com.labelling.project;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A labelling job. {@code kind} and {@code labels} are its schema, fixed at creation.
 *
 * @param overlap      how many different labellers annotate each item independently, at least
 * @param maxOverlap   adaptive overlap: an item whose labellers agree too little gets one more
 *                     annotation at a time, up to this many
 * @param minAgreement the share of an item's votes its most popular answer needs; null for no
 *                     adaptive overlap and no disputes
 * @param goldEvery    one task in this many is a gold question, if the project has any
 */
public record Project(UUID id, String name, Kind kind, List<String> labels, int overlap, int maxOverlap,
                      Double minAgreement, int goldEvery, String instructions, OffsetDateTime createdAt) {

    public enum Kind {
        /** One label per item. */
        CLASSIFICATION,
        /** Labelled stretches of the text (entities, say): zero or more per item, never overlapping. */
        SPANS
    }
}
