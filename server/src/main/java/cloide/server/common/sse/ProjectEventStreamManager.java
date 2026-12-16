package cloide.server.common.sse;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 用共享数据库做事件事实源的统一 SSE 生命周期管理。
 *
 * <p>权限与资源归属在 Controller 调用本类之前校验；这里再次对每次拉取检查实时权限。
 * 连接对象只记住用户与项目 ID，不保存 JWT 或其它凭据。</p>
 */
@Component
public class ProjectEventStreamManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProjectEventStreamManager.class);
    private static final int SCHEDULER_THREADS = 4;

    /** 一帧业务数据；id 必须由服务端游标生成，不能代入未校验的 Last-Event-ID。 */
    public record StreamEvent(String name, String id, Object data) { }

    /** 一次最多 64 条单类增量事件的结果。terminalName 非空表示已追平，可以发送终态并关闭。 */
    public record Poll(List<StreamEvent> events, String cursor, String terminalName, Object terminalData) {
        public Poll {
            events = List.copyOf(events);
        }

        public static Poll next(String cursor, List<StreamEvent> events) {
            return new Poll(events, cursor, null, null);
        }

        public static Poll terminal(String cursor, List<StreamEvent> events, String name, Object data) {
            return new Poll(events, cursor, name, data);
        }

        public boolean terminal() {
            return terminalName != null;
        }
    }

    /** 每个资源各有一条有状态游标读取器；它只读数据库，不依赖 SecurityContext。 */
    @FunctionalInterface
    public interface Source {
        Poll poll();
    }

    private final ProjectAccess access;
    private final int maxConcurrent;
    private final int maxPerUser;
    private final long pollIntervalMs;
    private final long heartbeatNanos;
    private final long maxDurationNanos;
    private final long emitterTimeoutMs;
    private final AtomicInteger totalSlots = new AtomicInteger();
    private final ConcurrentHashMap<Long, AtomicInteger> userSlots = new ConcurrentHashMap<>();
    private final Object quotaMonitor = new Object();
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean stopping = new AtomicBoolean();

    public ProjectEventStreamManager(
            ProjectAccess access,
            @Value("${cloide.sse.max-concurrent:128}") int maxConcurrent,
            @Value("${cloide.sse.max-per-user:8}") int maxPerUser,
            @Value("${cloide.sse.poll-interval-ms:500}") long pollIntervalMs,
            @Value("${cloide.sse.heartbeat-interval-seconds:15}") long heartbeatIntervalSeconds,
            @Value("${cloide.sse.max-duration-seconds:300}") long maxDurationSeconds) {
        if (maxConcurrent < 1 || maxPerUser < 1 || pollIntervalMs < 1
                || heartbeatIntervalSeconds < 1 || maxDurationSeconds < 1) {
            throw new IllegalArgumentException("SSE limits and intervals must be positive");
        }
        this.access = access;
        this.maxConcurrent = maxConcurrent;
        this.maxPerUser = maxPerUser;
        this.pollIntervalMs = pollIntervalMs;
        this.heartbeatNanos = TimeUnit.SECONDS.toNanos(heartbeatIntervalSeconds);
        this.maxDurationNanos = TimeUnit.SECONDS.toNanos(maxDurationSeconds);
        long maxDurationMs = TimeUnit.SECONDS.toMillis(maxDurationSeconds);
        this.emitterTimeoutMs = Math.addExact(maxDurationMs, Math.max(1000L, pollIntervalMs * 2));
        AtomicLong threadSequence = new AtomicLong();
        ThreadFactory threads = task -> {
            Thread thread = new Thread(task, "cloide-sse-" + threadSequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.scheduler = new ScheduledThreadPoolExecutor(SCHEDULER_THREADS, threads);
        this.scheduler.setRemoveOnCancelPolicy(true);
        this.scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        this.scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    }

    /**
     * 打开连接。调用方必须先完成认证、游标、项目权限与资源归属校验。
     * 配额成功后才创建 SseEmitter；第一轮同步执行，已终态资源不会安排空等任务。
     */
    public SseEmitter open(long userId, long projectId, HttpServletResponse response, Source source) {
        if (stopping.get()) {
            throw new BusinessException(ErrorCode.SSE_CONNECTION_LIMIT_REACHED);
        }
        acquire(userId);
        Connection connection = null;
        try {
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform");
            response.setHeader("X-Accel-Buffering", "no");
            SseEmitter emitter = new SseEmitter(emitterTimeoutMs);
            connection = new Connection(userId, projectId, emitter, source);
            connections.add(connection);
            Connection opened = connection;
            emitter.onCompletion(() -> release(opened));
            emitter.onTimeout(() -> release(opened));
            emitter.onError(ignored -> release(opened));

            tick(connection);
            if (!connection.released.get()) {
                connection.schedule(this);
            }
            return emitter;
        } catch (RuntimeException | Error failure) {
            if (connection != null) {
                release(connection);
            } else {
                returnSlot(userId);
            }
            throw failure;
        }
    }

    private void tick(Connection connection) {
        if (connection.released.get() || stopping.get()) {
            return;
        }
        synchronized (connection) {
            if (connection.released.get()) {
                return;
            }
            try {
                if (!access.canRead(connection.userId, connection.projectId)) {
                    send(connection, new StreamEvent("revoked", null, Map.of("reason", "access_revoked")));
                    complete(connection);
                    return;
                }
                Poll poll = connection.source.poll();
                for (StreamEvent event : poll.events()) {
                    send(connection, event);
                }
                if (poll.terminal()) {
                    send(connection, new StreamEvent(poll.terminalName(), poll.cursor(), poll.terminalData()));
                    complete(connection);
                    return;
                }
                long now = System.nanoTime();
                if (now - connection.openedAtNanos >= maxDurationNanos) {
                    // 固定事件名让三类浏览器订阅共用续接逻辑；EventSource 随后自动携带该 id。
                    send(connection, new StreamEvent("reconnect", poll.cursor(),
                            Map.of("cursor", poll.cursor())));
                    complete(connection);
                    return;
                }
                if (now - connection.lastWriteNanos >= heartbeatNanos) {
                    connection.emitter.send(SseEmitter.event().comment("heartbeat"));
                    connection.lastWriteNanos = now;
                }
            } catch (IOException failure) {
                // 客户端断连是正常网络生命周期，不打印 ERROR 堆栈。
                complete(connection);
            } catch (RuntimeException failure) {
                // 数据库/序列化故障必须关闭读取面，但不能把异常消息、SQL 或凭据发给浏览器。
                LOGGER.warn("Closing SSE connection after polling failure ({})", failure.getClass().getSimpleName());
                complete(connection);
            }
        }
    }

    private void complete(Connection connection) {
        // 先标记并归还槽位；即使容器 complete 回调抛出异常，也不会遗失配额或周期任务。
        release(connection);
        try {
            connection.emitter.complete();
        } catch (RuntimeException ignored) {
            LOGGER.debug("SSE container completion failed after connection cleanup");
        }
    }

    private void send(Connection connection, StreamEvent event) throws IOException {
        SseEmitter.SseEventBuilder frame = SseEmitter.event().name(event.name());
        if (event.id() != null) {
            frame.id(event.id());
        }
        frame.data(event.data(), MediaType.APPLICATION_JSON);
        connection.emitter.send(frame);
        connection.lastWriteNanos = System.nanoTime();
    }

    /** 全局计数和 per-user map 的增删在同一个监视器内，配合 CAS 防止超配和零槽对象竞态。 */
    private void acquire(long userId) {
        while (true) {
            synchronized (quotaMonitor) {
                int current = totalSlots.get();
                if (current >= maxConcurrent) {
                    throw new BusinessException(ErrorCode.SSE_CONNECTION_LIMIT_REACHED);
                }
                if (!totalSlots.compareAndSet(current, current + 1)) {
                    continue;
                }
                AtomicInteger owned = userSlots.computeIfAbsent(userId, ignored -> new AtomicInteger());
                if (owned.get() >= maxPerUser) {
                    totalSlots.decrementAndGet();
                    if (owned.get() == 0) {
                        userSlots.remove(userId, owned);
                    }
                    throw new BusinessException(ErrorCode.SSE_CONNECTION_LIMIT_REACHED);
                }
                owned.incrementAndGet();
                return;
            }
        }
    }

    private void release(Connection connection) {
        if (!connection.released.compareAndSet(false, true)) {
            return;
        }
        ScheduledFuture<?> future = connection.future.getAndSet(null);
        if (future != null) {
            future.cancel(false);
        }
        connections.remove(connection);
        returnSlot(connection.userId);
    }

    private void returnSlot(long userId) {
        synchronized (quotaMonitor) {
            totalSlots.decrementAndGet();
            userSlots.computeIfPresent(userId, (ignored, slots) -> slots.decrementAndGet() <= 0 ? null : slots);
        }
    }

    @PreDestroy
    public void shutdown() {
        if (!stopping.compareAndSet(false, true)) {
            return;
        }
        for (Connection connection : List.copyOf(connections)) {
            complete(connection);
        }
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOGGER.warn("SSE scheduler did not terminate within five seconds");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        synchronized (quotaMonitor) {
            userSlots.clear();
        }
    }

    private final class Connection {
        private final long userId;
        private final long projectId;
        private final SseEmitter emitter;
        private final Source source;
        private final long openedAtNanos = System.nanoTime();
        private final AtomicBoolean released = new AtomicBoolean();
        private final AtomicReference<ScheduledFuture<?>> future = new AtomicReference<>();
        private volatile long lastWriteNanos = openedAtNanos;

        private Connection(long userId, long projectId, SseEmitter emitter, Source source) {
            this.userId = userId;
            this.projectId = projectId;
            this.emitter = emitter;
            this.source = source;
        }

        private void schedule(ProjectEventStreamManager owner) {
            ScheduledFuture<?> scheduled = scheduler.scheduleWithFixedDelay(() -> owner.tick(this),
                    pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
            future.set(scheduled);
            // onCompletion 可能在注册 future 前触发，迟到注册必须自行取消，避免遗留周期任务。
            if (released.get() && future.compareAndSet(scheduled, null)) {
                scheduled.cancel(false);
            }
        }
    }
}
