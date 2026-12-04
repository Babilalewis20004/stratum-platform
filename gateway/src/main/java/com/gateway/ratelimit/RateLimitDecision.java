package com.gateway.ratelimit;

/**
 * Outcome of one rate-limit check. The header fields describe the most restrictive bucket:
 * when allowed, the one with the fewest tokens left; when refused, the one that takes longest
 * to recover.
 *
 * @param limit            capacity of that bucket ({@code RateLimit-Limit})
 * @param remaining        whole tokens left in it ({@code RateLimit-Remaining})
 * @param resetMillis      time until it is full again ({@code RateLimit-Reset})
 * @param retryAfterMillis when refused, time until the request would be allowed ({@code Retry-After})
 */
public record RateLimitDecision(boolean allowed, long limit, long remaining, long resetMillis, long retryAfterMillis) {}
