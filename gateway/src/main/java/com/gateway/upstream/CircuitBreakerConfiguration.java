package com.gateway.upstream;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * One circuit breaker for the ledger, shared by all its routes: the breaker tracks the health
 * of the upstream, not of one endpoint.
 *
 * <p>What counts as a failure is chosen on the routes ({@code statusCodes: 502,503,504}) plus
 * timeouts and connection errors, which always count. A ledger {@code 500} does not count: it
 * is an application bug on one endpoint, and must not take every route down with it.
 */
@Configuration(proxyBeanMethods = false)
public class CircuitBreakerConfiguration {

    private static final Logger log = LoggerFactory.getLogger(CircuitBreakerConfiguration.class);

    @Bean
    Customizer<ReactiveResilience4JCircuitBreakerFactory> ledgerCircuitBreaker(UpstreamProperties props) {
        CircuitBreakerConfig breaker = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(props.slidingWindow())
                .minimumNumberOfCalls(props.minimumCalls())
                .failureRateThreshold(props.failureRatePercent())
                .waitDurationInOpenState(props.openFor())
                .permittedNumberOfCallsInHalfOpenState(props.halfOpenCalls())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        TimeLimiterConfig timeLimiter = TimeLimiterConfig.custom()
                .timeoutDuration(props.timeLimit())
                .cancelRunningFuture(true)
                .build();
        return factory -> {
            factory.configure(builder -> builder.circuitBreakerConfig(breaker).timeLimiterConfig(timeLimiter),
                    UpstreamProperties.LEDGER);
            // once(): the customizer may run every time the breaker is looked up; register the
            // listener a single time per breaker.
            factory.addCircuitBreakerCustomizer(
                    Customizer.once(CircuitBreakerConfiguration::logTransitions, CircuitBreaker::getName),
                    UpstreamProperties.LEDGER);
        };
    }

    private static void logTransitions(CircuitBreaker breaker) {
        breaker.getEventPublisher().onStateTransition(e -> log.warn(
                "Circuit breaker '{}': {} -> {}", e.getCircuitBreakerName(),
                e.getStateTransition().getFromState(), e.getStateTransition().getToState()));
    }
}
