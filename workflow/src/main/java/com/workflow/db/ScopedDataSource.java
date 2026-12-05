package com.workflow.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Applies the thread's {@link DbScope} to every connection it hands out, as two session
 * settings the row-level security policies read. Every checkout overwrites both, so a pooled
 * connection never carries the previous borrower's scope.
 *
 * <p>Extends {@link DelegatingDataSource} so Spring Boot can still see the pool underneath (Flyway
 * derives its own owner connection from it).
 */
public class ScopedDataSource extends DelegatingDataSource {

    private static final String APPLY = "select set_config('workflow.tenant_id', ?, false), set_config('workflow.system', ?, false)";

    public ScopedDataSource(DataSource target) {
        super(target);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return scoped(super.getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return scoped(super.getConnection(username, password));
    }

    private static Connection scoped(Connection con) throws SQLException {
        DbScope.Scope scope = DbScope.current();
        try (PreparedStatement ps = con.prepareStatement(APPLY)) {
            ps.setString(1, scope.tenantId() == null ? "" : scope.tenantId().toString());
            ps.setString(2, scope.system() ? "on" : "off");
            ps.execute();
            return con;
        } catch (SQLException | RuntimeException e) {
            con.close();
            throw e;
        }
    }
}
