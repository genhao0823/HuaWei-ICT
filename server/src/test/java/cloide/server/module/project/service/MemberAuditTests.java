package cloide.server.module.project.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class MemberAuditTests {
    private static final long OWNER = 2L, TARGET = 3L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private JdbcTemplate jdbc;
    private ProjectService projects;
    private MemberAuditService audits;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE servers(id BIGINT PRIMARY KEY, name VARCHAR(100), deleted INT, agent_status VARCHAR(20));
                """);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V38__project_members_environments_and_nodes.sql"),
                new ClassPathResource("db/migration/V91__project_member_audit.sql")).execute(db);
        jdbc.update("INSERT INTO users VALUES (2,'user','approved'),(3,'user','approved')");
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(OWNER, "owner", "user", "approved", null, null));
        projects = new ProjectService(jdbc, access, mock(ApplicationEventPublisher.class), clock);
        audits = new MemberAuditService(jdbc, access);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void manualProjectMembershipChangesAreAppendedAndReadableByCursorAndUser() {
        var project = projects.create("orders").id();
        projects.setMember(project, TARGET, "viewer");
        projects.setMember(project, TARGET, "developer");
        projects.setMember(project, TARGET, "developer");
        projects.removeMember(project, TARGET);

        var all = audits.list(project, 0, 100, null);
        assertEquals(4, all.size());
        assertEquals("grant", all.get(0).action());
        assertEquals("owner", all.get(0).toRole());
        assertEquals("user", all.get(0).actorType());
        assertEquals(OWNER, all.get(0).actorId());
        assertEquals("grant", all.get(1).action());
        assertEquals("viewer", all.get(1).toRole());
        assertEquals("change_role", all.get(2).action());
        assertEquals("viewer", all.get(2).fromRole());
        assertEquals("developer", all.get(2).toRole());
        assertEquals("revoke", all.get(3).action());
        assertEquals("developer", all.get(3).fromRole());
        assertEquals(null, all.get(3).toRole());

        var latest = audits.list(project, all.get(1).id(), 100, TARGET);
        assertEquals(2, latest.size());
        assertEquals("change_role", latest.get(0).action());
        assertEquals("revoke", latest.get(1).action());
        assertEquals(java.util.List.of(), audits.list(project, 0, 100, 999L));

        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> audits.list(project, -1, 100, null)).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> audits.list(project, 0, 101, null)).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> audits.list(project, 0, 100, 0L)).getErrorCode());
    }
}
