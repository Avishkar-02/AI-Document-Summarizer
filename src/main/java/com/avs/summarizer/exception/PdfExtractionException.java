package com.avs.summarizer.exception;

/**
 * Thrown when PDFBox can't extract usable text from an uploaded file -- a corrupt/malformed
 * PDF, a password-protected file, or (very commonly) a scanned/image-only PDF with no text
 * layer at all, which PDFBox will "succeed" on but return empty/near-empty text for.
 * Mapped to a 422 (Unprocessable Entity): the request was well-formed, but the content
 * genuinely can't be summarized. Kept distinct from validation errors (400) on purpose --
 * this is a content problem, not a malformed-request problem.
 */
public class PdfExtractionException extends RuntimeException {

    public PdfExtractionException(String message, Throwable cause) {
        super(message, cause);
    }

    public PdfExtractionException(String message) {
        super(message);
    }
}
