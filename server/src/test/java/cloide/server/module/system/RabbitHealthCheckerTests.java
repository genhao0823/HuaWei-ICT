package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;

/** RabbitMQ 健康检查结果及默认缓存模式下的连接关闭语义。 */
@ExtendWith(MockitoExtension.class)
class RabbitHealthCheckerTests {

    @Test
    void isHealthyShouldReturnTrueWhenConnectionIsOpen() {
        ConnectionFactory connectionFactory = mock(ConnectionFactory.class);
        Connection connection = mock(Connection.class);
        when(connectionFactory.createConnection()).thenReturn(connection);
        when(connection.isOpen()).thenReturn(true);

        assertTrue(new RabbitHealthChecker(connectionFactory).isHealthy());

        verify(connection).close();
    }

    @Test
    void isHealthyShouldReturnFalseWhenConnectionIsClosed() {
        ConnectionFactory connectionFactory = mock(ConnectionFactory.class);
        Connection connection = mock(Connection.class);
        when(connectionFactory.createConnection()).thenReturn(connection);
        when(connection.isOpen()).thenReturn(false);

        assertFalse(new RabbitHealthChecker(connectionFactory).isHealthy());

        verify(connection).close();
    }

    @Test
    void isHealthyShouldReturnFalseWhenConnectionCreationFails() {
        ConnectionFactory connectionFactory = mock(ConnectionFactory.class);
        when(connectionFactory.createConnection()).thenThrow(new AmqpException("broker unavailable"));

        assertFalse(new RabbitHealthChecker(connectionFactory).isHealthy());
    }

    /**
     * 默认 CHANNEL 模式复用共享代理；每次探活调用代理 close() 都不得关闭物理连接。
     * RabbitMQ 客户端工厂和连接均为 mock，不会发起真实网络连接。
     */
    @Test
    void isHealthyShouldKeepPhysicalConnectionOpenAcrossCallsWithDefaultChannelCacheMode()
            throws Exception {
        com.rabbitmq.client.ConnectionFactory rabbitConnectionFactory =
                mock(com.rabbitmq.client.ConnectionFactory.class);
        com.rabbitmq.client.Connection rabbitConnection = mock(com.rabbitmq.client.Connection.class);
        when(rabbitConnectionFactory.newConnection(
                nullable(ExecutorService.class), nullable(String.class)))
                .thenReturn(rabbitConnection);
        when(rabbitConnection.isOpen()).thenReturn(true);
        CachingConnectionFactory connectionFactory = new CachingConnectionFactory(rabbitConnectionFactory);

        try {
            assertSame(CachingConnectionFactory.CacheMode.CHANNEL, connectionFactory.getCacheMode());
            RabbitHealthChecker healthChecker = new RabbitHealthChecker(connectionFactory);

            assertTrue(healthChecker.isHealthy());
            assertTrue(healthChecker.isHealthy());

            verify(rabbitConnectionFactory, times(1))
                    .newConnection(nullable(ExecutorService.class), nullable(String.class));
            verify(rabbitConnection, never()).close();
            verify(rabbitConnection, never()).close(anyInt());
        } finally {
            connectionFactory.destroy();
        }
    }
}
