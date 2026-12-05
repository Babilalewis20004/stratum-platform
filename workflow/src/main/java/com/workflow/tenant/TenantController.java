package com.workflow.tenant;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The tenant an API key belongs to: lets a client check a key and show whose it is. */
@RestController
public class TenantController {

    @GetMapping("/api/v1/tenant")
    public Tenant current(HttpServletRequest request) {
        return TenantAuthFilter.tenant(request);
    }
}
