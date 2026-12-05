package com.labelling;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ClockConfig {

    /** Every timestamp the service writes comes from here, so tests can move time forward. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
