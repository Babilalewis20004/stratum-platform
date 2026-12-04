package com.ledger.common;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a keyset-paginated listing. {@code nextCursor} is null on the last page.
 */
public record Page<T>(List<T> items, @ApiNullable String nextCursor) {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    /**
     * Builds a page from a query that fetched {@code limit + 1} rows: the extra row only
     * signals that another page exists and is not returned.
     */
    public static <T> Page<T> of(List<T> rowsPlusOne, int limit, Function<T, Cursor> cursorOf) {
        if (rowsPlusOne.size() <= limit) {
            return new Page<>(rowsPlusOne, null);
        }
        List<T> items = rowsPlusOne.subList(0, limit);
        return new Page<>(List.copyOf(items), cursorOf.apply(items.get(limit - 1)).encode());
    }

    public static int clampLimit(Integer requested) {
        if (requested == null) {
            return DEFAULT_LIMIT;
        }
        if (requested < 1 || requested > MAX_LIMIT) {
            throw new LedgerExceptions.InvalidRequestException("limit must be between 1 and " + MAX_LIMIT);
        }
        return requested;
    }
}
