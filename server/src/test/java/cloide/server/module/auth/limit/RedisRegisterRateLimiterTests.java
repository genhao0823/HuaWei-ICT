package cloide.server.module.auth.limit;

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

/** 验证 Redis 版注册防滥用限流器的计数与故障映射。 */
class RedisRegisterRateLimiterTests {

    /** Redis 访问故障映射为 50302，保留原始异常 cause。 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void checkAttemptShouldMapRedisFailureToServiceUnavailable() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        DataAccessResourceFailureException failure =
                new DataAccessResourceFailureException("redis down");
        when(redisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(),
                any(Object[].class))).thenThrow(failure);
        AppProperties properties = new AppProperties();
        properties.getSecurity().setRegisterLimitMaxAttempts(3);
        properties.getSecurity().setRegisterLimitWindowSeconds(60);
        RedisRegisterRateLimiter limiter = new RedisRegisterRateLimiter(redisTemplate, properties);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> limiter.checkAttempt("10.0.0.1"));

        assertEquals(ErrorCode.REDIS_UNAVAILABLE, exception.getErrorCode());
        assertSame(failure, exception.getCause());
    }

    /** 计数超过阈值仍返回原业务错误码 42905。 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void checkAttemptShouldRejectWhenExceeded() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(),
                any(Object[].class))).thenReturn(4L);
        AppProperties properties = new AppProperties();
        properties.getSecurity().setRegisterLimitMaxAttempts(3);
        properties.getSecurity().setRegisterLimitWindowSeconds(120);
        RedisRegisterRateLimiter limiter = new RedisRegisterRateLimiter(redisTemplate, properties);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> limiter.checkAttempt("10.0.0.1"));

        assertEquals(ErrorCode.LOGIN_RATE_LIMIT_REACHED, exception.getErrorCode());
        assertEquals(Long.valueOf(120L), exception.getRetryAfterSeconds());
    }
}
