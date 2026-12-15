package cloide.server.module.ai.limit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/** 验证 AI 诊断与问答的 Redis 限流器在 Redis 故障时统一返回 50302。 */
class RedisAiRateLimiterTests {

    /** AI 诊断 Redis 限流故障映射为 REDIS_UNAVAILABLE。 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void diagnosisRedisFailureShouldMapToServiceUnavailable() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        DataAccessResourceFailureException failure =
                new DataAccessResourceFailureException("redis down");
        when(redisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(),
                any(Object[].class))).thenThrow(failure);
        AppProperties properties = new AppProperties();
        properties.getAi().setRateLimitMaxRequests(3);
        properties.getAi().setRateLimitWindowSeconds(60);
        AiDiagnosisRateLimiter limiter =
                new AiRateLimiterConfig.RedisAiDiagnosisRateLimiter(redisTemplate, properties);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> limiter.checkAllowed(42L));

        assertEquals(ErrorCode.REDIS_UNAVAILABLE, exception.getErrorCode());
        assertSame(failure, exception.getCause());
    }

    /** AI 问答 Redis 限流故障映射为 REDIS_UNAVAILABLE。 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void qaRedisFailureShouldMapToServiceUnavailable() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        DataAccessResourceFailureException failure =
                new DataAccessResourceFailureException("redis down");
        when(redisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(),
                any(Object[].class))).thenThrow(failure);
        AppProperties properties = new AppProperties();
        properties.getAi().getQa().setRateLimitMaxRequests(3);
        properties.getAi().getQa().setRateLimitWindowSeconds(60);
        AiQaRateLimiter limiter =
                new AiQaRateLimiterConfig.RedisAiQaRateLimiter(redisTemplate, properties);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> limiter.checkAllowed(42L));

        assertEquals(ErrorCode.REDIS_UNAVAILABLE, exception.getErrorCode());
        assertSame(failure, exception.getCause());
    }
}
