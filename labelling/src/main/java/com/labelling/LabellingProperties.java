package com.labelling;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param adminToken   shared secret for {@code /admin/**}, for scripts (operators in the portal use the ledger's token)
 * @param lease        how long a labeller holds a task before its slot can go to someone else
 * @param maxImport    items per import request
 */
@ConfigurationProperties("labelling")
public record LabellingProperties(
        String adminToken,
        @DefaultValue("10m") Duration lease,
        @DefaultValue("10000") int maxImport) {

    public LabellingProperties {
        if (adminToken == null || adminToken.length() < 16) {
            throw new IllegalArgumentException("labelling.admin-token must be set, at least 16 characters");
        }
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("labelling.lease must be positive");
        }
    }
}
