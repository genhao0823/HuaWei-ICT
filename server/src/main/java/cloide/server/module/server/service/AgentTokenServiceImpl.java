package cloide.server.module.server.service;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.server.entity.ServerEntity;
import cloide.server.module.server.mapper.ServerMapper;
import cloide.server.module.server.vo.AgentTokenVo;
import cloide.server.security.AuthenticatedUser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 管理服务器 Agent Token 的首次注册、显式轮换和撤销生命周期。
 */
@Slf4j
@Service
public class AgentTokenServiceImpl implements AgentTokenService {

    private static final int TOKEN_BYTES = 32;
    private static final String HASH_PREFIX = "sha256:";
    private static final ZoneId APPLICATION_ZONE = ZoneOffset.UTC;

    private final ServerMapper serverMapper;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private cloide.server.websocket.AgentConnectionRegistry connections;
    private final SecureRandom secureRandom = new SecureRandom();
    /** 全局配置：读取轮换宽限窗口时长（cloide.agent.token-grace-seconds）。 */
    private final cloide.server.config.AppProperties appProperties;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    /** 测试与兼容构造：不写生命周期审计。 */
    public AgentTokenServiceImpl(ServerMapper serverMapper, cloide.server.config.AppProperties appProperties) {
        this(serverMapper, appProperties, null, Clock.systemUTC());
    }

    /** 注入服务器 Mapper、全局配置、审计存储与时钟。 */
    @Autowired
    public AgentTokenServiceImpl(ServerMapper serverMapper, cloide.server.config.AppProperties appProperties,
            JdbcTemplate jdbc, Clock clock) {
        this.serverMapper = serverMapper;
        this.appProperties = appProperties;
        this.jdbc = jdbc;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 首次生成服务器 Agent Token；Token 被撤销后的节点也从这里重新发牌。 */
    @Transactional
    public AgentTokenVo register(Long serverId) {
        return createToken(serverId, false);
    }

    /** 显式轮换仍在有效期内的服务器 Agent Token；已撤销的 Token 不能轮换，只能重新注册。 */
    @Transactional
    public AgentTokenVo rotate(Long serverId) {
        return createToken(serverId, true);
    }

    /** 撤销服务器当前 Agent Token。 */
    @Transactional
    public void revoke(Long serverId) {
        validateServerId(serverId);
        try {
            ServerEntity server = serverMapper.selectActiveServerAgentTokenById(serverId);
            if (server == null) {
                throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            }
            LocalDateTime now = nowUtc();
            if (server.getAgentTokenHash() == null || server.getAgentTokenRevokedAt() != null
                    || serverMapper.revokeAgentToken(serverId, now) != 1) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            recordAudit(serverId, "revoke", now);
            if (connections != null) connections.revokeOnCommit(serverId);
        } catch (DataAccessException exception) {
            // 数据库层失败必须留根因线索：2026-09-14 联调发现 V35 列宽缺陷时仅有 50001 无堆栈，排障困难。
            log.warn("agent token write failed for server {}: {}", serverId, exception.toString());
            throw new BusinessException(ErrorCode.DATABASE_ERROR, exception);
        }
    }

    /**
     * 生成或轮换 Agent Token，并写入数据库。
     *
     * @param serverId 服务器 ID
     * @param rotation 是否为轮换操作
     * @return Agent Token 一次性响应对象
     */
    private AgentTokenVo createToken(Long serverId, boolean rotation) {
        validateServerId(serverId);
        try {
            ServerEntity server = serverMapper.selectActiveServerAgentTokenById(serverId);
            if (server == null) {
                throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            }
            // 只有“摘要非空且未撤销”才算已有 Token：撤销后的节点走 register 重新发牌，rotate 对它
            // 必须返回冲突。否则被撤销的摘要会被挪进宽限列、revoked_at 被清空，泄露过的 Token 会复活。
            boolean hasLiveToken = server.getAgentTokenHash() != null && server.getAgentTokenRevokedAt() == null;
            if (rotation != hasLiveToken) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            String token = generateToken();
            String hash = hashToken(token);
            LocalDateTime now = nowUtc();
            int updated;
            if (rotation) {
                // 轮换宽限（2026-09-14 加固）：旧摘要移入宽限列并登记截止时间，
                // 在线 Agent 在窗口内可用旧 Token 完成重连；窗口为 0 时等价于立即失效。
                LocalDateTime graceUntil = now.plusSeconds(appProperties.getAgent().getTokenGraceSeconds());
                updated = serverMapper.rotateAgentToken(serverId, hash, now, graceUntil);
            } else {
                updated = serverMapper.registerAgentToken(serverId, server.getAgentId() == null
                        ? generateAgentId() : server.getAgentId(), hash, now);
            }
            if (updated != 1) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            recordAudit(serverId, rotation ? "rotate" : "register", now);
            return new AgentTokenVo(serverId, token, toOffsetDateTime(now));
        } catch (DataAccessException exception) {
            throw new BusinessException(ErrorCode.DATABASE_ERROR, exception);
        }
    }

    @Override
    public List<AuditEvent> audit(Long serverId) {
        validateServerId(serverId);
        if (serverMapper.selectActiveServerAgentTokenById(serverId) == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (jdbc == null) {
            return List.of();
        }
        return jdbc.query("""
                SELECT event_id,server_id,action,actor_id,created_at
                FROM agent_token_audit_events WHERE server_id=? ORDER BY id DESC LIMIT 50
                """, (rs, row) -> new AuditEvent(rs.getString("event_id"), rs.getLong("server_id"),
                rs.getString("action"), rs.getLong("actor_id"),
                rs.getObject("created_at", LocalDateTime.class)), serverId);
    }

    private void recordAudit(long serverId, String action, LocalDateTime now) {
        if (jdbc == null) {
            return;
        }
        jdbc.update("""
                INSERT INTO agent_token_audit_events(event_id,server_id,action,actor_id,created_at)
                VALUES (?,?,?,?,?)
                """, UUID.randomUUID().toString(), serverId, action, actorId(), now);
    }

    /** 管理接口使用当前平台管理员；无认证的节点邀请兑换等系统动作记 0。 */
    private static long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AuthenticatedUser user) {
            return user.id();
        }
        return 0L;
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /**
     * 生成安全随机的 Base64 URL 编码 Token。
     *
     * @return Token 字符串
     */
    private String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 生成安全随机的 Agent 唯一标识。
     *
     * @return Agent ID 字符串
     */
    private String generateAgentId() {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 使用 SHA-256 对 Token 进行不可逆哈希。
     *
     * @param token 明文 Token
     * @return 带前缀的十六进制哈希值
     */
    private String hashToken(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return HASH_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    /**
     * 校验服务器 ID 为正数。
     *
     * @param serverId 服务器 ID
     */
    private void validateServerId(Long serverId) {
        if (serverId == null || serverId <= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    /**
     * 将数据库时间按应用时区转换为接口时间。
     *
     * @param dateTime 数据库时间
     * @return 接口时间
     */
    private OffsetDateTime toOffsetDateTime(LocalDateTime dateTime) {
        return dateTime.atZone(APPLICATION_ZONE).toOffsetDateTime();
    }
}
