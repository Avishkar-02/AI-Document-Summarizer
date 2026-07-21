package com.avs.summarizer.dto;

/**
 * Response returned by both /api/summarize/text and /api/summarize/pdf.
 *
 * @param summary the generated (or cached) summary text
 * @param cached  true if this summary was served from Redis without calling Groq at all --
 *                exposed to the caller (and useful in logs/metrics) so cache-hit-rate is
 *                observable from outside the service, not just inferred from latency.
 * @param model   which model actually produced this summary. Included because the cache key
 *                strategy is content+prompt-version based (see SummaryCacheService) -- if the
 *                model or prompt version changes later, callers can see which version answered.
 */
public record SummaryResponse(
        String summary,
        boolean cached,
        String model
) {
}
