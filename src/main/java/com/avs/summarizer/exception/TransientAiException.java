package com.avs.summarizer.exception;

/**
 * Thrown when a call to Groq fails in a way that is *probably* transient: a network blip,
 * a momentary timeout, or a 429/5xx from the provider. This type exists specifically so
 * Resilience4j's @Retry can be scoped to retry ONLY these failures (configured in
 * application.properties: resilience4j.retry.instances.groqChat.retry-exceptions).
 *
 * We deliberately do NOT retry on every exception: a 400 caused by a malformed prompt will
 * fail identically on attempt 2 and 3 -- retrying it just adds latency for a guaranteed
 * failure. Only genuinely transient conditions get wrapped in this type; see
 * SummarizationService for where that classification happens.
 */
public class TransientAiException extends RuntimeException {

    public TransientAiException(String message, Throwable cause) {
        super(message, cause);
    }
}
