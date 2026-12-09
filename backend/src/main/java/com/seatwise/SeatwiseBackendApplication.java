package com.seatwise;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class SeatwiseBackendApplication {

    public static void main(String[] args) {
        SpringApplication.run(SeatwiseBackendApplication.class, args);
    }

}
