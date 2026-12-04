package com.ledger.security;

import java.util.Arrays;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

/** Loads users from the {@code app_users} table. */
@Service
public class AppUserDetailsService implements UserDetailsService {

    private final JdbcClient jdbc;

    public AppUserDetailsService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        record Row(String username, String passwordHash, String roles, boolean enabled) {
        }
        Row row = jdbc.sql("select username, password_hash, roles, enabled from app_users where username = ?")
                .param(username)
                .query(Row.class)
                .optional()
                .orElseThrow(() -> new UsernameNotFoundException(username));
        return User.withUsername(row.username())
                .password(row.passwordHash())
                .roles(Arrays.stream(row.roles().split(",")).map(String::trim).toArray(String[]::new))
                .disabled(!row.enabled())
                .build();
    }
}
