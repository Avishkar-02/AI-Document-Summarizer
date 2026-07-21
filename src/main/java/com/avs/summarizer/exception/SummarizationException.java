package com.avs.summarizer.exception;

/**
 * Thrown when summarization fails in a way that retrying won't fix: the Groq circuit breaker
 * is open (provider judged to be down), a non-transient error came back from the provider, or
 * retries were exhausted. Mapped to a 503 in GlobalExceptionHandler -- "the service you depend
 * on is unavailable right now", not a 500 ("something is broken in our own code").
 */
public class SummarizationException extends RuntimeException {

    public SummarizationException(String message) {
        super(message);
    }

    public SummarizationException(String message, Throwable cause) {
        super(message, cause);
    }
}
