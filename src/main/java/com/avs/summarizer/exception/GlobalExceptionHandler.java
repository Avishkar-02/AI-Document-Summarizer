package com.avs.summarizer.exception;

import com.avs.summarizer.dto.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.stream.Collectors;

/**
 * Centralizes exception -> HTTP response mapping for the whole API.
 *
 * WHY @RestControllerAdvice instead of try/catch in every controller method: it keeps
 * SummarizerController free of error-formatting boilerplate and guarantees every error
 * path returns the same ErrorResponse shape, in one place, instead of each endpoint
 * potentially drifting into slightly different error formats over time.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** Bean Validation failures on @Valid request bodies (e.g. blank/too-long text). */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException ex,
                                                           HttpServletRequest request) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(
                ErrorResponse.of(HttpStatus.BAD_REQUEST.value(), "Validation Failed", message, request.getRequestURI())
        );
    }

    /** Uploaded file exceeded spring.servlet.multipart.max-file-size. */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> handleUploadTooLarge(MaxUploadSizeExceededException ex,
                                                               HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(
                ErrorResponse.of(HttpStatus.PAYLOAD_TOO_LARGE.value(), "Payload Too Large",
                        "Uploaded file exceeds the maximum allowed size (15MB).", request.getRequestURI())
        );
    }

    /** PDF was well-formed as a request but its content couldn't be turned into usable text. */
    @ExceptionHandler(PdfExtractionException.class)
    public ResponseEntity<ErrorResponse> handlePdfExtraction(PdfExtractionException ex,
                                                              HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(
                ErrorResponse.of(HttpStatus.UNPROCESSABLE_ENTITY.value(), "Unprocessable Document",
                        ex.getMessage(), request.getRequestURI())
        );
    }

    /**
     * Groq is down / circuit open / retries exhausted. 503, not 500 -- this tells the caller
     * "the dependency we rely on is unavailable, try again later", which is both more accurate
     * and more actionable than a generic 500 that implies our own code is broken.
     */
    @ExceptionHandler(SummarizationException.class)
    public ResponseEntity<ErrorResponse> handleSummarizationFailure(SummarizationException ex,
                                                                     HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                ErrorResponse.of(HttpStatus.SERVICE_UNAVAILABLE.value(), "Summarization Unavailable",
                        ex.getMessage(), request.getRequestURI())
        );
    }

    /**
     * Last-resort catch-all. Deliberately generic in the response body -- we never leak
     * internal exception messages/stack traces to the caller for unexpected failures, only
     * to the server logs (logged at the throw site / by Spring's default error logging).
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception ex, HttpServletRequest request) {
        return ResponseEntity.internalServerError().body(
                ErrorResponse.of(HttpStatus.INTERNAL_SERVER_ERROR.value(), "Internal Server Error",
                        "An unexpected error occurred.", request.getRequestURI())
        );
    }
}
