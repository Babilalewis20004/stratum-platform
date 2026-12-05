package com.labelling.auth;

import com.labelling.LabellingProperties;
import com.labelling.labeller.Labeller;
import com.labelling.labeller.LabellerStore;
import com.labelling.web.Problems;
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
 *   <li>{@code /api/**}: a labeller, {@code Authorization: Bearer lb_…}. Available as
 *       {@link #labeller(HttpServletRequest)}.</li>
 *   <li>{@code /admin/**}: an operator, either signed in to the ledger ({@code Authorization:
 *       Bearer <ledger JWT>} with the OPERATOR role) or holding {@code X-Admin-Token}.
 *       Available as {@link #operator(HttpServletRequest)}.</li>
 * </ul>
 * Anything else is not served on this port (health and metrics are on the management port).
 */
@Component
public class AuthFilter extends OncePerRequestFilter {

    public static final String ADMIN_HEADER = "X-Admin-Token";
    public static final String ADMIN_TOKEN_OPERATOR = "admin-token";
    private static final String LABELLER = AuthFilter.class.getName() + ".labeller";
    private static final String OPERATOR = AuthFilter.class.getName() + ".operator";

    private final LabellerStore labellers;
    private final OperatorAuth operators;
    private final LabellingProperties props;
    private final Problems problems;

    public AuthFilter(LabellerStore labellers, OperatorAuth operators, LabellingProperties props, Problems problems) {
        this.labellers = labellers;
        this.operators = operators;
        this.props = props;
        this.problems = problems;
    }

    public static Labeller labeller(HttpServletRequest request) {
        Labeller l = (Labeller) request.getAttribute(LABELLER);
        if (l == null) {
            throw new IllegalStateException("No labeller on this request: is the path under /api?");
        }
        return l;
    }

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
                    problems.write(response, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized", "Wrong " + ADMIN_HEADER + ".", path);
                    return;
                }
                operator = ADMIN_TOKEN_OPERATOR;
            } else {
                switch (operators.verify(bearer(request))) {
                    case OperatorAuth.Outcome.Operator o -> operator = o.name();
                    case OperatorAuth.Outcome.Rejected(OperatorAuth.Failure why) when why == OperatorAuth.Failure.NOT_OPERATOR -> {
                        problems.write(response, HttpStatus.FORBIDDEN, "forbidden", "Forbidden",
                                "Operator endpoints need the OPERATOR role.", path);
                        return;
                    }
                    case OperatorAuth.Outcome.Rejected r -> {
                        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"labelling-admin\"");
                        problems.write(response, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                                "Sign in as a ledger operator (Authorization: Bearer <token>) or send " + ADMIN_HEADER + ".", path);
                        return;
                    }
                }
            }
            request.setAttribute(OPERATOR, operator);
            chain.doFilter(request, response);
        } else if (path.startsWith("/api/")) {
            Optional<Labeller> labeller = bearer(request).filter(k -> k.startsWith(ApiKeys.PREFIX)).flatMap(labellers::findByApiKey);
            if (labeller.isEmpty()) {
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"labelling\"");
                problems.write(response, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                        "A valid labeller API key is required: Authorization: Bearer lb_...", path);
                return;
            }
            request.setAttribute(LABELLER, labeller.get());
            chain.doFilter(request, response);
        } else {
            chain.doFilter(request, response);
        }
    }

    private static Optional<String> bearer(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        String token = header.substring(7).trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }
}
