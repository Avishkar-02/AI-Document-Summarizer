package com.avs.summarizer.controller;

import com.avs.summarizer.dto.SummarizeRequest;
import com.avs.summarizer.dto.SummaryResponse;
import com.avs.summarizer.service.PdfExtractionService;
import com.avs.summarizer.service.SummarizationService;
import com.avs.summarizer.service.SummaryCacheService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * HTTP entry points for the summarizer. Deliberately thin: this class only does request/
 * response mapping and cache-check orchestration -- it holds no LLM or PDF logic itself,
 * that lives in SummarizationService / PdfExtractionService / SummaryCacheService
 * respectively, so each concern is independently testable and replaceable.
 *
 * REQUEST FLOW (both endpoints):
 *   1. Normalize input to plain text (pass-through for /text, PDFBox extraction for /pdf)
 *   2. Hash the text -> Redis cache lookup
 *   3. Cache hit  -> return immediately, cached=true, ZERO calls to Groq
 *   4. Cache miss -> SummarizationService calls Groq (with retry/circuit-breaker), the
 *                    result is written back to Redis with a TTL, cached=false is returned
 */
@RestController
@RequestMapping("/api/summarize")
public class SummarizerController {

    private final SummarizationService summarizationService;
    private final SummaryCacheService cacheService;
    private final PdfExtractionService pdfExtractionService;

    public SummarizerController(SummarizationService summarizationService,
                                 SummaryCacheService cacheService,
                                 PdfExtractionService pdfExtractionService) {
        this.summarizationService = summarizationService;
        this.cacheService = cacheService;
        this.pdfExtractionService = pdfExtractionService;
    }

    /**
     * Summarize raw text supplied directly in the request body.
     * @Valid triggers SummarizeRequest's bean-validation constraints (@NotBlank, @Size);
     * failures are caught by GlobalExceptionHandler and returned as a 400, never reaching
     * this method body at all.
     */
    @PostMapping("/text")
    public ResponseEntity<SummaryResponse> summarizeText(@Valid @RequestBody SummarizeRequest request) {
        return ResponseEntity.ok(summarizeWithCache(request.text()));
    }

    /**
     * Summarize an uploaded PDF file.
     * Uses multipart/form-data (not JSON) because we're accepting a binary file upload --
     * the standard, framework-supported way to do that in Spring MVC.
     */
    @PostMapping(value = "/pdf", consumes = "multipart/form-data")
    public ResponseEntity<SummaryResponse> summarizePdf(@RequestParam("file") MultipartFile file) {
        String extractedText = pdfExtractionService.extractText(file);
        return ResponseEntity.ok(summarizeWithCache(extractedText));
    }

    /**
     * Shared cache-check-then-summarize logic for both endpoints -- pulled out here rather
     * than duplicated in each controller method, since the caching strategy is identical
     * regardless of where the text originally came from.
     */
    private SummaryResponse summarizeWithCache(String text) {
        String cacheKey = cacheService.buildKey(text);

        String cached = cacheService.get(cacheKey);
        if (cached != null) {
            return new SummaryResponse(cached, true, "cache");
        }

        String summary = summarizationService.summarize(text);
        cacheService.put(cacheKey, summary);
        return new SummaryResponse(summary, false, "llama3-70b-8192");
    }
}
