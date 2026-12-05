package com.labelling;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class LabellingApplication {

    public static void main(String[] args) {
        SpringApplication.run(LabellingApplication.class, args);
    }
}
