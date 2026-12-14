package cloide.server.module.server.service;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 平台管理员开始或停止节点排空。已经在跑的工作不在这里取消。 */
// Note: 节点排空见 .agents/notes/implemented/architecture/2026-12-15-node-drain.md
@Service
public class ServerDrainService {
    public record Drain(
            @JsonProperty("server_id") long serverId,
            boolean draining,
            @JsonProperty("requested_by") Long requestedBy,
            @JsonProperty("requested_at") OffsetDateTime requestedAt) {
    }

    private final JdbcTemplate jdbc;
    private final ServerService servers;
    private final Clock clock;

    public ServerDrainService(JdbcTemplate jdbc, ServerService servers, Clock clock) {
        this.jdbc = jdbc;
        this.servers = servers;
        this.clock = clock;
    }

    /** 已经在排空时返回原来的开始时间，不把窗口往后推。 */
    @Transactional
    public Drain start(long serverId, long requestedBy) {
        requireServer(serverId);
        Drain current = read(serverId);
        if (current.draining()) {
            return current;
        }
        LocalDateTime at = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (?,?,?)",
                    serverId, requestedBy, at);
        } catch (DuplicateKeyException raced) {
            return read(serverId);
        }
        return read(serverId);
    }

    /** 没有排空记录时也成功，节点恢复接受新工作。 */
    @Transactional
    public Drain stop(long serverId) {
        requireServer(serverId);
        jdbc.update("DELETE FROM server_drains WHERE server_id=?", serverId);
        return new Drain(serverId, false, null, null);
    }

    @Transactional(readOnly = true)
    public Drain get(long serverId) {
        requireServer(serverId);
        return read(serverId);
    }

    private void requireServer(long serverId) {
        if (!servers.existsActive(serverId)) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
    }

    private Drain read(long serverId) {
        var rows = jdbc.query("""
                SELECT requested_by, requested_at FROM server_drains WHERE server_id=?
                """, (rs, row) -> new Drain(serverId, true, rs.getLong("requested_by"),
                rs.getObject("requested_at", LocalDateTime.class).atOffset(ZoneOffset.UTC)), serverId);
        return rows.isEmpty() ? new Drain(serverId, false, null, null) : rows.getFirst();
    }
}
