package cloide.server.module.server.service;

import cloide.server.module.server.vo.AgentTokenVo;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 定义服务器 Agent Token 生命周期的业务契约，避免调用方依赖令牌实现细节。
 */
public interface AgentTokenService {

    /** 首次为服务器注册 Agent Token。 */
    AgentTokenVo register(Long serverId);

    /** 轮换服务器 Agent Token。 */
    AgentTokenVo rotate(Long serverId);

    /** 撤销服务器 Agent Token。 */
    void revoke(Long serverId);

    /** 按时间倒序查看节点最近的 Agent Token 生命周期审计，不含 Token 或摘要。 */
    List<AuditEvent> audit(Long serverId);

    /** 一次注册、轮换或撤销审计。 */
    record AuditEvent(String eventId, long serverId, String action, long actorId, LocalDateTime createdAt) { }
}
