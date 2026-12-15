package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ClusterInstanceRegistryTests {
    private JdbcTemplate jdbc;
    private ProjectAccess access;
    private MutableClock clock;
    private ClusterInstanceIdentity identity;
    private ClusterInstanceRegistry registry;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT, agent_token_revoked_at DATETIME)");
        jdbc.update("INSERT INTO servers(id,deleted) VALUES (8,0)");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V47__node_connection_ownership.sql"),
                new ClassPathResource("db/migration/V75__node_dispatch_leases.sql"),
                new ClassPathResource("db/migration/V107__cluster_instances.sql")).execute(db);
        access = mock(ProjectAccess.class);
        clock = new MutableClock(Instant.parse("2026-12-15T13:00:00Z"));
        identity = new ClusterInstanceIdentity();
        registry = new ClusterInstanceRegistry(identity, jdbc, clock, access);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void registerHeartbeatCountsAndStopAreVisibleToAdmin() {
        registry.register();
        var initial = registry.instances();
        assertEquals(1, initial.size());
        var instance = initial.getFirst();
        assertEquals(identity.id(), instance.instanceId());
        assertEquals("2026-12-15T13:00:00Z", instance.startedAt());
        assertEquals("2026-12-15T13:00:00Z", instance.heartbeatAt());
        assertNull(instance.stoppedAt());
        assertTrue(instance.live());
        assertEquals(0, instance.ownedNodes());
        assertEquals(0, instance.activeLeases());

        var ownership = new AccountOwnership();
        ownership.claim();
        jdbc.update("""
                INSERT INTO node_dispatch_leases(server_id,holder,leased_until) VALUES (8,?,?)
                """, identity.id(), LocalDateTime.of(2026, 12, 15, 13, 1));
        instance = registry.instances().getFirst();
        assertEquals(1, instance.ownedNodes());
        assertEquals(1, instance.activeLeases());

        clock.set(Instant.parse("2026-12-15T13:02:00Z"));
        instance = registry.instances().getFirst();
        assertFalse(instance.live());
        assertNull(instance.stoppedAt());
        registry.heartbeat();
        instance = registry.instances().getFirst();
        assertTrue(instance.live());
        assertEquals("2026-12-15T13:02:00Z", instance.heartbeatAt());
        assertEquals(0, instance.activeLeases());

        registry.stop();
        instance = registry.instances().getFirst();
        assertFalse(instance.live());
        assertNotNull(instance.stoppedAt());
        assertEquals("2026-12-15T13:02:00Z", instance.stoppedAt());
        // 停止后的实例心跳不再刷新。
        clock.set(Instant.parse("2026-12-15T13:03:00Z"));
        registry.heartbeat();
        assertEquals("2026-12-15T13:02:00Z", registry.instances().getFirst().heartbeatAt());
    }

    @Test
    void nonAdminIsForbiddenAndRegistrationIsIdempotent() {
        registry.register();
        registry.register();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM cluster_instances", Integer.class));
        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(access).requireAdmin();
        assertEquals(ErrorCode.FORBIDDEN,
                assertThrows(BusinessException.class, () -> registry.instances()).getErrorCode());
    }

    private final class AccountOwnership {
        private final cloide.server.websocket.AgentConnectionOwnership ownership =
                new cloide.server.websocket.AgentConnectionOwnership(jdbc, identity);

        void claim() {
            ownership.claim(8, "session-1", () -> { });
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant instant) {
            this.instant = instant;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
