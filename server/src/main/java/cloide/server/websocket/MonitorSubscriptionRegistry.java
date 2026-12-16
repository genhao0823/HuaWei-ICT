package cloide.server.websocket;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.stereotype.Component;

/** 管理单 JVM Monitor 会话和服务器订阅索引。 */
@Component
public class MonitorSubscriptionRegistry {

    private final ConcurrentMap<String, MonitorWebSocketSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, ConcurrentMap<String, MonitorWebSocketSession>> byServer =
            new ConcurrentHashMap<>();

    /** 注册会话。 */
    public void register(MonitorWebSocketSession session) {
        sessions.put(session.socketSession().getId(), session);
    }

    /** 添加服务器订阅，重复订阅保持幂等。 */
    public void subscribe(MonitorWebSocketSession session, Long serverId) {
        String sessionId = session.socketSession().getId();
        byServer.compute(serverId, (ignored, subscribers) -> {
            // Set 与索引必须在同一 serverId 原子序列中更新，重复订阅也补写索引。
            session.subscribedServerIds().add(serverId);
            ConcurrentMap<String, MonitorWebSocketSession> current = subscribers == null
                    ? new ConcurrentHashMap<>() : subscribers;
            current.put(sessionId, session);
            return current;
        });
    }

    /** 移除服务器订阅。 */
    public void unsubscribe(MonitorWebSocketSession session, Long serverId) {
        String sessionId = session.socketSession().getId();
        byServer.compute(serverId, (ignored, subscribers) -> {
            // 仅当 Set 确实发生移除时删除索引，空索引直接归还 null，避免残留空桶。
            if (session.subscribedServerIds().remove(serverId) && subscribers != null) {
                subscribers.remove(sessionId);
            }
            return subscribers == null || subscribers.isEmpty() ? null : subscribers;
        });
    }

    /** 移除连接的全部订阅。 */
    public void remove(MonitorWebSocketSession session) {
        sessions.remove(session.socketSession().getId(), session);
        for (Long serverId : session.subscribedServerIds().toArray(Long[]::new)) {
            unsubscribe(session, serverId);
        }
    }

    /** 返回指定服务器的订阅会话快照。 */
    public Collection<MonitorWebSocketSession> subscribers(Long serverId) {
        ConcurrentMap<String, MonitorWebSocketSession> subscribers = byServer.get(serverId);
        return subscribers == null ? java.util.List.of() : subscribers.values();
    }
}
