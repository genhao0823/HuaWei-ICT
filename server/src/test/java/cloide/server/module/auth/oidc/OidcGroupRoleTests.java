package cloide.server.module.auth.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.auth.entity.UserEntity;
import cloide.server.module.auth.mapper.UserMapper;
import cloide.server.module.auth.service.UserService;
import cloide.server.module.auth.vo.LoginVo;
import cloide.server.module.project.service.ProjectService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class OidcGroupRoleTests {
    private static final long USER = 5L, ADMIN = 1L, A = 50L, B = 51L, C = 52L, D = 53L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private final OidcSettings settings = enabledSettings("groups");
    private final UserMapper users = mock(UserMapper.class);
    private final UserService sessions = mock(UserService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private JdbcTemplate jdbc;
    private OidcAccounts accounts;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE projects(id BIGINT PRIMARY KEY, name VARCHAR(100));
                CREATE TABLE project_members(
                    project_id BIGINT NOT NULL, user_id BIGINT NOT NULL, member_role VARCHAR(20) NOT NULL,
                    PRIMARY KEY (project_id, user_id));
                """);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V45__enterprise_oidc.sql"),
                new ClassPathResource("db/migration/V90__oidc_group_roles.sql"),
                new ClassPathResource("db/migration/V91__project_member_audit.sql")).execute(db);
        jdbc.update("INSERT INTO users VALUES (5,'user','approved')");
        jdbc.update("INSERT INTO projects VALUES (50,'a'),(51,'b'),(52,'c'),(53,'d')");
        jdbc.update("""
                INSERT INTO oidc_account_mappings(user_id,issuer,subject_id,assigned_by,assigned_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP(6))
                """, USER, bytes(settings.issuer), bytes("sub-5"), ADMIN);
        accounts = new OidcAccounts(jdbc, settings, users, sessions, events, clock);
        when(sessions.loginVerifiedIdentity(USER)).thenReturn(mock(LoginVo.class));
        var user = mock(UserEntity.class);
        when(user.getReviewStatus()).thenReturn("approved");
        when(users.selectAuthenticationUserById(USER)).thenReturn(user);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void groupRoleMappingRequiresEnabledValidInputAndIsAuditable() {
        assertTrue(accounts.listGroupRoles().isEmpty());
        var created = accounts.upsertGroupRole("ops/on-call", A, "viewer", ADMIN);
        assertEquals("ops/on-call", created.group());
        assertEquals(A, created.projectId());
        assertEquals("viewer", created.role());
        assertEquals(ADMIN, created.assignedBy());

        accounts.upsertGroupRole("ops/on-call", A, "developer", 2L);
        var listed = accounts.listGroupRoles();
        assertEquals(1, listed.size());
        assertEquals("developer", listed.getFirst().role());
        assertEquals(2L, listed.getFirst().assignedBy());

        for (var invalid : List.of("owner", "admin", "")) {
            assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                    assertThrows(BusinessException.class, () -> accounts.upsertGroupRole("ops/on-call", A, invalid, ADMIN))
                            .getErrorCode());
        }
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                assertThrows(BusinessException.class, () -> accounts.upsertGroupRole(" ", A, "viewer", ADMIN))
                        .getErrorCode());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> accounts.upsertGroupRole("ops/on-call", 999L, "viewer", ADMIN))
                        .getErrorCode());
        accounts.removeGroupRole("ops/on-call", A);
        accounts.removeGroupRole("ops/on-call", A);
        assertTrue(accounts.listGroupRoles().isEmpty());

        var disabledSettings = new OidcSettings(false, "", "", "", "", "", "", "", "groups");
        var disabledAccounts = new OidcAccounts(jdbc, disabledSettings, users, sessions, events, clock);
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                assertThrows(BusinessException.class, () -> disabledAccounts.upsertGroupRole("ops", A, "viewer", ADMIN))
                        .getErrorCode());
        assertTrue(disabledAccounts.listGroupRoles().isEmpty());
    }

    @Test
    void loginGrantsStrongestRoleAndRevokesRemovedGroupsWithoutTouchingOwner() {
        accounts.upsertGroupRole("ops", A, "viewer", ADMIN);
        accounts.upsertGroupRole("eng", A, "developer", ADMIN);
        accounts.upsertGroupRole("ops", B, "viewer", ADMIN);
        accounts.upsertGroupRole("ops", D, "developer", ADMIN);
        jdbc.update("INSERT INTO project_members VALUES (?,?,'viewer')", C, USER);
        jdbc.update("INSERT INTO project_members VALUES (?,?,'owner')", D, USER);

        accounts.login("sub-5", List.of("ops", "eng"));

        assertEquals("developer", role(A));
        assertEquals("viewer", role(B));
        assertEquals("viewer", role(C));
        assertEquals("owner", role(D));
        assertEquals(2, count("SELECT COUNT(*) FROM oidc_granted_memberships WHERE user_id=?", USER));

        accounts.login("sub-5", List.of("eng"));

        assertEquals("developer", role(A));
        assertNull(role(B));
        assertEquals("viewer", role(C));
        assertEquals("owner", role(D));
        assertEquals(List.of(new ProjectService.MemberAccessRevoked(B, USER)), revokedEvents());

        accounts.login("sub-5", List.of());

        assertNull(role(A));
        assertEquals("viewer", role(C));
        assertEquals("owner", role(D));
        assertEquals(0, count("SELECT COUNT(*) FROM oidc_granted_memberships WHERE user_id=?", USER));
        assertEquals(List.of(new ProjectService.MemberAccessRevoked(B, USER),
                new ProjectService.MemberAccessRevoked(A, USER)), revokedEvents());
        assertEquals(4, count("SELECT COUNT(*) FROM project_member_audit WHERE actor_type='oidc' AND actor_id=?", USER));
        assertEquals(2, count("SELECT COUNT(*) FROM project_member_audit WHERE actor_type='oidc' AND action='revoke'"));
    }

    @Test
    void groupClaimIsAuthoritativeForNonOwnerMembersWhileMapped() {
        accounts.upsertGroupRole("ops", A, "developer", ADMIN);
        accounts.login("sub-5", List.of("ops"));
        assertEquals("developer", role(A));

        accounts.upsertGroupRole("ops", A, "viewer", ADMIN);
        accounts.login("sub-5", List.of("ops"));
        assertEquals("viewer", role(A));
        assertEquals(List.of(new ProjectService.MemberAccessRevoked(A, USER)), revokedEvents());

        // 手工改大角色也会在下次组声明登录时回到组角色。
        jdbc.update("UPDATE project_members SET member_role='developer' WHERE project_id=? AND user_id=?", A, USER);
        accounts.login("sub-5", List.of("ops"));
        assertEquals("viewer", role(A));

        // 手工删除成员后，只要组声明仍命中，下次登录按目录声明重新加入。
        jdbc.update("DELETE FROM project_members WHERE project_id=? AND user_id=?", A, USER);
        accounts.login("sub-5", List.of("ops"));
        assertEquals("viewer", role(A));

        // 组声明不再命中且当前角色仍是组写入的角色时撤销成员关系。
        accounts.removeGroupRole("ops", A);
        accounts.login("sub-5", List.of());
        assertNull(role(A));
        assertEquals(0, count("SELECT COUNT(*) FROM oidc_granted_memberships WHERE user_id=?", USER));
    }

    @Test
    void removalOfGroupDoesNotRemoveManuallyChangedOrOwnerMembership() {
        accounts.upsertGroupRole("ops", A, "viewer", ADMIN);
        accounts.login("sub-5", List.of("ops"));
        jdbc.update("UPDATE project_members SET member_role='developer' WHERE project_id=? AND user_id=?", A, USER);
        accounts.removeGroupRole("ops", A);
        accounts.login("sub-5", List.of());
        assertEquals("developer", role(A));
        assertEquals(0, count("SELECT COUNT(*) FROM oidc_granted_memberships WHERE user_id=?", USER));

        accounts.upsertGroupRole("ops", B, "developer", ADMIN);
        jdbc.update("INSERT INTO project_members VALUES (?,?,'owner')", B, USER);
        accounts.login("sub-5", List.of("ops"));
        assertEquals("owner", role(B));
        assertEquals(0, count("SELECT COUNT(*) FROM oidc_granted_memberships WHERE project_id=? AND user_id=?", B, USER));
    }

    @Test
    void groupsClaimMustBeBoundedStringArrayAndMissingMeansNoGroups() {
        assertTrue(OidcIdentityProvider.readGroups(Map.of(), "groups").isEmpty());
        assertTrue(OidcIdentityProvider.readGroups(Map.of("groups", List.of()), "groups").isEmpty());
        assertEquals(List.of("a", "b"), OidcIdentityProvider.readGroups(
                Map.of("groups", List.of("a", "b", "a")), "groups"));
        assertEquals(List.of("x"), OidcIdentityProvider.readGroups(
                Map.of("team.groups", List.of("x")), "team.groups"));

        for (Object bad : List.of("admin", List.of(123), List.of(" "), List.of("x".repeat(256)),
                java.util.stream.IntStream.range(0, 101).mapToObj(i -> "g" + i).toList())) {
            assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(BusinessException.class,
                    () -> OidcIdentityProvider.readGroups(Map.of("groups", bad), "groups")).getErrorCode());
        }
        Map<String, Object> nullValue = new java.util.HashMap<>();
        nullValue.put("groups", null);
        assertTrue(OidcIdentityProvider.readGroups(nullValue, "groups").isEmpty());
    }

    private OidcSettings enabledSettings(String groupsClaim) {
        return new OidcSettings(true, "https://idp.example.test", "https://idp.example.test/auth",
                "https://idp.example.test/token", "https://idp.example.test/jwks",
                "cloide", "secret", "https://console.example.test/", groupsClaim);
    }

    private String role(long projectId) {
        return jdbc.queryForList("SELECT member_role FROM project_members WHERE project_id=? AND user_id=?",
                String.class, projectId, USER).stream().findFirst().orElse(null);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private List<ProjectService.MemberAccessRevoked> revokedEvents() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        org.mockito.Mockito.verify(events, atLeast(0)).publishEvent(captor.capture());
        return captor.getAllValues().stream()
                .filter(ProjectService.MemberAccessRevoked.class::isInstance)
                .map(ProjectService.MemberAccessRevoked.class::cast)
                .toList();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
