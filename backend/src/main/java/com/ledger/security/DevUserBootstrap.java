package com.ledger.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Creates one user per role on startup if they don't exist yet, for local development and
 * tests. Disable in any real deployment ({@code ledger.security.bootstrap-users=false}) and
 * provision users properly instead. Passwords never live in migrations or source control
 * as hashes; they come from configuration and are hashed here.
 */
@Component
@ConditionalOnProperty(name = "ledger.security.bootstrap-users", havingValue = "true", matchIfMissing = true)
class DevUserBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DevUserBootstrap.class);

    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final String operatorPassword;
    private final String reconcilerPassword;
    private final String auditorPassword;

    DevUserBootstrap(JdbcClient jdbc, PasswordEncoder encoder,
                     @Value("${ledger.security.operator-password:operator}") String operatorPassword,
                     @Value("${ledger.security.reconciler-password:reconciler}") String reconcilerPassword,
                     @Value("${ledger.security.auditor-password:auditor}") String auditorPassword) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.operatorPassword = operatorPassword;
        this.reconcilerPassword = reconcilerPassword;
        this.auditorPassword = auditorPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        create("operator", operatorPassword, Roles.OPERATOR);
        create("reconciler", reconcilerPassword, Roles.RECONCILER);
        create("auditor", auditorPassword, Roles.AUDITOR);
    }

    private void create(String username, String password, String roles) {
        int inserted = jdbc.sql("""
                        insert into app_users (username, password_hash, roles) values (?, ?, ?)
                        on conflict (username) do nothing""")
                .params(username, encoder.encode(password), roles)
                .update();
        if (inserted > 0) {
            log.warn("Bootstrapped development user '{}' with role {}. Disable ledger.security.bootstrap-users "
                    + "outside development.", username, roles);
        }
    }
}
