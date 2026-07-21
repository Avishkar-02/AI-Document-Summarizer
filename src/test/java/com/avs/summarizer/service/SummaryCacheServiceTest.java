package com.avs.summarizer.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Pure unit test with a mocked StringRedisTemplate -- no real Redis connection required,
 * so this runs in CI without any external dependency (unlike an integration test, which
 * would need Testcontainers or a real Redis instance).
 */
class SummaryCacheServiceTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOperations;
    private SummaryCacheService cacheService;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        cacheService = new SummaryCacheService(redisTemplate);
    }

    @Test
    void buildKey_isDeterministic_forSameInput() {
        String key1 = cacheService.buildKey("hello world");
        String key2 = cacheService.buildKey("hello world");
        assertThat(key1).isEqualTo(key2);
    }

    @Test
    void buildKey_differsForDifferentInput() {
        String key1 = cacheService.buildKey("hello world");
        String key2 = cacheService.buildKey("hello world!"); // one char different
        assertThat(key1).isNotEqualTo(key2);
    }

    @Test
    void buildKey_isVersionedAndPrefixed() {
        String key = cacheService.buildKey("hello world");
        // Prefix + version segment must be present so a prompt/model version bump naturally
        // produces new keys -- this is the mechanism, not just documentation, so it's worth
        // a test asserting the format actually holds.
        assertThat(key).startsWith("summary:v1:");
    }

    @Test
    void put_setsValueWithTtl() {
        cacheService.put("summary:v1:abc", "the summary");
        verify(valueOperations).set(eq("summary:v1:abc"), eq("the summary"), eq(Duration.ofHours(24)));
    }

    @Test
    void get_delegatesToRedisTemplate() {
        when(valueOperations.get("summary:v1:abc")).thenReturn("cached value");
        assertThat(cacheService.get("summary:v1:abc")).isEqualTo("cached value");
    }
}
