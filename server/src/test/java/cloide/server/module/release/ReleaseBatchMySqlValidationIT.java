package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import cloide.server.module.job.ProjectRun;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 在显式隔离 MySQL 8.4 库中验证 V112 表结构、列注释与索引，以及两节点滚动推进和失败自动止损。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = ReleaseBatchMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ReleaseBatchMySqlValidationIT {
    private static final long PROJECT = 910120001L;
    private static final long ACTOR = 910120002L;
    private static final long N1 = 910120003L;
    private static final long N2 = 910120004L;
    private static final String RUN = UUID.randomUUID().toString();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-16T10:00:00Z"), ZoneOffset.UTC);

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @TempDir
    Path storage;

    private TransactionTemplate tx;
    private ArtifactService artifacts;
    private ReleaseService releases;
    private ReleaseBatchService batches;

    @BeforeEach
    void seed() {
        cleanup();
        jdbc.update("INSERT INTO users(id,username,password_hash,role,review_status) VALUES (?,?,?,'admin','approved')",
                ACTOR, "release-batch-it-" + ACTOR, "{noop}hash");
        for (long server : List.of(N1, N2)) {
            jdbc.update("""
                    INSERT INTO servers(id,name,host,ssh_host,ssh_user,ssh_auth_type,deleted)
                    VALUES (?,?,?,?, 'cloide', 'password', 0)
                    """, server, "release-batch-it-" + server, "release-batch-it-" + server + ".local",
                    "127.0.0.1");
            jdbc.update("INSERT INTO project_nodes(project_id,server_id,environment) VALUES (?,?,'test')",
                    PROJECT, server);
        }
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ACTOR, "release-batch-admin", "admin", "approved", null, null));
        var runs = mock(ProjectRunService.class);
        when(runs.read(PROJECT, RUN)).thenReturn(new ProjectRun(RUN, PROJECT, N1, ACTOR, "orders",
                "1".repeat(40), null, "succeeded", 0, "", null, null, 1, "", null, null));
        tx = new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        artifacts = new ArtifactService(jdbc, access, runs, new ArtifactFiles(storage.toString(), 1024 * 1024),
                CLOCK);
        var properties = new AppProperties();
        releases = new ReleaseService(jdbc, access, artifacts, CLOCK, properties);
        batches = new ReleaseBatchService(jdbc, access, artifacts, releases, CLOCK, properties);
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("""
                DELETE FROM project_release_batch_targets WHERE batch_id IN
                  (SELECT id FROM project_release_batches WHERE project_id=?)
                """, PROJECT);
        jdbc.update("DELETE FROM project_release_batches WHERE project_id=?", PROJECT);
        jdbc.update("""
                DELETE FROM release_events WHERE release_id IN
                  (SELECT id FROM project_releases WHERE project_id=?)
                """, PROJECT);
        jdbc.update("DELETE FROM release_authorizations WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM project_releases WHERE project_id=?", PROJECT);
        jdbc.update("""
                DELETE FROM artifact_digest_locks WHERE digest IN
                  (SELECT sha256 FROM project_artifacts WHERE project_id=?)
                """, PROJECT);
        jdbc.update("DELETE FROM project_artifacts WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM release_targets WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM release_holds WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM server_drains WHERE server_id IN (?,?)", N1, N2);
        jdbc.update("DELETE FROM project_nodes WHERE project_id=? AND server_id IN (?,?)", PROJECT, N1, N2);
        jdbc.update("DELETE FROM servers WHERE id IN (?,?)", N1, N2);
        jdbc.update("DELETE FROM users WHERE id=?", ACTOR);
    }

    private <T> T commit(Supplier<T> work) {
        return tx.execute(ignored -> work.get());
    }

    private String columnType(String table, String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name=? AND column_name=?
                """, String.class, table, column);
    }

    private String nullable(String table, String column) {
        return jdbc.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name=? AND column_name=?
                """, String.class, table, column);
    }

    private List<String> indexColumns(String table, String index) {
        return jdbc.queryForList("""
                SELECT column_name FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name=? AND index_name=?
                ORDER BY seq_in_index
                """, String.class, table, index);
    }

    private String indexType(String table, String index) {
        return jdbc.queryForObject("""
                SELECT DISTINCT index_type FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name=? AND index_name=?
                """, String.class, table, index);
    }

    private ArtifactService.Artifact upload(String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        return artifacts.upload(PROJECT, RUN, "static-tar", sha, new ByteArrayInputStream(bytes));
    }

    @Test
    void v112CreatesBatchTablesColumnCommentsAndIndexesOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version='112' AND success=1", Integer.class));
        for (String table : List.of("project_release_batches", "project_release_batch_targets")) {
            assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.tables
                    WHERE table_schema=DATABASE() AND table_name=?
                    """, Integer.class, table));
            String engine = jdbc.queryForObject("""
                    SELECT engine FROM information_schema.tables
                    WHERE table_schema=DATABASE() AND table_name=?
                    """, String.class, table);
            assertEquals("InnoDB", engine);
        }
        assertEquals(List.of("id", "request_id", "project_id", "environment", "service", "artifact_id",
                "migration_phase", "config_version_id", "delivery", "status", "halt_reason", "requested_by",
                "created_at", "finished_at"), jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='project_release_batches'
                ORDER BY ordinal_position
                """, String.class));
        assertEquals(List.of("batch_id", "server_id", "position", "status", "release_id", "started_at",
                "finished_at"), jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='project_release_batch_targets'
                ORDER BY ordinal_position
                """, String.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE()
                  AND table_name IN ('project_release_batches','project_release_batch_targets')
                  AND (column_comment IS NULL OR TRIM(column_comment)='')
                """, Integer.class));
        String batchComment = jdbc.queryForObject("""
                SELECT column_comment FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='project_release_batches' AND column_name='id'
                """, String.class);
        assertEquals("发布批次 UUID", batchComment);
        String targetComment = jdbc.queryForObject("""
                SELECT column_comment FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='project_release_batch_targets' AND column_name='position'
                """, String.class);
        assertEquals("批次内从 1 开始的滚动顺序", targetComment);

        assertEquals("char(36)", columnType("project_release_batches", "id"));
        assertEquals("char(36)", columnType("project_release_batches", "config_version_id"));
        assertEquals("YES", nullable("project_release_batches", "config_version_id"));
        assertEquals("varchar(255)", columnType("project_release_batches", "halt_reason"));
        assertEquals("YES", nullable("project_release_batches", "halt_reason"));
        assertEquals("datetime(6)", columnType("project_release_batches", "created_at"));
        assertEquals("NO", nullable("project_release_batches", "created_at"));
        assertEquals("int unsigned", columnType("project_release_batch_targets", "position"));
        assertEquals("varchar(16)", columnType("project_release_batch_targets", "status"));
        assertEquals("YES", nullable("project_release_batch_targets", "release_id"));

        assertEquals(List.of("id"), indexColumns("project_release_batches", "PRIMARY"));
        assertEquals("BTREE", indexType("project_release_batches", "PRIMARY"));
        assertEquals(List.of("project_id", "requested_by", "request_id"),
                indexColumns("project_release_batches", "uk_release_batch_request"));
        assertEquals("BTREE", indexType("project_release_batches", "uk_release_batch_request"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='project_release_batches'
                  AND index_name='uk_release_batch_request' AND non_unique=0
                """, Integer.class));
        assertEquals(List.of("project_id", "environment", "service", "status", "created_at"),
                indexColumns("project_release_batches", "idx_release_batch_scope"));
        assertEquals(List.of("batch_id", "server_id"),
                indexColumns("project_release_batch_targets", "PRIMARY"));
        assertEquals(List.of("batch_id", "position"),
                indexColumns("project_release_batch_targets", "uk_release_batch_position"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='project_release_batch_targets'
                  AND index_name='uk_release_batch_position' AND non_unique=0
                """, Integer.class));
        assertEquals(List.of("release_id"),
                indexColumns("project_release_batch_targets", "idx_release_batch_release"));
    }

    @Test
    void twoNodeRollingBatchAdvancesAndCompletesOnMySqlTransactions() throws Exception {
        var artifact = upload("mysql-rollout-v1");
        var created = commit(() -> batches.create(PROJECT, "test", new ReleaseBatchService.Create(
                UUID.randomUUID(), UUID.fromString(artifact.id()), "orders", List.of(N1, N2), null, null, null)));
        assertEquals("active", created.status());
        assertEquals(List.of("deploying", "pending"),
                created.targets().stream().map(ReleaseBatchService.Target::status).toList());
        String firstReleaseId = created.targets().getFirst().releaseId();
        assertNotNull(firstReleaseId);
        assertEquals(ReleaseBatchService.targetRequestId(created.id(), N1).toString(),
                jdbc.queryForObject("SELECT request_id FROM project_releases WHERE id=?", String.class,
                        firstReleaseId));

        var first = commit(() -> releases.claim(N1, PROJECT, "test", "orders", "http"));
        assertNotNull(first);
        commit(() -> {
            releases.report(N1, first.id(), new ReleaseService.Receipt(first.sha256(), "healthy",
                    "probe healthy"));
            return null;
        });
        var moved = commit(() -> batches.advance(PROJECT, "test", UUID.fromString(created.id())));
        assertEquals("active", moved.status());
        assertEquals(List.of("healthy", "deploying"),
                moved.targets().stream().map(ReleaseBatchService.Target::status).toList());
        var secondTarget = moved.targets().get(1);
        assertEquals("queued", secondTarget.releaseStatus());
        assertEquals(2L, secondTarget.releaseGeneration());
        assertEquals(ReleaseBatchService.targetRequestId(created.id(), N2).toString(),
                jdbc.queryForObject("SELECT request_id FROM project_releases WHERE id=?", String.class,
                        secondTarget.releaseId()));

        var second = commit(() -> releases.claim(N2, PROJECT, "test", "orders", "http"));
        assertNotNull(second);
        assertEquals(secondTarget.releaseId(), second.id());
        commit(() -> {
            releases.report(N2, second.id(), new ReleaseService.Receipt(second.sha256(), "healthy",
                    "probe healthy"));
            return null;
        });
        var completed = commit(() -> batches.advance(PROJECT, "test", UUID.fromString(created.id())));
        assertEquals("completed", completed.status());
        assertEquals(List.of("healthy", "healthy"),
                completed.targets().stream().map(ReleaseBatchService.Target::status).toList());
        assertNotNull(completed.finishedAt());
        assertEquals("completed", jdbc.queryForObject(
                "SELECT status FROM project_release_batches WHERE id=?", String.class, created.id()));
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND service='orders'",
                Integer.class, PROJECT));
    }

    @Test
    void failedTargetHaltsBatchAndCancelsPendingOnMySqlTransactions() throws Exception {
        var artifact = upload("mysql-rollout-bad-v1");
        var created = commit(() -> batches.create(PROJECT, "test", new ReleaseBatchService.Create(
                UUID.randomUUID(), UUID.fromString(artifact.id()), "orders", List.of(N1, N2), null, null, null)));
        var first = commit(() -> releases.claim(N1, PROJECT, "test", "orders", "http"));
        assertNotNull(first);
        commit(() -> {
            releases.report(N1, first.id(), new ReleaseService.Receipt(first.sha256(), "failed",
                    "probe failed"));
            return null;
        });
        var halted = commit(() -> batches.advance(PROJECT, "test", UUID.fromString(created.id())));
        assertEquals("halted", halted.status());
        assertEquals("target_failed:server=" + N1, halted.haltReason());
        assertEquals(List.of("failed", "cancelled"),
                halted.targets().stream().map(ReleaseBatchService.Target::status).toList());
        assertNotNull(halted.finishedAt());
        assertEquals("target_failed:server=" + N1, jdbc.queryForObject(
                "SELECT halt_reason FROM project_release_batches WHERE id=?", String.class, created.id()));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND service='orders'",
                Integer.class, PROJECT));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND server_id=?",
                Integer.class, PROJECT, N2));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_release_batch_targets
                WHERE batch_id=? AND server_id=? AND status='cancelled' AND finished_at IS NOT NULL
                """, Integer.class, created.id(), N2));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> commit(() -> batches.advance(PROJECT, "test", UUID.fromString(created.id()))))
                .getErrorCode());
    }

    static final class TargetDatabaseGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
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
