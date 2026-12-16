package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.NodeCapabilities;
import cloide.server.module.project.service.ProjectAccess;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在显式隔离 MySQL 库中验证 V53 源码同步两表的 DDL、唯一键，以及撤权取消、
 * 过期授权清理、最新三条有效授权的封顶与下载行为。
 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = RepositorySourceIdentityMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class SourceSyncMySqlValidationIT {

    private static final long REMOTE_ID = 910000053L;
    private static final long OTHER_REMOTE_ID = 910000054L;
    private static final String SYNC_ID = "33333333-3333-3333-3333-333333333333";
    private static final String OTHER_SYNC_ID = "66666666-6666-6666-6666-666666666666";
    private static final String GRANT_ID = "44444444-4444-4444-4444-444444444444";
    private static final Instant NOW = Instant.parse("2099-01-01T08:00:00Z");
    private static final String BUNDLE_SHA256 = "b".repeat(64);

    @TempDir
    private Path temp;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private SourceSyncService service;
    private Path bundle;

    @BeforeEach
    void setUp() throws Exception {
        tearDown();
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        ProjectAccess access = mock(ProjectAccess.class);
        when(access.canRun(anyLong(), anyLong(), anyLong())).thenReturn(true);
        RepositoryService repositories = mock(RepositoryService.class);
        SourceBundleStore bundleStore = new SourceBundleStore(temp.toString(), 1024 * 1024);
        bundle = temp.resolve(BUNDLE_SHA256.substring(0, 2)).resolve(BUNDLE_SHA256);
        Files.createDirectories(bundle.getParent());
        Files.writeString(bundle, "mysql grant cap");
        @SuppressWarnings("unchecked")
        ObjectProvider<SourceSyncChannel> channel = mock(ObjectProvider.class);
        service = new SourceSyncService(new SourceSyncStore(jdbcTemplate), mock(SourceIdentityService.class),
                repositories, mock(SourceBundleService.class), bundleStore, mock(NodeCapabilities.class), access,
                new TransactionTemplate(transactionManager), clock, channel);
    }

    @AfterEach
    void tearDown() {
        if (jdbcTemplate == null) return;
        jdbcTemplate.update("DELETE FROM source_sync_grants WHERE sync_id IN (?, ?)", SYNC_ID, OTHER_SYNC_ID);
        jdbcTemplate.update("DELETE FROM source_syncs WHERE repository_id IN (?, ?)", REMOTE_ID, OTHER_REMOTE_ID);
    }

    @Test
    void v53ShouldCreateSyncTablesAndUniqueKeys() {
        Integer migrationCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                WHERE version = '53' AND success = 1
                """, Integer.class);
        Integer tableCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name IN
                    ('source_syncs','source_sync_grants')
                """, Integer.class);
        assertEquals(1, migrationCount);
        assertEquals(2, tableCount);

        insertSync("queued");
        assertThrows(DuplicateKeyException.class, () -> insertSync("queued"));
        jdbcTemplate.update("""
                INSERT INTO source_sync_grants(grant_id, sync_id, server_id, secret_hash, expires_at, claimed_at)
                VALUES (?,?,?,?,'2099-01-01 00:00:00','2026-01-01 00:00:00')
                """, GRANT_ID, SYNC_ID, 2L, "a".repeat(64));
        assertThrows(DuplicateKeyException.class, () -> jdbcTemplate.update("""
                INSERT INTO source_sync_grants(grant_id, sync_id, server_id, secret_hash, expires_at, claimed_at)
                VALUES (?,?,?,?,'2099-01-01 00:00:00','2026-01-01 00:00:00')
                """, GRANT_ID, SYNC_ID, 2L, "b".repeat(64)));
    }

    @Test
    void cancelOpenByRepositoryMarksNonTerminalAndDeletesGrants() {
        insertSync("transferring");
        jdbcTemplate.update("""
                INSERT INTO source_sync_grants(grant_id, sync_id, server_id, secret_hash, expires_at, claimed_at)
                VALUES (?,?,?,?,'2099-01-01 00:00:00','2026-01-01 00:00:00')
                """, GRANT_ID, SYNC_ID, 2L, "a".repeat(64));
        int cancelled = jdbcTemplate.update("""
                UPDATE source_syncs SET status = 'cancelled', last_error = 'binding_revoked',
                    updated_at = CURRENT_TIMESTAMP(6)
                WHERE repository_id = ? AND status IN ('queued','preparing','transferring','verifying','cancelling')
                """, REMOTE_ID);
        int deleted = jdbcTemplate.update("""
                DELETE FROM source_sync_grants WHERE sync_id IN (
                    SELECT sync_id FROM source_syncs WHERE repository_id = ?)
                """, REMOTE_ID);
        assertEquals(1, cancelled);
        assertEquals(1, deleted);
        assertEquals("cancelled", jdbcTemplate.queryForObject(
                "SELECT status FROM source_syncs WHERE sync_id = ?", String.class, SYNC_ID));
        Integer grants = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM source_sync_grants WHERE grant_id = ?", Integer.class, GRANT_ID);
        assertEquals(0, grants);
        // 已终态行再执行取消为 0 行，保证幂等。
        jdbcTemplate.update("UPDATE source_syncs SET status = 'ready', last_error = NULL WHERE sync_id = ?", SYNC_ID);
        int again = jdbcTemplate.update("""
                UPDATE source_syncs SET status = 'cancelled', last_error = 'binding_revoked',
                    updated_at = CURRENT_TIMESTAMP(6)
                WHERE repository_id = ? AND status IN ('queued','preparing','transferring','verifying','cancelling')
                """, REMOTE_ID);
        assertEquals(0, again);
        assertEquals("ready", jdbcTemplate.queryForObject(
                "SELECT status FROM source_syncs WHERE sync_id = ?", String.class, SYNC_ID));
        List<String> indexes = jdbcTemplate.queryForList("""
                SELECT INDEX_NAME FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'source_syncs'
                  AND INDEX_NAME IN ('uk_source_syncs_sync_id','idx_source_syncs_node_queue')
                """, String.class);
        assertTrue(indexes.contains("uk_source_syncs_sync_id"));
        assertTrue(indexes.contains("idx_source_syncs_node_queue"));
    }

    @Test
    void grantPrunesExpiredAndOverflowRowsThenAllowsOnlyNewestThreeDownloads() throws Exception {
        insertSync("transferring");
        insertSync(OTHER_SYNC_ID, OTHER_REMOTE_ID, "transferring");
        jdbcTemplate.update("UPDATE source_syncs SET bundle_sha256 = ?, byte_count = ? WHERE sync_id IN (?, ?)",
                BUNDLE_SHA256, Files.size(bundle), SYNC_ID, OTHER_SYNC_ID);
        LocalDateTime now = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
        var otherGrant = service.grant(2L, OTHER_SYNC_ID);
        var oldest = service.grant(2L, SYNC_ID);
        jdbcTemplate.update("UPDATE source_sync_grants SET claimed_at = ? WHERE grant_id = ?",
                now.minusSeconds(40), oldest.grantId());
        var expired = service.grant(2L, SYNC_ID);
        jdbcTemplate.update("UPDATE source_sync_grants SET expires_at = ?, claimed_at = ? WHERE grant_id = ?",
                now, now.minusSeconds(30), expired.grantId());
        var second = service.grant(2L, SYNC_ID);
        jdbcTemplate.update("UPDATE source_sync_grants SET claimed_at = ? WHERE grant_id = ?",
                now.minusSeconds(20), second.grantId());
        var third = service.grant(2L, SYNC_ID);
        jdbcTemplate.update("UPDATE source_sync_grants SET claimed_at = ? WHERE grant_id = ?",
                now.minusSeconds(10), third.grantId());

        var fourth = service.grant(2L, SYNC_ID);

        assertEquals(List.of(fourth.grantId(), third.grantId(), second.grantId()), jdbcTemplate.queryForList("""
                SELECT grant_id FROM source_sync_grants WHERE sync_id = ?
                ORDER BY claimed_at DESC, grant_id DESC
                """, String.class, SYNC_ID));
        assertEquals(3, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM source_sync_grants WHERE sync_id = ?", Integer.class, SYNC_ID));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM source_sync_grants WHERE grant_id IN (?, ?)",
                Integer.class, oldest.grantId(), expired.grantId()));
        for (var grant : List.of(fourth, third, second)) {
            assertEquals(bundle, service.content(2L, SYNC_ID, grant.grantId(), grant.secret()));
        }
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(BusinessException.class,
                () -> service.content(2L, SYNC_ID, oldest.grantId(), oldest.secret())).getErrorCode());
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(BusinessException.class,
                () -> service.content(2L, SYNC_ID, expired.grantId(), expired.secret())).getErrorCode());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM source_sync_grants WHERE sync_id = ?", Integer.class, OTHER_SYNC_ID));
        assertEquals(bundle, service.content(2L, OTHER_SYNC_ID, otherGrant.grantId(), otherGrant.secret()));
    }

    private void insertSync(String status) {
        insertSync(SYNC_ID, REMOTE_ID, status);
    }

    private void insertSync(String syncId, long remoteId, String status) {
        jdbcTemplate.update("""
                INSERT INTO source_syncs
                  (sync_id, project_id, repository_id, snapshot_id, server_id, created_by, binding_generation,
                   commit_sha, tree_sha, status, deadline, created_at, updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?, '2099-01-01 00:00:00', '2026-01-01 00:00:00', '2026-01-01 00:00:00')
                """, syncId, remoteId, remoteId, "55555555-5555-5555-5555-555555555555", 2L, 51L, 1L,
                "c".repeat(40), "t".repeat(40), status);
    }
}
