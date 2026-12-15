package cloide.server.module.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ServerDrainServiceTests {
    private JdbcTemplate jdbc;
    private ServerDrainService drains;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V87__server_drains.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        ServerService servers = mock(ServerService.class);
        when(servers.existsActive(11L)).thenReturn(true);
        when(servers.existsActive(99L)).thenReturn(false);
        drains = new ServerDrainService(jdbc, servers,
                Clock.fixed(Instant.parse("2026-12-15T05:10:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void close() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void startKeepsTheOriginalTimeAndStopLetsTheNodeAcceptWorkAgain() {
        var first = drains.start(11, 5);
        assertTrue(first.draining());
        assertEquals(5L, first.requestedBy());
        var again = drains.start(11, 8);
        assertEquals(first.requestedAt(), again.requestedAt());
        assertEquals(5L, again.requestedBy());
        assertEquals(first, drains.get(11));
        assertFalse(drains.stop(11).draining());
        assertFalse(drains.get(11).draining());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> drains.start(99, 5)).getErrorCode());
    }
}
