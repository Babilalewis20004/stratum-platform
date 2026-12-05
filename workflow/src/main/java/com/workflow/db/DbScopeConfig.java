package com.workflow.db;

import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class DbScopeConfig {

    /** Every user of the application's DataSource (JdbcClient, transactions) gets scoped connections. */
    @Bean
    static BeanPostProcessor scopedDataSource() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                return bean instanceof DataSource ds && !(bean instanceof ScopedDataSource) ? new ScopedDataSource(ds) : bean;
            }
        };
    }
}
