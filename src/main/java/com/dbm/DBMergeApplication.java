package com.dbm;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * DBMerge - database schema &amp; data comparison / synchronisation console.
 *
 * <p>Safety first: the tool never mutates a database unless the target has been
 * explicitly confirmed through the guard layers in {@code com.dbm.safety}.</p>
 */
@SpringBootApplication
@EnableAsync
@EnableScheduling
public class DBMergeApplication {

    public static void main(String[] args) {
        SpringApplication.run(DBMergeApplication.class, args);
    }
}
