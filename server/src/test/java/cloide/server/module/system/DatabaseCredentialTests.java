package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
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

class DatabaseCredentialTests {
    private static final long ADMIN = 7L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T13:00:00Z"), ZoneOffset.UTC);
    private JdbcTemplate jdbc;
    private ProjectAccess access;
    private Path secretFile;
    private HikariConfig config;
    private HikariPoolMXBean pool;
    private Connection connection;
    private HikariDataSource hikari;

    @BeforeEach
    void open() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V102__database_credential_rotations.sql"))
                .execute(db);
        access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ADMIN, "admin", "admin", "approved", null, null));
        secretFile = Files.createTempFile("cloide-db-password", ".txt");
        Files.writeString(secretFile, "new-secret\n");
        config = new HikariConfig();
        config.setPassword("old-secret");
        pool = mock(HikariPoolMXBean.class);
        connection = mock(Connection.class);
        when(connection.isValid(2)).thenReturn(true);
        hikari = mock(HikariDataSource.class);
        when(hikari.getHikariConfigMXBean()).thenReturn(config);
        when(hikari.getHikariPoolMXBean()).thenReturn(pool);
        when(hikari.getConnection()).thenReturn(connection);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
        try {
            if (secretFile != null) Files.deleteIfExists(secretFile);
        } catch (Exception ignored) {
            // 临时文件清理失败不影响断言。
        }
    }

    @Test
    void reloadsHikariPasswordAndRecordsAuditIdempotently() throws Exception {
        var service = new DatabaseCredentialService(hikari, jdbc, access, clock, secretFile.toString());
        UUID request = UUID.randomUUID();
        var rotated = service.reload(request);
        assertTrue(rotated.changed());
        assertEquals("new-secret", config.getPassword());
        assertEquals(ADMIN, rotated.actorId());
        assertEquals(Instant.parse("2026-12-15T13:00:00Z"), rotated.rotatedAt().toInstant(ZoneOffset.UTC));
        verify(pool).softEvictConnections();
        verify(hikari).getConnection();

        var replay = service.reload(request);
        assertEquals(rotated, replay);
        verify(hikari, times(1)).getConnection();
        assertEquals(1, service.list().size());

        Files.writeString(secretFile, "old-secret\n");
        config.setPassword("old-secret");
        var unchanged = service.reload(UUID.randomUUID());
        assertFalse(unchanged.changed());
        assertEquals("old-secret", config.getPassword());
    }

    @Test
    void missingUnreadableInvalidFilesAndNonHikariDatasourceAreRejected() throws Exception {
        var unconfigured = new DatabaseCredentialService(hikari, jdbc, access, clock, " ");
        assertEquals("credential_file_not_configured", problem(unconfigured, UUID.randomUUID()));

        var missing = new DatabaseCredentialService(hikari, jdbc, access, clock,
                secretFile.resolveSibling("missing").toString());
        assertEquals("credential_file_unreadable", problem(missing, UUID.randomUUID()));

        Files.writeString(secretFile, "bad\nsecret\n");
        var invalid = new DatabaseCredentialService(hikari, jdbc, access, clock, secretFile.toString());
        assertEquals("credential_invalid", problem(invalid, UUID.randomUUID()));

        Files.writeString(secretFile, "valid-secret\n");
        var h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:not-hikari;MODE=MySQL");
        var notHikari = new DatabaseCredentialService(h2, jdbc, access, clock, secretFile.toString());
        assertEquals("datasource_not_hikari", problem(notHikari, UUID.randomUUID()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM database_credential_rotations", Integer.class));
    }

    @Test
    void failedConnectionValidationRestoresPreviousPassword() throws Exception {
        when(connection.isValid(2)).thenReturn(false);
        var service = new DatabaseCredentialService(hikari, jdbc, access, clock, secretFile.toString());
        assertEquals("database_credential_rejected", problem(service, UUID.randomUUID()));
        assertEquals("old-secret", config.getPassword());
        verify(pool, times(2)).softEvictConnections();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM database_credential_rotations", Integer.class));
    }

    @Test
    void nonAdminAndInvalidRequestAreRejected() {
        var service = new DatabaseCredentialService(hikari, jdbc, access, clock, secretFile.toString());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                assertThrows(BusinessException.class, () -> service.reload(null)).getErrorCode());
        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(access).requireAdmin();
        assertEquals(ErrorCode.FORBIDDEN,
                assertThrows(BusinessException.class, () -> service.reload(UUID.randomUUID())).getErrorCode());
        assertEquals(ErrorCode.FORBIDDEN,
                assertThrows(BusinessException.class, service::list).getErrorCode());
    }

    private static String problem(DatabaseCredentialService service, UUID request) {
        var error = assertThrows(BusinessException.class, () -> service.reload(request));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, error.getErrorCode());
        return ((DatabaseCredentialService.CredentialProblem) error.getData()).reason();
    }
}
