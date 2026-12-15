package cloide.server.websocket;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.OffsetDateTime;

/**
 * Agent 心跳携带的可选投递遥测统计与构建版本。
 *
 * <p>投递字段与 Agent metricbuffer.Stats 一一对应；老版本 Agent 不携带任何字段，
 * 此时 {@link #hasDeliveryStats()} 返回 false，服务端保持原统计不变。
 * {@code agent_version} 由发布构建注入，未携带时保持服务端已记录版本不变。
 */
public record AgentHeartbeatPayload(
        @JsonProperty("pending_count") Long pendingCount,
        @JsonProperty("pending_bytes") Long pendingBytes,
        @JsonProperty("oldest_collected_at") OffsetDateTime oldestCollectedAt,
        @JsonProperty("drop_count") Long dropCount,
        @JsonProperty("dead_letter_count") Long deadLetterCount,
        @JsonProperty("dead_letter_bytes") Long deadLetterBytes,
        @JsonProperty("agent_version") String agentVersion) {

    /** 是否携带至少一个投递遥测字段。 */
    public boolean hasDeliveryStats() {
        return pendingCount != null || pendingBytes != null || oldestCollectedAt != null
                || dropCount != null || deadLetterCount != null || deadLetterBytes != null;
    }
}
