package com.workflow.tenant;

import com.workflow.WorkflowProperties;
import com.workflow.db.DbScope;
import com.workflow.web.Problems;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates every API call:
 * <ul>
 *   <li>{@code /api/**}: {@code Authorization: Bearer wf_…}, a tenant's API key. The tenant is
 *       then available as {@link #tenant(HttpServletRequest)}, and every query is scoped to it.</li>
 *   <li>{@code /admin/**}: an operator, either signed in to the ledger ({@code Authorization:
 *       Bearer <ledger JWT>} with the OPERATOR role, as the portal sends) or holding the shared
 *       {@code X-Admin-Token} (scripts). Who it was is {@link #operator(HttpServletRequest)}.</li>
 * </ul>
 * Anything else (health) is open.
 */
@Component
public class TenantAuthFilter extends OncePerRequestFilter {

    private static final String ATTRIBUTE = TenantAuthFilter.class.getName() + ".tenant";
    private static final String OPERATOR = TenantAuthFilter.class.getName() + ".operator";
    /** {@link #operator} for a request that used the shared secret rather than a person's token. */
    public static final String ADMIN_TOKEN_OPERATOR = "admin-token";
    public static final String ADMIN_HEADER = "X-Admin-Token";

    private final TenantStore tenants;
    private final WorkflowProperties props;
    private final Problems problems;
    private final OperatorAuth operators;

    public TenantAuthFilter(TenantStore tenants, WorkflowProperties props, Problems problems, OperatorAuth operators) {
        this.operators = operators;
        this.tenants = tenants;
        this.props = props;
        this.problems = problems;
    }

    public static Tenant tenant(HttpServletRequest request) {
        Tenant t = (Tenant) request.getAttribute(ATTRIBUTE);
        if (t == null) {
            throw new IllegalStateException("No tenant on this request: is the path under /api?");
        }
        return t;
    }

    /** The operator behind an {@code /admin} request: a ledger username, or {@link #ADMIN_TOKEN_OPERATOR}. */
    public static String operator(HttpServletRequest request) {
        String o = (String) request.getAttribute(OPERATOR);
        if (o == null) {
            throw new IllegalStateException("No operator on this request: is the path under /admin?");
        }
        return o;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.startsWith("/admin/")) {
            String operator;
            if (request.getHeader(ADMIN_HEADER) != null) {
                if (!ApiKeys.sameSecret(request.getHeader(ADMIN_HEADER), props.adminToken())) {
                    problems.write(response, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                            "Wrong " + ADMIN_HEADER + ".", path);
                    return;
                }
                operator = ADMIN_TOKEN_OPERATOR;
            } else {
                switch (operators.verify(rawBearer(request))) {
                    case OperatorAuth.Outcome.Operator o -> operator = o.name();
                    case OperatorAuth.Outcome.Rejected(OperatorAuth.Failure why) when why == OperatorAuth.Failure.NOT_OPERATOR -> {
                        problems.write(response, HttpStatus.FORBIDDEN, "forbidden", "Forbidden",
                                "Operator endpoints need the OPERATOR role.", path);
                        return;
                    }
                    case OperatorAuth.Outcome.Rejected r -> {
                        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"workflow-admin\"");
                        problems.write(response, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                                "Sign in as a ledger operator (Authorization: Bearer <token>) or send " + ADMIN_HEADER + ".", path);
                        return;
                    }
                }
            }
            request.setAttribute(OPERATOR, operator);
            // The operator works across tenants.
            unwrap(() -> DbScope.asSystem(() -> proceed(chain, request, response)));
        } else if (path.startsWith("/api/")) {
            // Finding the key's tenant means searching all tenants; nothing after it does.
            Optional<Tenant> tenant = DbScope.asSystem(() -> bearer(request).flatMap(tenants::findByApiKey));
            if (tenant.isEmpty()) {
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"workflow\"");
                problems.write(response, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                        "A valid tenant API key is required: Authorization: Bearer wf_...", path);
                return;
            }
            request.setAttribute(ATTRIBUTE, tenant.get());
            // From here on, Postgres shows this request only this tenant's rows, whatever the code asks for.
            unwrap(() -> DbScope.asTenant(tenant.get().id(), () -> proceed(chain, request, response)));
        } else {
            chain.doFilter(request, response);
        }
    }

    /** Carries the chain's checked exceptions through the scope's Runnable. */
    private static final class Checked extends RuntimeException {
        Checked(Exception cause) {
            super(cause);
        }
    }

    private static void proceed(FilterChain chain, HttpServletRequest request, HttpServletResponse response) {
        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException e) {
            throw new Checked(e);
        }
    }

    private static void unwrap(Runnable scoped) throws IOException, ServletException {
        try {
            scoped.run();
        } catch (Checked c) {
            if (c.getCause() instanceof IOException io) {
                throw io;
            }
            throw (ServletException) c.getCause();
        }
    }

    private static Optional<String> bearer(HttpServletRequest request) {
        return rawBearer(request).filter(key -> key.startsWith(ApiKeys.PREFIX));
    }

    private static Optional<String> rawBearer(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        String token = header.substring(7).trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }
}
