package com.gateway.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gateway.TestTokens;
import com.gateway.ratelimit.RateLimitProperties;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class CallerResolverTest {

    static CallerResolver resolver(int trustedProxies) {
        var limits = new RateLimitProperties("rl", true, Duration.ofMillis(250), trustedProxies, Duration.ofSeconds(10), Map.of());
        return new CallerResolver(limits, new JwtProperties(TestTokens.SECRET, "ledger", true));
    }

    static Caller resolve(String authorization) {
        return resolve(resolver(0), authorization, null);
    }

    static Caller resolve(CallerResolver resolver, String authorization, String forwardedFor) {
        var request = MockServerHttpRequest.get("/api/v1/accounts")
                .remoteAddress(new InetSocketAddress("10.0.0.9", 50_000));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (forwardedFor != null) {
            request.header("X-Forwarded-For", forwardedFor);
        }
        return resolver.resolve(MockServerWebExchange.from(request));
    }

    @Test
    void aValidTokenGivesAVerifiedSubjectAndItsRoles() {
        Caller c = resolve("Bearer " + TestTokens.valid("auditor", "AUDITOR"));
        assertThat(c.verified()).isTrue();
        assertThat(c.subject()).isEqualTo("auditor");
        assertThat(c.roles()).containsExactly("AUDITOR");
        assertThat(c.clientId()).isEqualTo("sub:auditor");
    }

    @Test
    void everyTokenForOneUserSharesOneIdentity() {
        assertThat(resolve("Bearer " + TestTokens.valid("op", "OPERATOR")).clientId())
                .isEqualTo(resolve("Bearer " + TestTokens.valid("op", "OPERATOR")).clientId());
    }

    @Test
    void forgedExpiredOrForeignTokensAreUnverified() {
        for (String token : new String[] {
                TestTokens.signedWith("an-attacker-s-own-secret-0123456789abcdef", "auditor", "AUDITOR"),
                TestTokens.expired("auditor", "AUDITOR"),
                TestTokens.fromIssuer("someone-else", "auditor", "AUDITOR"),
                "not.a.jwt"}) {
            Caller c = resolve("Bearer " + token);
            assertThat(c.verified()).as(token).isFalse();
            assertThat(c.invalidToken()).as("refused at the edge").isTrue();
            assertThat(c.roles()).as("a claimed role earns nothing").containsExactly(Caller.UNVERIFIED);
            assertThat(c.clientId()).startsWith("cred:");
        }
    }

    @Test
    void aTokenCannotClaimTheUnverifiedPseudoRole() {
        assertThat(resolve("Bearer " + TestTokens.valid("x", "UNVERIFIED", "AUDITOR")).roles()).containsExactly("AUDITOR");
    }

    @Test
    void basicCredentialsAreBucketedByHashNeverByTheClaimedName() {
        Caller real = resolve("Basic b3BlcmF0b3I6b3BlcmF0b3I=");   // operator:operator
        Caller guess = resolve("Basic b3BlcmF0b3I6d3Jvbmc=");      // operator:wrong
        assertThat(real.verified()).isFalse();
        assertThat(real.invalidToken()).as("Basic is for the ledger to judge").isFalse();
        assertThat(real.clientId()).startsWith("cred:").doesNotContain("operator");
        assertThat(real.clientId()).isNotEqualTo(guess.clientId());
    }

    @Test
    void anonymousCallersAreIdentifiedByAddress() {
        Caller c = resolve(null);
        assertThat(c.clientId()).isEqualTo("ip:10.0.0.9");
        assertThat(c.roles()).containsExactly(Caller.UNVERIFIED);
    }

    @Test
    void xForwardedForIsIgnoredUnlessAProxyIsTrusted() {
        assertThat(resolve(resolver(0), null, "203.0.113.5").ip()).isEqualTo("10.0.0.9");
    }

    @Test
    void behindOneTrustedProxyOnlyTheEntryItAppendedCounts() {
        // The client sent "X-Forwarded-For: 1.2.3.4"; our proxy appended the real peer.
        assertThat(resolve(resolver(1), null, "1.2.3.4, 198.51.100.20").ip()).isEqualTo("198.51.100.20");
    }

    @Test
    void refusesToStartWithAShortSecret() {
        var limits = new RateLimitProperties("rl", true, Duration.ofMillis(250), 0, Duration.ofSeconds(10), Map.of());
        assertThatThrownBy(() -> new CallerResolver(limits, new JwtProperties("short", "ledger", true)))
                .hasMessageContaining("32 bytes");
    }
}
