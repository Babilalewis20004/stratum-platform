package com.ledger.common;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;

/**
 * Opaque keyset-pagination position: the (created_at, id) of the last row on a page.
 * Queries continue with {@code WHERE (created_at, id) < (:createdAt, :id)}, which uses the
 * composite index and stays O(page) at any depth, unlike OFFSET.
 *
 * <p>Timestamps are kept at microsecond precision to match PostgreSQL; always build cursors
 * from values read back from the database.
 */
public record Cursor(OffsetDateTime createdAt, UUID id) {

    public String encode() {
        Instant i = createdAt.toInstant();
        long micros = Math.addExact(Math.multiplyExact(i.getEpochSecond(), 1_000_000L), i.getNano() / 1_000);
        String raw = micros + ":" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Returns null for a null/blank cursor (first page). */
    public static Cursor decode(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            int sep = raw.indexOf(':');
            long micros = Long.parseLong(raw.substring(0, sep));
            Instant instant = Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                    Math.floorMod(micros, 1_000_000L) * 1_000L);
            return new Cursor(instant.atOffset(ZoneOffset.UTC), UUID.fromString(raw.substring(sep + 1)));
        } catch (RuntimeException e) {
            throw new LedgerExceptions.InvalidRequestException("invalid cursor");
        }
    }
}
