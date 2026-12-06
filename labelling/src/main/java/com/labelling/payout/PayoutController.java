package com.labelling.payout;

import com.labelling.auth.AuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operators run and retry payouts; labellers see their own. */
@RestController
public class PayoutController {

    private final PayoutService payouts;

    public PayoutController(PayoutService payouts) {
        this.payouts = payouts;
    }

    /** Pays everyone's unpaid work in the project (and sends again any payout still pending). */
    @PostMapping("/admin/projects/{id}/payouts")
    public PayoutService.Run run(@PathVariable UUID id, HttpServletRequest request) {
        return payouts.run(id, AuthFilter.operator(request));
    }

    @GetMapping("/admin/projects/{id}/payouts")
    public List<PayoutService.Payout> list(@PathVariable UUID id) {
        return payouts.forProject(id);
    }

    @GetMapping("/admin/payouts/{payoutId}")
    public PayoutService.Payout get(@PathVariable UUID payoutId) {
        return payouts.get(payoutId);
    }

    /** Sends a failed payout again, with the same idempotency key. */
    @PostMapping("/admin/payouts/{payoutId}/retry")
    public PayoutService.Payout retry(@PathVariable UUID payoutId) {
        return payouts.retry(payoutId);
    }

    /** A labeller's own payouts, newest first. */
    @GetMapping("/api/v1/payouts")
    public List<PayoutService.Payout> mine(HttpServletRequest request) {
        return payouts.forLabeller(AuthFilter.labeller(request).id());
    }
}
