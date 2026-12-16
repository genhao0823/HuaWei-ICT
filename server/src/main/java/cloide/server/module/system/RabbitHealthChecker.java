package cloide.server.module.system;

import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * RabbitMQ 就绪探活（存活但未就绪语义）。
 *
 * <p>Broker 不可达时返回 false 而非抛异常，由 /api/ready 统一转为 503；
 * 应用本身不退出，Outbox 发布器继续退避重试。</p>
 *
 * <p>连接生命周期依赖 Spring AMQP {@link CachingConnectionFactory} 默认的
 * {@link CachingConnectionFactory.CacheMode#CHANNEL}：探活关闭的是连接代理，代理 close()
 * 不会关闭底层物理连接，工厂可继续复用该物理连接。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "cloide.rabbitmq.enabled", havingValue = "true")
public class RabbitHealthChecker {

    private final ConnectionFactory connectionFactory;

    /** 注入连接工厂（starter 自动配置）。 */
    public RabbitHealthChecker(ConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
    }

    /**
     * 探测 Broker 连接是否可用。
     *
     * <p>try-with-resources 调用代理 close() 不会断开默认 CHANNEL 缓存模式下的
     * 底层物理连接，因此多次探活不会因关闭共享连接而相互影响。</p>
     *
     * @return 连接创建成功且未关闭时为 true
     */
    public boolean isHealthy() {
        try (Connection connection = connectionFactory.createConnection()) {
            return connection != null && connection.isOpen();
        } catch (Exception exception) {
            log.warn("rabbitmq health check failed: {}", exception.getMessage());
            return false;
        }
    }
}
