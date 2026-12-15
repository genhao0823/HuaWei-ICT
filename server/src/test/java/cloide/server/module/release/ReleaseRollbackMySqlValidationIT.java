package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.config.AppProperties;
import cloide.server.module.job.ProjectRun;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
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

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = ReleaseRollbackMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ReleaseRollbackMySqlValidationIT {
    private static final long PROJECT = 910040001L;
    private static final long ACTOR = 910040002L;
    private static final long SERVER = 910040003L;
    private static final String RUN = UUID.randomUUID().toString();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T13:00:00Z"), ZoneOffset.UTC);

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate tx;
    private ArtifactService artifacts;
    private ReleaseService releases;
    private ProjectAccess access;
    private Path storage;

    @BeforeEach
    void seed() throws Exception {
        cleanup();
        jdbc.update("INSERT INTO users(id,username,password_hash,role,review_status) VALUES (?,?,?,'admin','approved')",
                ACTOR, "release-it-" + ACTOR, "{noop}hash");
        jdbc.update("""
                INSERT INTO servers(id,name,host,ssh_host,ssh_user,ssh_auth_type,deleted)
                VALUES (?, 'release-it', '127.0.0.1', '127.0.0.1', 'cloide', 'password', 0)
                """, SERVER);
        jdbc.update("INSERT INTO project_nodes(project_id,server_id,environment) VALUES (?,?, 'test')",
                PROJECT, SERVER);
        storage = Files.createTempDirectory("cloide-release-it-");
        access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ACTOR, "release-admin", "admin", "approved", null, null));
        ProjectRunService runs = mock(ProjectRunService.class);
        when(runs.read(PROJECT, RUN)).thenReturn(new ProjectRun(RUN, PROJECT, SERVER, ACTOR, "orders",
                "1".repeat(40), null, "succeeded", 0, "", null, null, 1, "", null, null));
        tx = new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        artifacts = new ArtifactService(jdbc, access, runs, new ArtifactFiles(storage.toString(), 1024 * 1024), CLOCK);
        releases = new ReleaseService(jdbc, access, artifacts, CLOCK, new AppProperties());
    }

    @AfterEach
    void close() throws Exception {
        cleanup();
        if (storage != null) {
            try (var paths = Files.walk(storage)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("""
                DELETE FROM artifact_digest_locks WHERE digest IN
                  (SELECT sha256 FROM project_artifacts WHERE project_id = ?)
                """, PROJECT);
        jdbc.update("""
                DELETE FROM release_events WHERE release_id IN
                  (SELECT id FROM project_releases WHERE project_id = ?)
                """, PROJECT);
        jdbc.update("DELETE FROM project_releases WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_artifacts WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM release_targets WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_nodes WHERE project_id = ? AND server_id = ?", PROJECT, SERVER);
        jdbc.update("DELETE FROM servers WHERE id = ?", SERVER);
        jdbc.update("DELETE FROM users WHERE id = ?", ACTOR);
    }

    private <T> T commit(Supplier<T> work) {
        return tx.execute(ignored -> work.get());
    }

    private ArtifactService.Artifact upload(String kind, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        return artifacts.upload(PROJECT, RUN, kind, sha, new ByteArrayInputStream(bytes));
    }

    private ReleaseService.Deploy deploy(ArtifactService.Artifact artifact, String service, String delivery) {
        return new ReleaseService.Deploy(UUID.randomUUID(), UUID.fromString(artifact.id()), SERVER,
                service, "none", null, delivery);
    }

    private void receipt(ReleaseService.Release release, String status) {
        commit(() -> {
            releases.report(SERVER, release.id(), new ReleaseService.Receipt(release.sha256(), status,
                    "probe " + status));
            return null;
        });
    }

    @Test
    void healthyBadAndExplicitRollbackKeepArtifactLinksAndConsumerIsolationOnMySql() throws Exception {
        var good = upload("static-tar", "good-v1");
        var upgrade = upload("static-tar", "upgrade-v2");
        var bad = upload("static-tar", "bad-v3");
        var web = commit(() -> releases.deploy(PROJECT, "test", deploy(good, "orders", "http")));
        assertEquals("queued", web.status());
        assertEquals(web.id(), commit(() -> releases.claim(SERVER, PROJECT, "test", "orders", "http")).id());
        assertEquals("good-v1", bytes(releases.downloadForNode(SERVER, web.id())));
        receipt(web, "healthy");
        assertEquals(good.sha256(), web.sha256());

        var second = commit(() -> releases.deploy(PROJECT, "test", deploy(upgrade, "orders", "http")));
        commit(() -> releases.claim(SERVER, PROJECT, "test", "orders", "http"));
        assertEquals("upgrade-v2", bytes(releases.downloadForNode(SERVER, second.id())));
        receipt(second, "healthy");
        assertEquals(upgrade.sha256(), second.sha256());

        var rollback = commit(() -> releases.rollback(PROJECT, "test", second.id(),
                new ReleaseService.Retry(UUID.randomUUID())));
        assertEquals("rollback", rollback.action());
        assertEquals(second.id(), rollback.rollbackOf());
        assertEquals(good.sha256(), rollback.sha256());
        assertEquals(3, rollback.generation());
        commit(() -> releases.claim(SERVER, PROJECT, "test", "orders", "http"));
        assertEquals("good-v1", bytes(releases.downloadForNode(SERVER, rollback.id())));
        receipt(rollback, "healthy");
        assertEquals(good.sha256(), rollback.sha256());
        var versions = releases.nodeVersions(PROJECT, "test", "orders").nodes().getFirst();
        assertEquals(rollback.id(), versions.activeReleaseId());
        assertEquals("rollback", versions.activeAction());

        var failed = commit(() -> releases.deploy(PROJECT, "test", deploy(bad, "orders", "http")));
        commit(() -> releases.claim(SERVER, PROJECT, "test", "orders", "http"));
        receipt(failed, "failed");
        assertEquals(rollback.id(), releases.nodeVersions(PROJECT, "test", "orders").nodes().getFirst()
                .activeReleaseId());
        assertThrows(BusinessException.class, () -> commit(() -> releases.rollback(PROJECT, "test", failed.id(),
                new ReleaseService.Retry(UUID.randomUUID()))));
        assertEquals(List.of("queued", "applying", "failed"),
                releases.events(PROJECT, "test", failed.id()).stream().map(ReleaseService.Event::status).toList());

        var jarGood = upload("java-jar", "jar-v1");
        var jarBad = upload("java-jar", "jar-v2");
        var consumer = commit(() -> releases.deploy(PROJECT, "test", deploy(jarGood, "worker", "consumer")));
        commit(() -> releases.claim(SERVER, PROJECT, "test", "worker", "consumer"));
        receipt(consumer, "healthy");
        var consumerBad = commit(() -> releases.deploy(PROJECT, "test", deploy(jarBad, "worker", "consumer")));
        commit(() -> releases.claim(SERVER, PROJECT, "test", "worker", "consumer"));
        receipt(consumerBad, "failed");
        var worker = releases.nodeVersions(PROJECT, "test", "worker").nodes().getFirst();
        assertEquals(consumer.id(), worker.consumerReleaseId());
        assertEquals(rollback.id(), releases.nodeVersions(PROJECT, "test", "orders").nodes().getFirst()
                .activeReleaseId());
        assertEquals(List.of("queued", "applying", "failed"),
                releases.events(PROJECT, "test", consumerBad.id()).stream().map(ReleaseService.Event::status).toList());
    }

    private String bytes(ArtifactService.Artifact artifact) throws Exception {
        try (var stream = artifacts.download(PROJECT, artifact.id()).getBody().getInputStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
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
