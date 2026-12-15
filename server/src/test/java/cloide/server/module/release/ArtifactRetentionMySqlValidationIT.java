package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.assertEquals;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/** 在显式隔离 MySQL 库中验证 V89 的 DDL、项目保留策略更新和清理 SQL 的 MySQL 方言行为。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = ArtifactRetentionMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ArtifactRetentionMySqlValidationIT {
    private static final long PROJECT = 990091L;
    private static final long OTHER_PROJECT = 990092L;
    private static final long ACTOR = 990093L;
    @TempDir Path storage;

    @Autowired
    private JdbcTemplate jdbc;

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private ArtifactRetentionService retentions;

    @BeforeEach
    void open() {
        cleanup();
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ACTOR, "operator", "user", "approved", null, null));
        retentions = new ArtifactRetentionService(jdbc, access, new ArtifactFiles(storage.toString(), 1024), clock);
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM project_artifact_retentions WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
        jdbc.update("DELETE FROM project_acceptance_records WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
        jdbc.update("DELETE FROM release_authorizations WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
        jdbc.update("DELETE FROM project_releases WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
        jdbc.update("DELETE FROM release_targets WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
        jdbc.update("DELETE FROM project_artifacts WHERE project_id IN (?,?)", PROJECT, OTHER_PROJECT);
    }

    @Test
    void v89CreatesRetentionTableAndSha256IndexOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '89' AND success = 1", Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'project_artifact_retentions'
                """, Integer.class));
        List<String> columns = jdbc.queryForList("""
                SELECT COLUMN_NAME FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_artifact_retentions'
                ORDER BY ORDINAL_POSITION
                """, String.class);
        assertEquals(List.of("project_id", "retention_days", "updated_by", "updated_at"), columns);
        List<String> indexes = jdbc.queryForList("""
                SELECT DISTINCT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_artifacts'
                """, String.class);
        assertTrue(indexes.contains("idx_project_artifacts_sha256"));
    }

    @Test
    void policyUpsertsAndCleanupOnlyRemovesExpiredUnreferencedRowsOnMySql() {
        var expired = artifact(PROJECT, "2026-11-01T00:00:00", "expired");
        var fresh = artifact(PROJECT, "2026-12-10T00:00:00", "fresh");
        var released = artifact(PROJECT, "2026-11-01T00:00:00", "released");
        var authorized = artifact(PROJECT, "2026-11-01T00:00:00", "authorized");
        var accepted = artifact(PROJECT, "2026-11-01T00:00:00", "accepted");
        release(released);
        authorization(authorized);
        acceptance(accepted);
        var shared = artifact(OTHER_PROJECT, "2026-11-01T00:00:00", "expired");

        retentions.set(PROJECT, 30);
        assertEquals(30, retentions.set(PROJECT, 30).retentionDays());
        assertEquals(30, retentions.get(PROJECT).retentionDays());

        var result = retentions.cleanupExpired();
        assertEquals(1, result.policies());
        assertEquals(1, result.artifactsDeleted());
        assertEquals(0, count("SELECT COUNT(*) FROM project_artifacts WHERE id=?", expired));
        for (var kept : List.of(fresh, released, authorized, accepted, shared)) {
            assertEquals(1, count("SELECT COUNT(*) FROM project_artifacts WHERE id=?", kept));
        }
        assertEquals(new ArtifactRetentionService.Cleanup(1, 0, 0, 0), retentions.cleanupExpired());
        assertEquals(null, retentions.clear(PROJECT).retentionDays());
        assertEquals(null, retentions.get(PROJECT).retentionDays());
    }

    @Test
    void v103AddsArtifactDigestLockTableOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '103' AND success = 1", Integer.class));
        assertEquals(4, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'artifact_digest_locks'
                """, Integer.class));
        assertEquals("char(64)", jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'artifact_digest_locks' AND column_name = 'digest'
                """, String.class));
        Integer expiry = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'artifact_digest_locks'
                  AND index_name = 'idx_artifact_digest_locks_expiry'
                """, Integer.class);
        assertEquals(1, expiry);
    }

    @Test
    void digestLockSerializesAcrossMySqlConnections() throws Exception {
        String digest = "b".repeat(64);
        var held = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(() -> ArtifactBlobLocks.call(jdbc, clock, digest, () -> {
                held.countDown();
                try {
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new java.io.IOException("test timeout");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("interrupted", interrupted);
                }
                return "first";
            }));
            assertTrue(held.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var busy = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                    () -> ArtifactBlobLocks.call(jdbc, clock, digest, () -> "second",
                            java.time.Duration.ofMinutes(1), java.time.Duration.ofMillis(200)));
            assertEquals("artifact digest lock timeout", busy.getMessage());
            release.countDown();
            assertEquals("first", first.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, count("SELECT COUNT(*) FROM artifact_digest_locks WHERE digest=?", digest));
            assertEquals("third", ArtifactBlobLocks.call(jdbc, clock, digest, () -> "third",
                    java.time.Duration.ofMinutes(1), java.time.Duration.ofMillis(500)));
        } finally {
            release.countDown();
            executor.shutdownNow();
            jdbc.update("DELETE FROM artifact_digest_locks WHERE digest=?", digest);
        }
    }

    private String artifact(long project, String createdAt, String content) {
        String id = UUID.randomUUID().toString();
        String sha;
        try {
            sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        jdbc.update("""
                INSERT INTO project_artifacts
                  (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, id, project, UUID.randomUUID().toString(), "orders", "a".repeat(40), "static-tar",
                sha, content.length(), ACTOR, LocalDateTime.parse(createdAt));
        return id;
    }

    private void release(String artifactId) {
        jdbc.update("INSERT INTO release_targets(project_id,environment,service,generation) VALUES (?, 'test', 'orders', 1)",
                PROJECT);
        jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,status,
                   requested_by,created_at)
                VALUES (?,?,?,'test','orders',13,1,'deploy',?,'healthy',?,?)
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), PROJECT, artifactId, ACTOR,
                LocalDateTime.of(2026, 11, 1, 0, 0));
    }

    private void authorization(String artifactId) {
        jdbc.update("""
                INSERT INTO release_authorizations
                  (id,request_id,project_id,environment,service,server_id,artifact_id,migration_phase,delivery,
                   expires_at,approved_by,created_at)
                VALUES (?,?,?,'prod','orders',13,?,'none','http',?,?,?)
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), PROJECT, artifactId,
                LocalDateTime.of(2026, 12, 16, 0, 0), ACTOR, LocalDateTime.of(2026, 12, 15, 0, 0));
    }

    private void acceptance(String artifactId) {
        jdbc.update("""
                INSERT INTO project_acceptance_records
                  (id,project_id,request_id,request_sha,created_by,merge_run_id,requirement_title,status,
                   evidence_json,created_at)
                VALUES (?,?,?,?,?,?,?,'accepted',?,?)
                """, UUID.randomUUID().toString(), PROJECT, UUID.randomUUID().toString(), "f".repeat(64), ACTOR,
                UUID.randomUUID().toString(), "订单取消",
                "{\"releases\":[{\"artifactId\":\"" + artifactId + "\"}]}", LocalDateTime.of(2026, 12, 1, 0, 0));
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    static final class TargetDatabaseGuard implements
            org.springframework.context.ApplicationContextInitializer<org.springframework.context.ConfigurableApplicationContext> {
        @Override
        public void initialize(org.springframework.context.ConfigurableApplicationContext context) {
            if (!"true".equalsIgnoreCase(System.getenv("RUN_MYSQL_VALIDATION_TESTS"))) {
                throw new IllegalStateException("MySQL validation requires RUN_MYSQL_VALIDATION_TESTS=true");
            }
            String host = System.getenv("DB_HOST");
            String database = System.getenv("DB_NAME");
            if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                throw new IllegalStateException("MySQL validation requires a local DB_HOST");
            }
            if (database == null || database.isBlank() || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException("MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
