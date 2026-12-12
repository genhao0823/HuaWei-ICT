package cloide.server.module.metrics.outbox;

import cloide.server.config.AppProperties;
import cloide.server.config.RabbitMqTopologyConfig;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Outbox 发布实现（MVP-10）：短事务选取 + 逐行 Confirm 同步等待 + 状态回写。
 *
 * <p>投递语义为"至少一次"：Confirm 超时但消息实际到达 Broker 时，重试会重复
 * 发布同一 event_id——消费侧（MVP-11）以 event_id 幂等，符合冻结契约。</p>
 *
 * <p>发布失败不丢弃：attempts+1 并按指数退避（封顶 max-backoff-seconds）安排
 * 下次轮询；Broker 恢复后自动补发。单行异常不中断本轮其余行。</p>
 */
@Slf4j
@Service
public class OutboxPublisherServiceImpl implements OutboxPublisherService {

    private final OutboxMapper outboxMapper;

    private final RabbitTemplate rabbitTemplate;

    private final TransactionTemplate transactionTemplate;

    private final AppProperties.Rabbitmq properties;

    private final Clock clock;

    /** 注入 Outbox 数据访问、发布模板、事务模板与配置。 */
    public OutboxPublisherServiceImpl(OutboxMapper outboxMapper, RabbitTemplate rabbitTemplate,
            TransactionTemplate transactionTemplate, AppProperties properties, Clock clock) {
        this.outboxMapper = outboxMapper;
        this.rabbitTemplate = rabbitTemplate;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties.getRabbitmq();
        this.clock = clock;
    }

    /** {@inheritDoc} */
    @Override
    public int publishOnce() {
        List<OutboxEntity> rows = transactionTemplate.execute(
                status -> outboxMapper.selectPendingForPublish(properties.getBatchSize()));
        if (rows == null || rows.isEmpty()) {
            return 0;
        }
        int published = 0;
        for (OutboxEntity row : rows) {
            if (publishRow(row)) {
                published++;
            }
        }
        return published;
    }

    /**
     * 投递单行并回写状态。
     *
     * <p>routing key 取自行的 routing_key 列（V25），按事件类型路由到对应业务队列，
     * 不再使用全局单一配置。</p>
     *
     * @param row 待发布行
     * @return 是否成功发布
     */
    private boolean publishRow(OutboxEntity row) {
        try {
            CorrelationData correlationData = new CorrelationData(row.getId().toString());
            // 交换机名取拓扑常量，不读配置（后端审计 #22）：拓扑声明和全部监听器都用这个常量，
            // 单独改配置只会把消息发到一个没有绑定的交换机。
            rabbitTemplate.convertAndSend(RabbitMqTopologyConfig.EVENTS_EXCHANGE, row.getRoutingKey(),
                    row.getPayload(), correlationData);
            boolean ack = correlationData.getFuture()
                    .get(properties.getPublishTimeoutMs(), TimeUnit.MILLISECONDS).isAck();
            // 强制路由下，交换机没有匹配绑定时 Broker 先退回、再确认：只看 isAck() 会把退回的消息
            // 记成已发布，事件永久丢失，不重试也不进死信。退回优先于确认结果。
            ReturnedMessage returned = correlationData.getReturned();
            if (returned != null) {
                markRetry(row, unroutableError(returned));
                return false;
            }
            if (ack) {
                outboxMapper.markPublished(row.getId(), LocalDateTime.now(clock));
                return true;
            }
            markRetry(row, "broker nack");
            return false;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            markRetry(row, truncateError(exception));
            return false;
        } catch (AmqpException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException exception) {
            markRetry(row, truncateError(exception));
            return false;
        } catch (RuntimeException exception) {
            markRetry(row, truncateError(exception));
            return false;
        }
    }

    /**
     * 回写退避重试：attempts+1，next_attempt_at = now + min(2^attempts, 封顶)。
     */
    private void markRetry(OutboxEntity row, String error) {
        int nextAttempts = row.getAttempts() + 1;
        long delaySeconds = Math.min(1L << Math.min(nextAttempts, 31), properties.getMaxBackoffSeconds());
        int updated = outboxMapper.markRetry(row.getId(), nextAttempts,
                LocalDateTime.now(clock).plusSeconds(delaySeconds), error);
        if (updated == 0) {
            log.warn("outbox row already processed or missing, id={}", row.getId());
        }
        log.warn("outbox publish failed, id={}, attempts={}, nextDelaySeconds={}, error={}",
                row.getId(), nextAttempts, delaySeconds, error);
    }

    /**
     * 截断异常消息至 500 字符，避免数据库 error 字段溢出。
     *
     * @param exception 异常对象
     * @return 截断后的错误描述
     */
    private String truncateError(Exception exception) {
        String message = exception.getMessage() == null ? exception.getClass().getSimpleName()
                : exception.getMessage();
        return message.length() <= 500 ? message : message.substring(0, 500);
    }

    /** 退回原因只记 Broker 的应答文本（last_error 上限 500），不落消息内容。 */
    private String unroutableError(ReturnedMessage returned) {
        String error = "unroutable: " + (returned.getReplyText() == null ? "" : returned.getReplyText());
        return error.length() <= 500 ? error : error.substring(0, 500);
    }
}
