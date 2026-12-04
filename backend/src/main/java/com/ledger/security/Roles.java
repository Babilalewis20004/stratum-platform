package com.ledger.security;

/**
 * Separation of duties: whoever moves money (OPERATOR) is not the person who signs off
 * reconciliation (RECONCILER). AUDITOR is read-only.
 */
public final class Roles {

    public static final String OPERATOR = "OPERATOR";
    public static final String RECONCILER = "RECONCILER";
    public static final String AUDITOR = "AUDITOR";

    private Roles() {
    }
}
