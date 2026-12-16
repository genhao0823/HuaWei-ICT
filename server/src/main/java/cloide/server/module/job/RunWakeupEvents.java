package cloide.server.module.job;

import cloide.server.config.RabbitMqTopologyConfig;
import cloide.server.module.metrics.outbox.OutboxService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.ExchangeTypes;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "cloide.rabbitmq.enabled", havingValue = "true")
class RunWakeupEvents {
    static final String ROUTE = "job.wakeup.v1";
    private final OutboxService outbox;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final AgentJobChannel channel;

    void enqueue(ProjectRun run) {
        String eventId = UUID.randomUUID().toString();
        var envelope = mapper.createObjectNode()
                .put("event_id", eventId).put("event_type", "job.wakeup").put("schema_version", 1)
                .put("occurred_at", Instant.now(clock).toString()).put("producer", "project-runs");
        envelope.putObject("payload").put("job_id", run.jobId()).put("server_id", run.serverId());
        outbox.enqueue("job.wakeup", ROUTE, envelope.toString(), eventId);
    }

    // 不给存量队列追加 DLX：同名队列声明参数变化会使 RabbitMQ 返回 406 PRECONDITION_FAILED；另建业务/死信
    // 队列也会偏离当前冻结的 8 队列监控契约。唤醒只是可丢失的调度提示，作业与授权以数据库为准，离线节点
    // 上线后通过 job.ready 主动补调，因此畸形消息直接拒绝丢弃，不依赖死信或原队列重投恢复。
    @RabbitListener(bindings = @QueueBinding(value = @Queue(value = "cloide.job.wakeup", durable = "true"),
            exchange = @Exchange(value = RabbitMqTopologyConfig.EVENTS_EXCHANGE, type = ExchangeTypes.TOPIC), key = ROUTE))
    public void consume(Message message) throws IOException {
        JsonNode envelope;
        try {
            envelope = mapper.readTree(message.getBody());
        } catch (JsonProcessingException exception) {
            throw new AmqpRejectAndDontRequeueException("job.wakeup.v1 消息体不是合法 JSON", exception);
        }
        JsonNode node = envelope == null ? null : envelope.path("payload").path("server_id");
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() <= 0) {
            throw new AmqpRejectAndDontRequeueException("job.wakeup.v1 缺少有效节点标识");
        }
        // 唤醒不携带动作，重新从数据库领取并检查实际授权。离线节点靠 ready 补调。
        channel.wake(node.longValue());
    }
}
