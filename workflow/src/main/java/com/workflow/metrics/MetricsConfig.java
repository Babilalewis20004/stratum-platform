package com.workflow.metrics;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Runs {@link BacklogGauges#refresh()} in the background. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class MetricsConfig {
}
