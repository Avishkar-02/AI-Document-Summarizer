package com.avs.summarizer;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.retry.annotation.EnableRetry;

/**
 * Entry point.
 *
 * @EnableRetry is required for Resilience4j's Spring-annotation mode (@Retry/@CircuitBreaker
 * on service methods) to actually create AOP proxies around the annotated beans. Without it,
 * the annotations are silently ignored -- a common gotcha worth knowing for the interview.
 */
@SpringBootApplication
@EnableRetry
public class SummarizerApplication {

    public static void main(String[] args) {
        SpringApplication.run(SummarizerApplication.class, args);
    }
}
