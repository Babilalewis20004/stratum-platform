package com.workflow.engine;

import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class EngineConfig {

    /** Every timestamp the engine writes comes from here, so tests can move time forward. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Background polling, on its own thread; off in tests that drive {@link Engine#runDue()}
     * themselves. It polls every {@code poll-interval} (timers and retries come due by the
     * clock), and at once when signalled: a worker freed up while there was a backlog, or an
     * event or a decision made something due.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "workflow.engine.scheduler-enabled", havingValue = "true", matchIfMissing = true)
    static class Poller implements SmartLifecycle {

        private static final Logger log = LoggerFactory.getLogger(Poller.class);

        private final Engine engine;
        private final EngineProperties props;
        private volatile Thread thread;

        Poller(Engine engine, EngineProperties props) {
            this.engine = engine;
            this.props = props;
        }

        @Override
        public void start() {
            thread = Thread.ofPlatform().name("engine-poller").daemon().start(this::loop);
        }

        private void loop() {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    engine.poll();
                } catch (RuntimeException e) {
                    log.warn("Poll failed; trying again in {}", props.pollInterval(), e);
                }
                try {
                    if (props.wakeUp()) {
                        engine.signal().await(props.pollInterval());
                    } else {
                        Thread.sleep(props.pollInterval());
                    }
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        @Override
        public void stop() {
            Thread t = thread;
            if (t != null) {
                t.interrupt();
                try {
                    t.join(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public boolean isRunning() {
            Thread t = thread;
            return t != null && t.isAlive();
        }
    }
}
