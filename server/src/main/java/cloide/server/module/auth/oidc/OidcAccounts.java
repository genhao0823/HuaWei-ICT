package cloide.server.module.auth.oidc;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.auth.mapper.UserMapper;
import cloide.server.module.auth.service.UserService;
import cloide.server.module.auth.vo.LoginVo;
import cloide.server.module.project.service.MemberAuditService;
import cloide.server.module.project.service.ProjectService;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 企业身份与本地账号的绑定，以及目录组到项目角色的同步。
 *
 * <p>组映射只授予 viewer 或 developer，不授予 owner。命中项目的组声明在每次 OIDC 登录时成为
 * 该项目的成员来源：非 owner 的既有成员会更新到最高命中角色，缺少成员时自动加入；组声明不再
 * 命中时撤销先前由组授予的角色。身份服务缺少组声明按空组处理。项目所有者不被组映射降级。</p>
 */
@Service
@RequiredArgsConstructor
public class OidcAccounts {
    public record GroupRole(String group, long projectId, String role, long assignedBy, LocalDateTime assignedAt) { }

    private static final Set<String> GROUP_ROLES = Set.of("viewer", "developer");
    private static final int MAX_GROUPS = 100;

    private final JdbcTemplate jdbc;
    private final OidcSettings settings;
    private final UserMapper users;
    private final UserService sessions;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    private byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    @Transactional
    public void bind(long id, String subject, long admin) {
        if (!settings.enabled || subject == null || subject.isBlank() || bytes(subject).length > 255)
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        var user = users.selectAuthenticationUserById(id);
        if (user == null || !"approved".equals(user.getReviewStatus()))
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        try {
            jdbc.update("DELETE FROM oidc_account_mappings WHERE user_id=?", id);
            jdbc.update("INSERT INTO oidc_account_mappings(user_id,issuer,subject_id,assigned_by) VALUES(?,?,?,?)",
                    id, bytes(settings.issuer), bytes(subject), admin);
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    public void unbind(long id) { jdbc.update("DELETE FROM oidc_account_mappings WHERE user_id=?", id); }

    public List<GroupRole> listGroupRoles() {
        return jdbc.query("""
                SELECT group_name, project_id, member_role, assigned_by, assigned_at
                FROM oidc_group_role_mappings WHERE issuer=?
                ORDER BY project_id, group_name LIMIT 200
                """, (rs, row) -> mapGroupRole(rs), bytes(settings.issuer));
    }

    @Transactional
    public GroupRole upsertGroupRole(String group, long projectId, String role, long admin) {
        if (!settings.enabled || invalidGroup(group) || projectId < 1 || !GROUP_ROLES.contains(role)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (jdbc.queryForList("SELECT id FROM projects WHERE id=?", Long.class, projectId).isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        LocalDateTime now = now();
        jdbc.update("""
                INSERT INTO oidc_group_role_mappings(issuer,group_name,project_id,member_role,assigned_by,assigned_at)
                VALUES (?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE member_role=?, assigned_by=?, assigned_at=?
                """, bytes(settings.issuer), bytes(group), projectId, role, admin, now, role, admin, now);
        return new GroupRole(group, projectId, role, admin, now);
    }

    public void removeGroupRole(String group, long projectId) {
        if (invalidGroup(group) || projectId < 1) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        jdbc.update("""
                DELETE FROM oidc_group_role_mappings WHERE issuer=? AND group_name=? AND project_id=?
                """, bytes(settings.issuer), bytes(group), projectId);
    }

    @Transactional
    public LoginVo login(String subject, List<String> groups) {
        long id = jdbc.query("SELECT user_id FROM oidc_account_mappings WHERE issuer=? AND subject_id=? FOR UPDATE",
                (rs, i) -> rs.getLong(1), bytes(settings.issuer), bytes(subject)).stream().findFirst()
                .orElseThrow(OidcState::denied);
        applyGroupRoles(id, groups);
        return sessions.loginVerifiedIdentity(id);
    }

    private void applyGroupRoles(long userId, List<String> groups) {
        Set<String> memberGroups = checkedGroups(groups);
        var mappings = jdbc.query("""
                SELECT group_name, project_id, member_role FROM oidc_group_role_mappings
                WHERE issuer=? ORDER BY group_name
                """, (rs, row) -> new Mapping(new String(rs.getBytes("group_name"), StandardCharsets.UTF_8),
                rs.getLong("project_id"), rs.getString("member_role")), bytes(settings.issuer));
        Map<Long, Desired> desired = new TreeMap<>();
        for (Mapping mapping : mappings) {
            if (!memberGroups.contains(mapping.group())) continue;
            Desired candidate = new Desired(mapping.role(), mapping.group());
            desired.merge(mapping.projectId(), candidate,
                    (current, next) -> rank(next.role()) > rank(current.role()) ? next : current);
        }
        Map<Long, Grant> grants = new TreeMap<>();
        jdbc.query("""
                SELECT project_id, member_role, group_name FROM oidc_granted_memberships
                WHERE user_id=? FOR UPDATE
                """, (rs, row) -> {
            Grant grant = new Grant(rs.getLong("project_id"), rs.getString("member_role"),
                    new String(rs.getBytes("group_name"), StandardCharsets.UTF_8));
            grants.put(grant.projectId(), grant);
            return grant;
        }, userId);
        LocalDateTime now = now();
        for (Map.Entry<Long, Desired> entry : desired.entrySet()) {
            long projectId = entry.getKey();
            Desired target = entry.getValue();
            List<String> current = memberRoleForUpdate(projectId, userId);
            if (current.contains("owner")) {
                // 项目所有者不能由目录组降级或移除。
                deleteGrant(projectId, userId);
                continue;
            }
            String existing = current.isEmpty() ? null : current.getFirst();
            if (existing == null) {
                jdbc.update("INSERT INTO project_members(project_id,user_id,member_role) VALUES (?,?,?)",
                        projectId, userId, target.role());
                MemberAuditService.write(jdbc, now, projectId, userId, userId, "oidc", "grant",
                        null, target.role(), target.group());
            } else if (!existing.equals(target.role())) {
                if ("developer".equals(existing) && "viewer".equals(target.role())) {
                    events.publishEvent(new ProjectService.MemberAccessRevoked(projectId, userId));
                }
                jdbc.update("UPDATE project_members SET member_role=? WHERE project_id=? AND user_id=?",
                        target.role(), projectId, userId);
                MemberAuditService.write(jdbc, now, projectId, userId, userId, "oidc", "change_role",
                        existing, target.role(), target.group());
            }
            jdbc.update("""
                    INSERT INTO oidc_granted_memberships
                      (project_id,user_id,member_role,group_name,issuer,granted_at)
                    VALUES (?,?,?,?,?,?)
                    ON DUPLICATE KEY UPDATE member_role=?, group_name=?, issuer=?, granted_at=?
                    """, projectId, userId, target.role(), bytes(target.group()), bytes(settings.issuer), now,
                    target.role(), bytes(target.group()), bytes(settings.issuer), now);
        }
        for (Grant grant : grants.values()) {
            if (desired.containsKey(grant.projectId())) continue;
            List<String> current = memberRoleForUpdate(grant.projectId(), userId);
            if (!current.isEmpty() && current.getFirst().equals(grant.role())) {
                jdbc.update("DELETE FROM project_members WHERE project_id=? AND user_id=?",
                        grant.projectId(), userId);
                MemberAuditService.write(jdbc, now, grant.projectId(), userId, userId, "oidc", "revoke",
                        grant.role(), null, grant.group());
                events.publishEvent(new ProjectService.MemberAccessRevoked(grant.projectId(), userId));
            }
            deleteGrant(grant.projectId(), userId);
        }
    }

    private List<String> memberRoleForUpdate(long projectId, long userId) {
        return jdbc.queryForList("""
                SELECT member_role FROM project_members WHERE project_id=? AND user_id=? FOR UPDATE
                """, String.class, projectId, userId);
    }

    private void deleteGrant(long projectId, long userId) {
        jdbc.update("DELETE FROM oidc_granted_memberships WHERE project_id=? AND user_id=?", projectId, userId);
    }

    private Set<String> checkedGroups(List<String> groups) {
        if (groups == null) return Set.of();
        Set<String> kept = new HashSet<>();
        for (String group : groups) {
            if (invalidGroup(group)) throw OidcState.denied();
            kept.add(group);
        }
        if (kept.size() > MAX_GROUPS) throw OidcState.denied();
        return kept;
    }

    private boolean invalidGroup(String group) {
        return group == null || group.isBlank() || bytes(group).length > 255;
    }

    private static int rank(String role) {
        return "developer".equals(role) ? 2 : 1;
    }

    private GroupRole mapGroupRole(ResultSet rs) throws SQLException {
        return new GroupRole(new String(rs.getBytes("group_name"), StandardCharsets.UTF_8),
                rs.getLong("project_id"), rs.getString("member_role"), rs.getLong("assigned_by"),
                rs.getObject("assigned_at", LocalDateTime.class));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private record Mapping(String group, long projectId, String role) { }
    private record Desired(String role, String group) { }
    private record Grant(long projectId, String role, String group) { }
}
