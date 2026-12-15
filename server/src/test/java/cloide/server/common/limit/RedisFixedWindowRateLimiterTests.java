package cloide.server.common.limit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/** 验证 Redis 固定窗口限流器的计数语义与 Redis 故障映射。 */
class RedisFixedWindowRateLimiterTests {

    /** Redis 访问异常统一映射为 50302，日志只含前缀与异常类名，不含限流维度值。 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void redisFailureShouldMapToUnavailableAndNotLogKeyValue() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        DataAccessResourceFailureException failure =
                new DataAccessResourceFailureException("redis down");
        when(redisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(),
                any(Object[].class))).thenThrow(failure);
        RedisFixedWindowRateLimiter limiter = new RedisFixedWindowRateLimiter(
                redisTemplate, "cloide:test-limit:", 3, 60);
        Logger logger = (Logger) LoggerFactory.getLogger(RedisFixedWindowRateLimiter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            BusinessException exception = assertThrows(BusinessException.class,
                    () -> limiter.tryAcquire("203.0.113.9"));

            assertEquals(ErrorCode.REDIS_UNAVAILABLE, exception.getErrorCode());
            assertEquals(50302, exception.getErrorCode().getCode());
            assertEquals(503, exception.getErrorCode().getHttpStatus().value());
            assertSame(failure, exception.getCause());
            assertEquals(1, appender.list.size());
            ILoggingEvent event = appender.list.get(0);
            assertEquals(Level.WARN, event.getLevel());
            String message = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .collect(Collectors.joining(System.lineSeparator()));
            assertTrue(message.contains("cloide:test-limit:"));
            assertTrue(message.contains("DataAccessResourceFailureException"));
            assertFalse(message.contains("203.0.113.9"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    /** 保留 null 放行约定：计数为 null 或未超阈值放行，超过阈值拒绝。 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void nullCountAndThresholdShouldKeepExistingSemantics() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(),
                any(Object[].class))).thenReturn(null, 3L, 4L);
        RedisFixedWindowRateLimiter limiter = new RedisFixedWindowRateLimiter(
                redisTemplate, "cloide:test-limit:", 3, 60);

        assertTrue(limiter.tryAcquire("client"));
        assertTrue(limiter.tryAcquire("client"));
        assertFalse(limiter.tryAcquire("client"));

        verify(redisTemplate, times(3)).execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("cloide:test-limit:client")), eq("60"));
    }
}
