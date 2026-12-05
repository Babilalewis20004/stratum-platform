package com.workflow.tenant;

import com.workflow.WorkflowProperties;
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
 *   <li>{@code /admin/**}: {@code X-Admin-Token}, the operator's shared secret.</li>
 * </ul>
 * Anything else (health) is open.
 */
@Component
public class TenantAuthFilter extends OncePerRequestFilter {

    private static final String ATTRIBUTE = TenantAuthFilter.class.getName() + ".tenant";
    public static final String ADMIN_HEADER = "X-Admin-Token";

    private final TenantStore tenants;
    private final WorkflowProperties props;
    private final Problems problems;

    public TenantAuthFilter(TenantStore tenants, WorkflowProperties props, Problems problems) {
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

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.startsWith("/admin/")) {
            if (!ApiKeys.sameSecret(request.getHeader(ADMIN_HEADER), props.adminToken())) {
                problems.write(response, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                        "A valid " + ADMIN_HEADER + " header is required.", path);
                return;
            }
        } else if (path.startsWith("/api/")) {
            Optional<Tenant> tenant = bearer(request).flatMap(tenants::findByApiKey);
            if (tenant.isEmpty()) {
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"workflow\"");
                problems.write(response, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                        "A valid tenant API key is required: Authorization: Bearer wf_...", path);
                return;
            }
            request.setAttribute(ATTRIBUTE, tenant.get());
        }
        chain.doFilter(request, response);
    }

    private static Optional<String> bearer(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        String key = header.substring(7).trim();
        return key.startsWith(ApiKeys.PREFIX) ? Optional.of(key) : Optional.empty();
    }
}
