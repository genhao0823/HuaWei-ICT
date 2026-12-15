package cloide.server.module.project.service;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 项目成员变更审计账本。人工操作与 OIDC 组同步都只追加，不修改已有行。 */
@Service
@RequiredArgsConstructor
public class MemberAuditService {
    public record Entry(long id, long projectId, long userId, Long actorId, String actorType, String action,
            String fromRole, String toRole, String detail, LocalDateTime createdAt) { }

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;

    /** 与调用方处于同一个事务；OIDC 登录同步失败时一起回滚。 */
    public static void write(JdbcTemplate jdbc, LocalDateTime at, long projectId, long userId, Long actorId,
            String actorType, String action, String fromRole, String toRole, String detail) {
        String note = detail;
        if (note != null && note.length() > 255) {
            note = note.substring(0, 255);
        }
        jdbc.update("""
                INSERT INTO project_member_audit
                  (project_id,user_id,actor_id,actor_type,action,from_role,to_role,detail,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, projectId, userId, actorId, actorType, action, fromRole, toRole, note, at);
    }

    /** 项目负责人或平台管理员可按项目、按成员游标读取，id 递增。 */
    public List<Entry> list(long projectId, long after, int limit, Long userId) {
        access.requireOwner(projectId);
        if (after < 0 || limit < 1 || limit > 100 || (userId != null && userId < 1)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (userId == null) {
            return jdbc.query("""
                    SELECT id,project_id,user_id,actor_id,actor_type,action,from_role,to_role,detail,created_at
                    FROM project_member_audit
                    WHERE project_id=? AND id>? ORDER BY id LIMIT ?
                    """, (rs, row) -> map(rs), projectId, after, limit);
        }
        return jdbc.query("""
                SELECT id,project_id,user_id,actor_id,actor_type,action,from_role,to_role,detail,created_at
                FROM project_member_audit
                WHERE project_id=? AND user_id=? AND id>? ORDER BY id LIMIT ?
                """, (rs, row) -> map(rs), projectId, userId, after, limit);
    }

    private static Entry map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Entry(rs.getLong("id"), rs.getLong("project_id"), rs.getLong("user_id"),
                rs.getObject("actor_id") == null ? null : rs.getLong("actor_id"),
                rs.getString("actor_type"), rs.getString("action"), rs.getString("from_role"),
                rs.getString("to_role"), rs.getString("detail"),
                rs.getObject("created_at", LocalDateTime.class));
    }
}
