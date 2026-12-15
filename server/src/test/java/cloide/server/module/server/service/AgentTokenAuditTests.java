package cloide.server.module.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import cloide.server.module.server.entity.ServerEntity;
import cloide.server.module.server.mapper.ServerMapper;
import cloide.server.security.AuthenticatedUser;
import cloide.server.websocket.AgentConnectionRegistry;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class AgentTokenAuditTests {
    private static final long SERVER = 11L;
    private static final long ADMIN = 7L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T13:00:00Z"), ZoneOffset.UTC);
    private JdbcTemplate jdbc;
    private ServerMapper mapper;
    private AgentTokenServiceImpl service;
    private AgentConnectionRegistry registry;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V106__agent_token_audit_events.sql"))
                .execute(db);
        mapper = mock(ServerMapper.class);
        service = new AgentTokenServiceImpl(mapper, new AppProperties(), jdbc, clock);
        registry = mock(AgentConnectionRegistry.class);
        ReflectionTestUtils.setField(service, "connections", registry);
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new AuthenticatedUser(ADMIN, "admin", "admin", "approved", null, null), null, List.of()));
    }

    @AfterEach
    void close() {
        SecurityContextHolder.clearContext();
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void lifecycleActionsAppendAuditAndRevokeTriggersSessionRevocation() {
        ServerEntity server = server(SERVER, null);
        when(mapper.selectActiveServerAgentTokenById(SERVER)).thenReturn(server);
        when(mapper.registerAgentToken(eq(SERVER), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(1);
        when(mapper.rotateAgentToken(eq(SERVER), anyString(), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(1);
        when(mapper.revokeAgentToken(eq(SERVER), any(LocalDateTime.class))).thenReturn(1);

        var registered = service.register(SERVER);
        assertNotNull(registered.agentToken());
        server.setAgentTokenHash("sha256:" + "a".repeat(64));
        var rotated = service.rotate(SERVER);
        assertNotNull(rotated.agentToken());
        service.revoke(SERVER);
        verify(registry).revokeOnCommit(SERVER);

        var events = service.audit(SERVER);
        assertEquals(3, events.size());
        assertEquals("revoke", events.get(0).action());
        assertEquals("rotate", events.get(1).action());
        assertEquals("register", events.get(2).action());
        for (var event : events) {
            assertNotNull(event.eventId());
            assertEquals(SERVER, event.serverId());
            assertEquals(ADMIN, event.actorId());
            assertEquals(LocalDateTime.of(2026, 12, 15, 13, 0), event.createdAt());
        }
        assertEquals(3, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_token_audit_events WHERE server_id=?", Integer.class, SERVER));
        assertNotNull(registered.agentToken());
        assertNotNull(rotated.agentToken());
    }

    @Test
    void enrollmentActorIsSystemZeroAndFailedActionsWriteNoAudit() {
        SecurityContextHolder.clearContext();
        ServerEntity server = server(SERVER, null);
        when(mapper.selectActiveServerAgentTokenById(SERVER)).thenReturn(server);
        when(mapper.registerAgentToken(eq(SERVER), anyString(), anyString(), any(LocalDateTime.class))).thenReturn(1);
        service.register(SERVER);
        var events = service.audit(SERVER);
        assertEquals(1, events.size());
        assertEquals(0L, events.getFirst().actorId());
        assertEquals("register", events.getFirst().action());

        // 已有活 Token 时 register 冲突，不追加审计行。
        ServerEntity live = server(12L, "sha256:" + "b".repeat(64));
        when(mapper.selectActiveServerAgentTokenById(12L)).thenReturn(live);
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> service.register(12L)).getErrorCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_token_audit_events WHERE server_id=?", Integer.class, 12L));
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> service.audit(99L)).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                assertThrows(BusinessException.class, () -> service.audit(0L)).getErrorCode());
    }

    private ServerEntity server(long id, String hash) {
        ServerEntity server = new ServerEntity();
        server.setId(id);
        server.setAgentId("agent-" + id);
        server.setAgentTokenHash(hash);
        return server;
    }
}
