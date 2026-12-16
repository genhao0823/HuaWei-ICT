package cloide.server.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.security.AuthenticatedUser;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.socket.WebSocketSession;

/** 验证 Monitor 订阅的幂等性和断开清理。 */
class MonitorSubscriptionRegistryTests {

    /** 验证重复订阅不会产生重复订阅者，移除后不再返回。 */
    @Test
    void duplicateSubscriptionShouldBeIdempotent() {
        MonitorSubscriptionRegistry registry = new MonitorSubscriptionRegistry();
        WebSocketSession socket = Mockito.mock(WebSocketSession.class);
        Mockito.when(socket.getId()).thenReturn("session-1");
        MonitorWebSocketSession session = new MonitorWebSocketSession(socket,
                new AuthenticatedUser(1L, "admin", "admin", "approved", null, OffsetDateTime.now()));

        registry.register(session);
        registry.subscribe(session, 11L);
        registry.subscribe(session, 11L);
        assertEquals(1, registry.subscribers(11L).size());

        registry.remove(session);
        assertEquals(0, registry.subscribers(11L).size());
    }

    /**
     * 同会话并发交替订阅/退订后，最后一次存活订阅必须同时保存在 Set 与服务器索引中。
     * 任务先全部到达启动点再统一释放，并在有界等待后回收全部线程。
     */
    @Test
    void concurrentAlternatingOperationsShouldKeepFinalLiveSubscriptionIndexed() throws Exception {
        MonitorSubscriptionRegistry registry = new MonitorSubscriptionRegistry();
        WebSocketSession socket = Mockito.mock(WebSocketSession.class);
        Mockito.when(socket.getId()).thenReturn("session-concurrent");
        MonitorWebSocketSession session = new MonitorWebSocketSession(socket,
                new AuthenticatedUser(1L, "admin", "admin", "approved", null, OffsetDateTime.now()));
        registry.register(session);
        Long serverId = 11L;
        int workerCount = 4;
        CountDownLatch ready = new CountDownLatch(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        List<Future<?>> workers = new ArrayList<>();
        try {
            for (int worker = 0; worker < workerCount; worker++) {
                workers.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS), "订阅任务未在截止时间内释放");
                    for (int iteration = 0; iteration < 2000; iteration++) {
                        registry.unsubscribe(session, serverId);
                        registry.subscribe(session, serverId);
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS), "订阅线程未全部到达启动点");
            start.countDown();
            for (Future<?> worker : workers) {
                worker.get(5, TimeUnit.SECONDS);
            }

            // 每个线程最后一次操作都是 subscribe；直接断言，不能再补一次 subscribe 掩盖孤儿 Map。
            assertTrue(session.subscribedServerIds().contains(serverId));
            assertEquals(1, registry.subscribers(serverId).size());
            assertTrue(registry.subscribers(serverId).contains(session));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "订阅线程未在截止时间内终止");
        }
    }
}
