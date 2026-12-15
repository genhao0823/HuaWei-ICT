package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.job.ProjectRun;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ArtifactMergeGateTests {
    private static final long PROJECT = 1L;
    private static final long OTHER = 2L;
    private static final String BASE = "c".repeat(40);
    private static final String HEAD = "d".repeat(40);
    private static final String MERGE = "a".repeat(40);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final ProjectRunService runs = mock(ProjectRunService.class);
    private JdbcTemplate jdbc;
    private ArtifactService artifacts;
    @TempDir Path storage;

    @BeforeEach
    void open() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V42__project_artifacts_and_releases.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V48__node_job_capabilities.sql"),
                new ClassPathResource("db/migration/V50__artifact_build_origin.sql"),
                new ClassPathResource("db/migration/V58__merge_build_runs.sql"),
                new ClassPathResource("db/migration/V68__artifact_source_architecture.sql"),
                new ClassPathResource("db/migration/V85__artifact_source_toolchains.sql"),
                new ClassPathResource("db/migration/V103__artifact_digest_locks.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        jdbc.execute("""
                CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT, agent_token_revoked_at TIMESTAMP NULL);
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE project_nodes(project_id BIGINT, server_id BIGINT, environment VARCHAR(20));
                CREATE TABLE project_members(user_id BIGINT, project_id BIGINT, member_role VARCHAR(20));
                """);
        jdbc.update("INSERT INTO servers VALUES (11,0,NULL)");
        jdbc.update("INSERT INTO users VALUES (5,'admin','approved')");
        jdbc.update("INSERT INTO project_nodes VALUES (1,11,'test')");
        when(access.principal()).thenReturn(new AuthenticatedUser(5L, "operator", "admin", "approved", null, null));
        when(access.canRun(5L, PROJECT, 11L)).thenReturn(true);
        artifacts = new ArtifactService(jdbc, access, runs, new ArtifactFiles(storage.toString(), 1024),
                Clock.fixed(Instant.parse("2026-12-14T15:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void confirmedMergeRejectsBaselineAndHeadButAcceptsTheMergeCommit() throws Exception {
        insertPull(PROJECT, BASE, HEAD);
        String official = insertMerge(MERGE, null, "succeeded", null);
        var baseline = assertThrows(BusinessException.class, () -> upload(BASE, UUID.randomUUID().toString()));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, baseline.getErrorCode());
        assertEquals(new ArtifactService.MergeGate(BASE, MERGE, 9, "baseline_superseded"), baseline.getData());
        var head = assertThrows(BusinessException.class, () -> upload(HEAD, UUID.randomUUID().toString()));
        assertEquals(new ArtifactService.MergeGate(HEAD, MERGE, 9, "head_superseded"), head.getData());
        assertNothingStored();

        var shipped = upload(MERGE, official);
        assertEquals(MERGE, shipped.commitSha());
        var again = upload(MERGE, UUID.randomUUID().toString());
        assertEquals(MERGE, again.commitSha());
    }

    @Test
    void unconfirmedOrCancelledMergeStillLetsTheBaselineShip() throws Exception {
        insertPull(PROJECT, BASE, HEAD);
        insertMerge(null, null, "awaiting_confirmation", "merge_sha_unconfirmed");
        assertEquals(BASE, upload(BASE, UUID.randomUUID().toString()).commitSha());
        jdbc.update("DELETE FROM project_merge_runs");
        jdbc.update("DELETE FROM project_artifacts");
        insertMerge(MERGE, null, "cancelled", null);
        assertEquals(BASE, upload(BASE, UUID.randomUUID().toString()).commitSha());
    }

    @Test
    void ambiguousMergeLetsOnlyTheDispatchedJobRegister() throws Exception {
        insertPull(PROJECT, BASE, HEAD);
        String official = insertMerge(MERGE, null, "paused", "ambiguous_merge_sha");
        jdbc.update("UPDATE project_merge_runs SET job_id=? WHERE id=?", official, official);
        assertEquals(MERGE, upload(MERGE, official).commitSha());
        var second = assertThrows(BusinessException.class, () -> upload(MERGE, UUID.randomUUID().toString()));
        assertEquals(new ArtifactService.MergeGate(MERGE, MERGE, 9, "ambiguous_merge_sha"), second.getData());
        var baseline = assertThrows(BusinessException.class, () -> upload(BASE, UUID.randomUUID().toString()));
        assertEquals("ambiguous_merge_sha", ((ArtifactService.MergeGate) baseline.getData()).reason());
    }

    @Test
    void anotherProjectsPullDoesNotBlockAndFailedRunCarriesNoMergeData() {
        insertPull(OTHER, BASE, HEAD);
        insertMerge(MERGE, OTHER, "succeeded", null);
        assertEquals(BASE, upload(BASE, UUID.randomUUID().toString()).commitSha());
        jdbc.update("DELETE FROM project_merge_runs");
        jdbc.update("DELETE FROM project_github_pulls");
        insertPull(PROJECT, BASE, HEAD);
        insertMerge(MERGE, PROJECT, "succeeded", null);
        when(runs.read(PROJECT, "failed-run")).thenReturn(run("failed-run", BASE, "failed"));
        var failed = assertThrows(BusinessException.class,
                () -> artifacts.upload(PROJECT, "failed-run", "static-tar", digest("x"), new ByteArrayInputStream(new byte[]{'x'})));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, failed.getErrorCode());
        assertNull(failed.getData());
    }

    @Test
    void nodeUploadOfSupersededBaselineStoresNothing() throws Exception {
        insertPull(PROJECT, BASE, HEAD);
        insertMerge(MERGE, null, "succeeded", null);
        String job = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id, request_id, project_id, created_by, server_id, repository, commit_sha, status, created_at)
                VALUES (?,?,1,5,11,'orders',?,'succeeded',CURRENT_TIMESTAMP(6))
                """, job, UUID.randomUUID().toString(), BASE);
        byte[] body = "jar".getBytes(StandardCharsets.UTF_8);
        var rejected = assertThrows(BusinessException.class, () -> artifacts.uploadFromNode(11, job, PROJECT, BASE,
                "java-jar", digest(body), new ByteArrayInputStream(body)));
        assertEquals(new ArtifactService.MergeGate(BASE, MERGE, 9, "baseline_superseded"), rejected.getData());
        assertEquals(0, artifacts.list(PROJECT).size());
        try (var files = Files.list(storage)) {
            assertTrue(files.findAny().isEmpty());
        }
    }

    @Test
    void nodeUploadKeepsTheArchitectureReportedAtRegistration() throws Exception {
        jdbc.update("INSERT INTO node_job_capabilities(server_id,details_json) VALUES (?, ? FORMAT JSON)",
                11, "{\"os\":\"linux\",\"arch\":\"amd64\",\"cpus\":2}");
        String job = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id, request_id, project_id, created_by, server_id, repository, commit_sha, status, created_at)
                VALUES (?,?,1,5,11,'orders',?,'succeeded',CURRENT_TIMESTAMP(6))
                """, job, UUID.randomUUID().toString(), MERGE);
        byte[] body = "jar".getBytes(StandardCharsets.UTF_8);
        var stored = artifacts.uploadFromNode(11, job, PROJECT, MERGE, "java-jar", digest(body),
                new ByteArrayInputStream(body));
        assertEquals("amd64", stored.sourceArch());
        assertNull(stored.sourceToolchains());
        jdbc.update("UPDATE node_job_capabilities SET details_json=? FORMAT JSON WHERE server_id=11",
                "{\"os\":\"linux\",\"arch\":\"arm64\",\"cpus\":2}");
        assertEquals("amd64", artifacts.list(PROJECT).getFirst().sourceArch());
    }

    @Test
    void nodeUploadKeepsTheToolchainsReportedAtRegistration() throws Exception {
        jdbc.update("INSERT INTO node_job_capabilities(server_id,details_json) VALUES (?, ? FORMAT JSON)",
                11, "{\"os\":\"linux\",\"arch\":\"amd64\",\"cpus\":2,\"toolchains\":[\"jdk21\",\"maven39\"]}");
        byte[] body = "jar-tools".getBytes(StandardCharsets.UTF_8);
        String job = UUID.randomUUID().toString();
        var stored = uploadFromNode(body, MERGE, job);
        assertEquals("[\"jdk21\",\"maven39\"]", stored.sourceToolchains());
        assertTrue(new ObjectMapper().registerModule(new JavaTimeModule()).writeValueAsString(stored)
                .contains("\"sourceToolchains\":[\"jdk21\",\"maven39\"]"));
        jdbc.update("UPDATE node_job_capabilities SET details_json=? FORMAT JSON WHERE server_id=11",
                "{\"os\":\"linux\",\"arch\":\"amd64\",\"cpus\":2,\"toolchains\":[\"go\"]}");
        var again = uploadFromNode(body, MERGE, job);
        assertEquals(stored.id(), again.id());
        assertEquals("[\"jdk21\",\"maven39\"]", again.sourceToolchains());

        jdbc.update("UPDATE node_job_capabilities SET details_json=? FORMAT JSON WHERE server_id=11",
                "{\"os\":\"linux\",\"arch\":\"amd64\",\"cpus\":2,\"toolchains\":[]}");
        byte[] empty = "jar-empty".getBytes(StandardCharsets.UTF_8);
        String emptyJob = UUID.randomUUID().toString();
        var none = uploadFromNode(empty, "b".repeat(40), emptyJob);
        assertEquals("[]", none.sourceToolchains());
        jdbc.update("UPDATE node_job_capabilities SET details_json=? FORMAT JSON WHERE server_id=11",
                "{\"os\":\"linux\",\"arch\":\"amd64\",\"cpus\":2,\"toolchains\":[\"jdk21\"]}");
        assertEquals("[]", uploadFromNode(empty, "b".repeat(40), emptyJob).sourceToolchains());

        jdbc.update("UPDATE node_job_capabilities SET details_json=? FORMAT JSON WHERE server_id=11",
                "{\"os\":\"linux\",\"arch\":\"amd64\",\"cpus\":2,\"toolchains\":[\"jdk21\",\"bad label\"]}");
        var rejected = uploadFromNode("jar-bad".getBytes(StandardCharsets.UTF_8), "e".repeat(40),
                UUID.randomUUID().toString());
        assertNull(rejected.sourceToolchains());
        assertEquals("amd64", rejected.sourceArch());
    }

    private ArtifactService.Artifact uploadFromNode(byte[] body, String commit, String job) throws Exception {
        Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM project_runs WHERE job_id=?", Integer.class, job);
        if (existing == null || existing == 0) {
            jdbc.update("""
                    INSERT INTO project_runs
                      (job_id, request_id, project_id, created_by, server_id, repository, commit_sha, status, created_at)
                    VALUES (?,?,1,5,11,'orders',?,'succeeded',CURRENT_TIMESTAMP(6))
                    """, job, UUID.randomUUID().toString(), commit);
        }
        return artifacts.uploadFromNode(11, job, PROJECT, commit, "java-jar", digest(body),
                new ByteArrayInputStream(body));
    }

    private ArtifactService.Artifact upload(String commit, String job) {
        when(runs.read(PROJECT, job)).thenReturn(run(job, commit, "succeeded"));
        byte[] body = commit.substring(0, 8).getBytes(StandardCharsets.UTF_8);
        try {
            return artifacts.upload(PROJECT, job, "static-tar", digest(body), new ByteArrayInputStream(body));
        } catch (BusinessException conflict) {
            throw conflict;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static ProjectRun run(String job, String commit, String status) {
        return new ProjectRun(job, PROJECT, 11, 5, "orders", commit, null, status,
                "succeeded".equals(status) ? 0 : 1, "", null, null, 1, "", null, null);
    }

    private void insertPull(long project, String base, String head) {
        jdbc.update("""
                INSERT INTO project_github_pulls
                  (project_id, remote_id, task_id, pr_number, head_sha, base_sha, pr_state, remote_updated, requested_by)
                VALUES (?,88,?,9,?,?,'merged','2026-12-14T15:00:00Z',5)
                """, project, UUID.randomUUID().toString(), head, base);
    }

    private String insertMerge(String mergeSha, Long project, String status, String error) {
        String id = UUID.randomUUID().toString();
        long owner = project == null ? PROJECT : project;
        jdbc.update("""
                INSERT INTO project_merge_runs
                  (id, project_id, remote_id, binding_generation, pull_number, merge_sha, policy_id, policy_version,
                   target_ref, server_id, service, executor_id, status, delivery_id, last_error, created_at, updated_at)
                VALUES (?, ?, 88, 1, 9, ?, 1, 1, 'refs/heads/main', 11, 'orders', 5, ?, ?, ?,
                  CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, id, owner, mergeSha, status, UUID.randomUUID().toString(), error);
        return id;
    }

    private void assertNothingStored() throws Exception {
        assertEquals(0, artifacts.list(PROJECT).size());
        try (var files = Files.list(storage)) {
            assertTrue(files.findAny().isEmpty());
        }
    }

    private static String digest(String text) {
        return digest(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
