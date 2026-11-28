package com.dtc;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Design to Cost -- Spring Boot backend (Milestone 1).
 *
 * Same API, same PostgreSQL tables and same login tokens as the Node backend
 * (Database\backend\backend\server.js), so the HTML app works unchanged.
 * Runs on port 8080 next to Node on 4000 until you switch over.
 */
@SpringBootApplication
public class DtcApplication {
    public static void main(String[] args) {
        SpringApplication.run(DtcApplication.class, args);
    }
}
