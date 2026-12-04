package com.ledger.account;

import org.springframework.stereotype.Component;

/**
 * The only way code outside this package may change a cached balance. Keeps
 * {@link Account#applyNetEffect(long)} package-private.
 */
@Component
public class BalanceUpdater {

    public void apply(Account lockedAccount, long signedDelta) {
        lockedAccount.applyNetEffect(signedDelta);
    }
}
