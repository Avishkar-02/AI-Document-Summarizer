package com.avs.summarizer.dto;

import java.time.Instant;

/**
 * Uniform error shape for every 4xx/5xx this API returns.
 *
 * WHY THIS EXISTS: without it, an unhandled exception leaks a raw stack trace (or Spring's
 * default whitelabel error body) straight to the caller -- fine for local debugging, a real
 * problem for anything client-facing, and the exact "return a clear error response rather
 * than a raw stack trace" point called out for the Groq-failure scenario. Every branch in
 * GlobalExceptionHandler maps to exactly this shape so callers can parse errors uniformly
 * regardless of which failure occurred.
 */
public record ErrorResponse(
        Instant timestamp,
        int status,
        String error,
        String message,
        String path
) {
    public static ErrorResponse of(int status, String error, String message, String path) {
        return new ErrorResponse(Instant.now(), status, error, message, path);
    }
}
