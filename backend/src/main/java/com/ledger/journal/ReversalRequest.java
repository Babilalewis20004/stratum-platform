package com.ledger.journal;

import jakarta.validation.constraints.Size;

/** Optional overrides for a reversal; defaults to "REV-&lt;original ref&gt;". */
public record ReversalRequest(
        @Size(max = 64) String referenceCode,
        @Size(max = 500) String description) {
}
