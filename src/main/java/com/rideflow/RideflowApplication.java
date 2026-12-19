package com.rideflow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class RideflowApplication {
    public static void main(String[] args) {
        SpringApplication.run(RideflowApplication.class, args);
    }
}
