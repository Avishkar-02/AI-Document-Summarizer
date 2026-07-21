package com.avs.summarizer.service;

import com.avs.summarizer.exception.SummarizationException;
import com.avs.summarizer.exception.TransientAiException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns the actual LLM interaction: prompt construction, calling Groq via Spring AI's
 * ChatClient, and the chunking strategy for documents too large to summarize in one pass.
 *
 * WHY THIS IS SEPARATE FROM THE CONTROLLER: SummarizerController's job is HTTP concerns
 * (request/response mapping, status codes). Prompt design and model-invocation strategy is
 * a distinct responsibility that deserves its own class -- and one that's independently
 * unit-testable with a mocked ChatClient, without spinning up the web layer at all.
 */
@Service
public class SummarizationService {

    private static final Logger log = LoggerFactory.getLogger(SummarizationService.class);

    private final ChatClient chatClient;

    /**
     * System prompt is a constant, not user-suppliable input. Keeping the instruction fixed
     * and separate from the user message (rather than concatenating everything into one
     * string) means the summarization instruction can't be diluted or overridden by
     * something adversarial embedded in the document text itself -- a basic prompt-injection
     * consideration worth mentioning if asked.
     */
    private static final String SYSTEM_PROMPT =
            "You are a concise summarization assistant. Summarize the following text in " +
            "3-5 sentences. Only use information present in the text -- do not add facts, " +
            "opinions, or outside knowledge that is not stated in the source.";

    private static final String REDUCE_PROMPT =
            "You are a concise summarization assistant. Below are several partial summaries " +
            "of consecutive sections of the same document. Combine them into a single, " +
            "coherent 3-5 sentence summary of the whole document, removing redundancy " +
            "between sections.";

    /**
     * Character-based threshold (not a true token count -- see chunkText's comment) above
     * which a document is chunked and summarized map-reduce style instead of in one pass.
     * llama3-70b-8192's context window is 8192 tokens; roughly 4 characters/token in
     * English text puts a rough usable ceiling well above this, but this threshold is
     * intentionally conservative to leave headroom for the system prompt, the reduce-step
     * overhead, and non-English text (which tokenizes less efficiently per character).
     */
    private static final int CHUNK_THRESHOLD_CHARS = 12_000;
    private static final int CHUNK_SIZE_CHARS = 8_000;

    public SummarizationService(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    /**
     * Entry point used by the controller. Chooses single-pass vs map-reduce chunking based
     * on document length, then delegates the actual model call(s) to callModel(), which
     * carries the resilience annotations.
     */
    public String summarize(String documentText) {
        if (documentText.length() <= CHUNK_THRESHOLD_CHARS) {
            return callModel(SYSTEM_PROMPT, documentText);
        }
        return summarizeLongDocument(documentText);
    }

    /**
     * MAP-REDUCE SUMMARIZATION for documents beyond the single-pass threshold:
     *   MAP:    split the document into fixed-size chunks, summarize each chunk independently
     *   REDUCE: summarize the concatenated chunk-summaries into one final summary
     *
     * This is the direct answer to "what happens with a document too large for the context
     * window" -- naive truncation silently drops content past the cutoff; map-reduce
     * actually reads and reflects the entire document, at the cost of more LLM calls
     * (and therefore more latency/cost) than a single-pass summary.
     */
    private String summarizeLongDocument(String documentText) {
        List<String> chunks = chunkText(documentText, CHUNK_SIZE_CHARS);
        log.info("Document length {} chars exceeds threshold; chunked into {} pieces for map-reduce summarization",
                documentText.length(), chunks.size());

        List<String> chunkSummaries = new ArrayList<>(chunks.size());
        for (String chunk : chunks) {
            chunkSummaries.add(callModel(SYSTEM_PROMPT, chunk));
        }

        String combined = String.join("\n\n---\n\n", chunkSummaries);
        return callModel(REDUCE_PROMPT, combined);
    }

    /**
     * Splits on paragraph boundaries where possible, falling back to a hard character cut
     * if a single paragraph itself exceeds the chunk size. This is a character-length
     * approximation of a token-aware splitter -- a production system handling many
     * languages/tokenizers would use the model provider's actual tokenizer to size chunks
     * precisely; this is the pragmatic, dependency-free version appropriate for a v1.
     */
    private List<String> chunkText(String text, int chunkSize) {
        List<String> chunks = new ArrayList<>();
        String[] paragraphs = text.split("\n\n+");
        StringBuilder current = new StringBuilder();

        for (String paragraph : paragraphs) {
            if (current.length() + paragraph.length() > chunkSize && current.length() > 0) {
                chunks.add(current.toString());
                current = new StringBuilder();
            }
            if (paragraph.length() > chunkSize) {
                // A single paragraph alone exceeds chunk size (unusual, but possible with
                // poorly-formatted PDF extraction) -- hard-cut it rather than looping forever.
                for (int i = 0; i < paragraph.length(); i += chunkSize) {
                    chunks.add(paragraph.substring(i, Math.min(i + chunkSize, paragraph.length())));
                }
            } else {
                current.append(paragraph).append("\n\n");
            }
        }
        if (current.length() > 0) {
            chunks.add(current.toString());
        }
        return chunks;
    }

    /**
     * The actual outbound call to Groq, wrapped in Resilience4j's Retry + CircuitBreaker.
     *
     * ANNOTATION ORDER MATTERS: Resilience4j applies decorators from the annotation closest
     * to the method outward, so with @CircuitBreaker above @Retry here, the effective order
     * is CircuitBreaker(Retry(actual call)) -- the circuit breaker sees the *outcome after
     * all retries*, and only counts it as one failure toward the failure-rate threshold, not
     * three. That's deliberate: we want the breaker tracking "is this dependency healthy",
     * not "did any individual attempt fail".
     *
     * fallbackMethod is invoked when the circuit is OPEN (CallNotPermittedException) or when
     * retries are exhausted -- both cases translate to the same caller-facing outcome: we
     * currently cannot get a summary from the provider.
     */
    @CircuitBreaker(name = "groqChat", fallbackMethod = "fallback")
    @Retry(name = "groqChat")
    public String callModel(String systemPrompt, String userContent) {
        try {
            return chatClient.prompt()
                    .system(systemPrompt)
                    .user(userContent)
                    .call()
                    .content();
        } catch (ResourceAccessException e) {
            // Network-level failure (timeout, connection refused/reset) -- classic transient
            // condition, worth retrying.
            throw new TransientAiException("Network error calling Groq", e);
        } catch (HttpServerErrorException e) {
            // 5xx from Groq itself -- their side, likely transient (momentary overload).
            throw new TransientAiException("Groq returned a server error: " + e.getStatusCode(), e);
        }
        // Note: a 4xx (bad request, invalid API key, etc.) is intentionally NOT caught here --
        // it propagates as-is and is NOT retried (it isn't a TransientAiException), since
        // retrying a malformed request three times just delays an inevitable identical failure.
        // It will surface via GlobalExceptionHandler's generic Exception handler as a 500,
        // which is the correct signal that something in OUR configuration/request is wrong,
        // as opposed to a 503 meaning "Groq is temporarily unavailable".
    }

    /**
     * Resilience4j fallback signature must mirror the guarded method's parameters plus a
     * Throwable. Invoked when the circuit is open (fail-fast, no call attempted at all) or
     * when every retry attempt has been exhausted.
     */
    @SuppressWarnings("unused")
    private String fallback(String systemPrompt, String userContent, Throwable t) {
        if (t instanceof CallNotPermittedException) {
            log.warn("Groq circuit breaker is OPEN -- failing fast without calling the provider");
            throw new SummarizationException(
                    "Summarization is temporarily unavailable (upstream provider circuit open). Please retry shortly.");
        }
        log.error("Summarization failed after retries exhausted", t);
        throw new SummarizationException("Summarization is temporarily unavailable. Please retry shortly.", t);
    }
}
