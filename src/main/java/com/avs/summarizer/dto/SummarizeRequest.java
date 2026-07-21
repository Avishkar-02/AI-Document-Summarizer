package com.avs.summarizer.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for POST /api/summarize/text.
 *
 * A Java record is used instead of a class with Lombok/manual getters: it's immutable,
 * gives us equals/hashCode/toString for free, and there's genuinely nothing here besides
 * "carry one validated string from the HTTP layer into the service layer" -- a record is
 * the least amount of code that correctly expresses that.
 *
 * @param text the raw document text to summarize. Bounded at 50,000 characters as a coarse
 *             guard against sending something wildly beyond the model's context window --
 *             this is the "naive v1" guard; see SummarizationService for the chunking
 *             discussion for documents that legitimately need to be longer than this.
 */
public record SummarizeRequest(

        @NotBlank(message = "text must not be blank")
        @Size(max = 50_000, message = "text must not exceed 50,000 characters")
        String text
) {
}
