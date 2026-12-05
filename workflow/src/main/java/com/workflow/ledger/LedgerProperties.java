package com.workflow.ledger;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How the engine reaches the ledger. Service to service, directly (not through the public
 * gateway). The account needs the OPERATOR role to reverse transactions; in development it is
 * the bootstrapped {@code operator} user, in production a dedicated service account.
 */
@ConfigurationProperties("workflow.ledger")
public record LedgerProperties(
        @DefaultValue("http://localhost:8080") String baseUrl,
        @DefaultValue("operator") String username,
        @DefaultValue("operator") String password,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("10s") Duration readTimeout) {}
