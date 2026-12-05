package com.workflow.engine;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
public class EngineConfig {

    /** Every timestamp the engine writes comes from here, so tests can move time forward. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Background polling; off in tests that drive {@link Engine#runDue()} themselves. */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "workflow.engine.scheduler-enabled", havingValue = "true", matchIfMissing = true)
    static class Poller {

        private final Engine engine;

        Poller(Engine engine) {
            this.engine = engine;
        }

        @Scheduled(fixedDelayString = "${workflow.engine.poll-interval:500ms}")
        void poll() {
            engine.poll();
        }
    }
}
