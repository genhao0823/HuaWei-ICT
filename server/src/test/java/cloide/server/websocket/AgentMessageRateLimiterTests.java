package cloide.server.websocket;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.config.AppProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** 验证 Agent 消息限流的独立桶、突发额度、时间补充与关闭释放。 */
class AgentMessageRateLimiterTests {

    /** heartbeat 和 Metrics 使用独立桶，令牌在一分钟内按配置速率补充。 */
    @Test
    void shouldLimitAndRefillMessageBuckets() {
        MutableClock clock = new MutableClock(Instant.parse("2026-07-25T00:00:00Z"));
        AppProperties properties = new AppProperties();
        properties.getAgent().setHeartbeatRatePerMinute(2);
        properties.getAgent().setHeartbeatBurst(2);
        properties.getAgent().setMetricsRatePerMinute(1);
        properties.getAgent().setMetricsBurst(1);
        AgentMessageRateLimiter limiter = new AgentMessageRateLimiter(properties, clock);

        assertTrue(limiter.allowHeartbeat("session"));
        assertTrue(limiter.allowHeartbeat("session"));
        assertFalse(limiter.allowHeartbeat("session"));
        assertTrue(limiter.allowMetrics("session"));
        assertFalse(limiter.allowMetrics("session"));

        clock.advanceSeconds(30);
        assertTrue(limiter.allowHeartbeat("session"));
        assertFalse(limiter.allowMetrics("session"));
        clock.advanceSeconds(30);
        assertTrue(limiter.allowMetrics("session"));
    }

    /** Source Sync 使用独立桶：自身突发耗尽后，heartbeat 和 Metrics 仍有完整配额。 */
    @Test
    void sourceSyncShouldHaveIndependentQuotaAndLimit() {
        MutableClock clock = new MutableClock(Instant.parse("2026-07-25T00:00:00Z"));
        AppProperties properties = new AppProperties();
        properties.getAgent().setHeartbeatRatePerMinute(1);
        properties.getAgent().setHeartbeatBurst(1);
        properties.getAgent().setMetricsRatePerMinute(1);
        properties.getAgent().setMetricsBurst(1);
        properties.getAgent().setSourceSyncRatePerMinute(1);
        properties.getAgent().setSourceSyncBurst(2);
        AgentMessageRateLimiter limiter = new AgentMessageRateLimiter(properties, clock);

        assertTrue(limiter.allowSourceSync("session"));
        assertTrue(limiter.allowSourceSync("session"));
        assertFalse(limiter.allowSourceSync("session"));
        assertTrue(limiter.allowHeartbeat("session"));
        assertTrue(limiter.allowMetrics("session"));
        assertFalse(limiter.allowHeartbeat("session"));
        assertFalse(limiter.allowMetrics("session"));

        clock.advanceSeconds(60);
        assertTrue(limiter.allowSourceSync("session"));
    }

    /** 关闭后同时清除三类旧桶，重连不会沿用任何已消耗的配额。 */
    @Test
    void releaseShouldResetSessionBuckets() {
        MutableClock clock = new MutableClock(Instant.parse("2026-07-25T00:00:00Z"));
        AppProperties properties = new AppProperties();
        properties.getAgent().setHeartbeatRatePerMinute(1);
        properties.getAgent().setHeartbeatBurst(1);
        properties.getAgent().setMetricsRatePerMinute(1);
        properties.getAgent().setMetricsBurst(1);
        properties.getAgent().setSourceSyncRatePerMinute(1);
        properties.getAgent().setSourceSyncBurst(1);
        AgentMessageRateLimiter limiter = new AgentMessageRateLimiter(properties, clock);

        assertTrue(limiter.allowHeartbeat("session"));
        assertFalse(limiter.allowHeartbeat("session"));
        assertTrue(limiter.allowMetrics("session"));
        assertFalse(limiter.allowMetrics("session"));
        assertTrue(limiter.allowSourceSync("session"));
        assertFalse(limiter.allowSourceSync("session"));

        limiter.release("session");

        assertTrue(limiter.allowHeartbeat("session"));
        assertTrue(limiter.allowMetrics("session"));
        assertTrue(limiter.allowSourceSync("session"));
        assertFalse(limiter.allowSourceSync("session"));
    }

    /** 提供测试可推进的 UTC 时钟。 */
    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advanceSeconds(long seconds) {
            instant = instant.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
