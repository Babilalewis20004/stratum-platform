package com.gateway;

import org.springframework.boot.SpringApplication;

/** Runs the gateway locally against a throwaway Redis container (ledger on :8080). */
public class TestGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.from(GatewayApplication::main).with(TestcontainersConfiguration.class).run(args);
    }
}
