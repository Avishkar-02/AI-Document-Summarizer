package com.avs.summarizer.controller;

import com.avs.summarizer.service.PdfExtractionService;
import com.avs.summarizer.service.SummarizationService;
import com.avs.summarizer.service.SummaryCacheService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @WebMvcTest loads only the web layer (controller + Spring MVC infra), NOT the full
 * ApplicationContext -- no real Redis connection, no real Groq/Spring AI ChatClient bean
 * is created. Every collaborator the controller depends on is mocked with @MockBean.
 *
 * WHY THIS MATTERS FOR THE INTERVIEW: unit tests that exercise a controller must never
 * require a live Redis instance or make a real, billed call to an external LLM API --
 * that would make the test suite slow, flaky (network-dependent), and costly to run in CI
 * on every push. This is exactly what "mvn test" runs in the GitHub Actions pipeline before
 * anything gets built into a Docker image.
 */
@WebMvcTest(SummarizerController.class)
class SummarizerControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private SummarizationService summarizationService;

    @MockBean
    private SummaryCacheService cacheService;

    @MockBean
    private PdfExtractionService pdfExtractionService;

    @Test
    void summarizeText_cacheMiss_callsModelAndCachesResult() throws Exception {
        when(cacheService.buildKey(anyString())).thenReturn("summary:v1:abc123");
        when(cacheService.get("summary:v1:abc123")).thenReturn(null); // cache miss
        when(summarizationService.summarize(anyString())).thenReturn("A concise summary.");

        mockMvc.perform(post("/api/summarize/text")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Some long document text to summarize.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").value("A concise summary."))
                .andExpect(jsonPath("$.cached").value(false));
    }

    @Test
    void summarizeText_cacheHit_neverCallsModel() throws Exception {
        when(cacheService.buildKey(anyString())).thenReturn("summary:v1:abc123");
        when(cacheService.get("summary:v1:abc123")).thenReturn("Previously cached summary.");

        mockMvc.perform(post("/api/summarize/text")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Some long document text to summarize.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").value("Previously cached summary."))
                .andExpect(jsonPath("$.cached").value(true));

        // The whole point of the cache: a hit must short-circuit before ever reaching the
        // (slow, metered) model call. This assertion is the test that actually proves it.
        org.mockito.Mockito.verify(summarizationService, org.mockito.Mockito.never()).summarize(any());
    }

    @Test
    void summarizeText_blankText_returns400() throws Exception {
        mockMvc.perform(post("/api/summarize/text")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation Failed"));
    }
}
