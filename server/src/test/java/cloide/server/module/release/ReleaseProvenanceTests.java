package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.GitHubApp;
import cloide.server.module.repository.MergeBuildService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** 发布溯源只读：按已落库的制品、作业与合并运行拼证据，不为历史行回填虚构合并证明。 */
class ReleaseProvenanceTests {
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final GitHubApp github = mock(GitHubApp.class);
    private JdbcTemplate jdbc;
    private ReleaseProvenanceService provenance;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V42__project_artifacts_and_releases.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V50__artifact_build_origin.sql"),
                new ClassPathResource("db/migration/V52__project_runs_sweep_index.sql"),
                new ClassPathResource("db/migration/V54__snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V64__project_runs_cancel_reason.sql"),
                new ClassPathResource("db/migration/V73__project_run_events.sql"),
                new ClassPathResource("db/migration/V74__project_run_frozen_request.sql"),
                new ClassPathResource("db/migration/V75__node_dispatch_leases.sql"),
                new ClassPathResource("db/migration/V58__merge_build_runs.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V84__release_delivery.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        var factory = new DefaultListableBeanFactory();
        var merges = new MergeBuildService(jdbc, access, mock(cloide.server.module.repository.RepositoryService.class),
                factory.getBeanProvider(cloide.server.module.job.ProjectRunService.class),
                java.time.Clock.systemUTC());
        factory.registerSingleton("mergeBuildService", merges);
        provenance = new ReleaseProvenanceService(jdbc, access, factory.getBeanProvider(MergeBuildService.class), github);
    }

    @AfterEach
    void close() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    private String insertArtifact(String runId, Long sourceNode, String sha) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_artifacts
                  (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at,source_node_id)
                VALUES (?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6),?)
                """, id, 1, runId, "orders", "a".repeat(40), "static-tar", sha, 4, 5, sourceNode);
        return id;
    }

    private String insertRelease(String artifactId, String evidence) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO release_targets (project_id,environment,service,generation) VALUES (1,'test','orders',1)
                """);
        jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,status,
                   evidence,requested_by,created_at)
                VALUES (?,?,1,'test','orders',11,1,'deploy',?,'healthy',?,5,CURRENT_TIMESTAMP(6))
                """, id, UUID.randomUUID().toString(), artifactId, evidence);
        jdbc.update("""
                INSERT INTO release_events (release_id,status,actor_type,actor_id,detail,created_at)
                VALUES (?,'healthy','node',11,?,CURRENT_TIMESTAMP(6))
                """, id, "probe healthy");
        return id;
    }

    @Test
    void missingReleaseIsNotFound() {
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> provenance.read(1, UUID.randomUUID().toString())).getErrorCode());
    }

    @Test
    void manualUploadDoesNotInventMergeEvidence() {
        String artifact = insertArtifact(UUID.randomUUID().toString(), null, "1".repeat(64));
        String release = insertRelease(artifact, "manual");
        var view = provenance.read(1, release);
        assertEquals("manual_upload_missing_node_origin", view.source());
        assertNull(view.mergeSha());
        assertNull(view.pullNumber());
        assertNull(view.sourceNodeId());
        assertEquals("probe healthy", view.probeEvidence());
        assertEquals("http", view.delivery());
        assertEquals(1, view.nodeReceipts().size());
    }

    @Test
    void mergeRunIsLinkedWhenTheProducerJobMatches() {
        String job = UUID.randomUUID().toString();
        String snapshot = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id,project_id,server_id,created_by,repository,commit_sha,snapshot_id,status,exit_code,output,request_id,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6))
                """, job, 1, 11, 7, "orders", "a".repeat(40), snapshot, "succeeded", 0, "ok", UUID.randomUUID().toString());
        String artifact = insertArtifact(job, 11L, "2".repeat(64));
        String release = insertRelease(artifact, "signed");
        jdbc.update("""
                INSERT INTO project_merge_runs
                  (id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,target_ref,
                   server_id,service,executor_id,status,delivery_id,job_id,snapshot_id,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), 1, 8, 1, 9, "a".repeat(40), 1, 1, "refs/heads/main", 11, "orders", 7,
                "succeeded", UUID.randomUUID().toString(), job, snapshot);
        String task = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_github_pulls
                  (project_id,remote_id,task_id,pr_number,head_sha,base_sha,pr_state,remote_updated,requested_by)
                VALUES (1,8,?,9,?,?,'merged','2026-12-01T10:00:00Z',7)
                """, task, "c".repeat(40), "d".repeat(40));
        var view = provenance.read(1, release);
        assertEquals(task, view.taskId());
        assertEquals("merge_build", view.source());
        assertEquals("a".repeat(40), view.mergeSha());
        assertEquals(8L, view.repositoryId());
        assertEquals(9L, view.pullNumber());
        assertEquals(job, view.producerJobId());
        assertEquals(11L, view.sourceNodeId());
        assertEquals(snapshot, view.snapshotId());
        assertEquals("succeeded", view.testStatus());
        assertEquals("signed", view.signatureEvidence());
    }

    @Test
    void commitListsItsDeploymentsAndHidesAnotherProject() {
        String commit = "a".repeat(40);
        String testArtifact = insertArtifact(UUID.randomUUID().toString(), 11L, "1".repeat(64), commit);
        String prodArtifact = insertArtifact(UUID.randomUUID().toString(), 11L, "2".repeat(64), commit);
        String otherArtifact = insertArtifact(UUID.randomUUID().toString(), 11L, "3".repeat(64), "b".repeat(40));
        String testRelease = insertRelease(testArtifact, "test", 1, null, "probe-secret-text", "2026-12-14 00:00:01");
        String prodRelease = insertRelease(prodArtifact, "prod", 1, null, "probe-secret-text", "2026-12-14 00:00:02");
        String otherRelease = insertRelease(otherArtifact, "test", 2, null, "kept", "2026-12-14 00:00:03");
        jdbc.update("UPDATE project_releases SET project_id=2 WHERE id=?", prodRelease);
        jdbc.update("UPDATE project_artifacts SET project_id=2 WHERE id=?", prodArtifact);
        var own = provenance.deployments(1, commit);
        assertEquals(List.of(testRelease), own.deployments().stream().map(ReleaseProvenanceService.Deployment::releaseId).toList());
        assertEquals("test", own.deployments().getFirst().environment());
        assertEquals("http", own.deployments().getFirst().delivery());
        assertFalse(own.deploymentsTruncated());
        assertFalse(own.toString().contains("probe-secret-text"));
        assertTrue(provenance.deployments(2, commit).deployments().stream()
                .map(ReleaseProvenanceService.Deployment::releaseId).toList().contains(prodRelease));
        assertEquals(List.of(otherRelease), provenance.deployments(1, "b".repeat(40)).deployments().stream()
                .map(ReleaseProvenanceService.Deployment::releaseId).toList());
        assertTrue(provenance.deployments(2, "b".repeat(40)).deployments().isEmpty());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> provenance.deployments(1, "short")).getErrorCode());
    }

    @Test
    void commitKeepsHttpAndConsumerDeployments() {
        String commit = "d".repeat(40);
        String artifact = insertArtifact(UUID.randomUUID().toString(), 11L, "8".repeat(64), commit);
        String http = insertRelease(artifact, "test", 1, null, "probe-secret-text", "2026-12-14 00:00:01");
        String consumer = insertRelease(artifact, "test", 2, http, "probe-secret-text", "2026-12-14 00:00:02");
        jdbc.update("UPDATE project_releases SET delivery='consumer' WHERE id=?", consumer);
        var listed = provenance.deployments(1, commit);
        assertEquals(List.of(consumer, http), listed.deployments().stream()
                .map(ReleaseProvenanceService.Deployment::releaseId).toList());
        assertEquals("consumer", listed.deployments().get(0).delivery());
        assertEquals("http", listed.deployments().get(1).delivery());
        assertEquals("consumer", provenance.read(1, consumer).delivery());
        var compared = provenance.changes(1, consumer);
        assertEquals("same_commit", compared.reason());
        assertEquals("consumer", compared.delivery());
        assertEquals("http", compared.previousDelivery());
        assertFalse(compared.toString().contains("probe-secret-text"));
        verify(github, never()).changedPaths(anyLong(), any(), any(), any(), any());
    }

    @Test
    void deploymentListStopsAtThirtyTwo() {
        String commit = "c".repeat(40);
        for (int i = 0; i < 33; i++) {
            String artifact = insertArtifact(UUID.randomUUID().toString(), 11L, String.format("%064x", i), commit);
            insertRelease(artifact, "test", i + 1, null, "later", "2026-12-14 00:00:" + String.format("%02d", i));
        }
        var page = provenance.deployments(1, commit);
        assertEquals(32, page.deployments().size());
        assertTrue(page.deploymentsTruncated());
        assertEquals(33, page.deployments().getFirst().generation());
        assertEquals(2, page.deployments().get(31).generation());
    }

    @Test
    void changesNamesPathsAgainstPreviousHealthyRelease() {
        String base = "a".repeat(40);
        String head = "b".repeat(40);
        String baseArtifact = insertArtifact(UUID.randomUUID().toString(), 11L, "4".repeat(64), base);
        String headArtifact = insertArtifact(UUID.randomUUID().toString(), 11L, "5".repeat(64), head);
        String previous = insertRelease(baseArtifact, "test", 1, null, "probe-secret-text", "2026-12-14 00:00:01");
        String release = insertRelease(headArtifact, "test", 2, previous, "probe-secret-text", "2026-12-14 00:00:02");
        bind(8, "acme", "orders");
        when(github.changedPaths(8, "acme", "orders", base, head)).thenReturn(new GitHubApp.ComparePaths(List.of(
                new GitHubApp.ChangedPath("Order.java", null, "modified"),
                new GitHubApp.ChangedPath("../secret", null, "modified"),
                new GitHubApp.ChangedPath("Pay.java", "../old", "renamed")), false, false));
        var view = provenance.changes(1, release);
        assertEquals(base, view.baseCommitSha());
        assertEquals(head, view.headCommitSha());
        assertEquals(previous, view.previousReleaseId());
        assertEquals("http", view.delivery());
        assertEquals("http", view.previousDelivery());
        assertNull(view.reason());
        assertTrue(view.pathsTruncated());
        assertEquals(List.of(
                new ReleaseProvenanceService.ReleasePath("Order.java", null, "modified"),
                new ReleaseProvenanceService.ReleasePath("Pay.java", null, "renamed")), view.paths());
        assertFalse(view.toString().contains("probe-secret-text"));
        assertFalse(view.toString().contains("secret-patch"));
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> provenance.changes(2, release)).getErrorCode());
        when(github.changedPaths(8, "acme", "orders", base, head)).thenReturn(new GitHubApp.ComparePaths(List.of(
                new GitHubApp.ChangedPath("Order.java", null, "modified")), true, true));
        var huge = provenance.changes(1, release);
        assertEquals("diff_too_large", huge.reason());
        assertTrue(huge.pathsTruncated());
        assertEquals("Order.java", huge.paths().getFirst().path());
    }

    @Test
    void changesDoesNotCallGitHubWithoutAUniqueActiveBinding() {
        String artifact = insertArtifact(UUID.randomUUID().toString(), null, "6".repeat(64), "a".repeat(40));
        String first = insertRelease(artifact, "test", 1, null, "none", "2026-12-14 00:00:01");
        var missing = provenance.changes(1, first);
        assertEquals("no_previous_healthy", missing.reason());
        assertNull(missing.baseCommitSha());
        assertEquals("http", missing.delivery());
        assertNull(missing.previousDelivery());
        String same = insertRelease(artifact, "prod", 1, first, "none", "2026-12-14 00:00:02");
        assertEquals("same_commit", provenance.changes(1, same).reason());
        String movedArtifact = insertArtifact(UUID.randomUUID().toString(), null, "7".repeat(64), "b".repeat(40));
        String moved = insertRelease(movedArtifact, "staging", 1, first, "none", "2026-12-14 00:00:03");
        assertEquals("binding_inactive", provenance.changes(1, moved).reason());
        assertEquals("b".repeat(40), provenance.changes(1, moved).headCommitSha());
        bind(8, "acme", "orders");
        bind(9, "other", "orders");
        assertEquals("ambiguous_repository", provenance.changes(1, moved).reason());
        verify(github, never()).changedPaths(anyLong(), any(), any(), any(), any());
    }

    private void bind(long remoteId, String owner, String repo) {
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id,remote_id,owner_name,repo_name,default_branch,installation_id,generation,active,linked_by)
                VALUES (1,?,?,?,'main',17,1,1,5)
                """, remoteId, owner, repo);
    }

    private String insertArtifact(String runId, Long sourceNode, String sha, String commit) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_artifacts
                  (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at,source_node_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, id, 1, runId, "orders", commit, "static-tar", sha, 4, 5, "2026-12-14 00:00:00", sourceNode);
        return id;
    }

    private String insertRelease(String artifactId, String env, long generation, String previous, String evidence,
            String createdAt) {
        jdbc.update("""
                INSERT INTO release_targets (project_id,environment,service,generation) VALUES (1,?,?,?)
                ON DUPLICATE KEY UPDATE generation=generation
                """, env, "orders", generation);
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,
                   previous_healthy_id,status,evidence,requested_by,created_at)
                VALUES (?,?,1,?,?,11,?,'deploy',?,?,'healthy',?,5,?)
                """, id, UUID.randomUUID().toString(), env, "orders", generation, artifactId, previous, evidence, createdAt);
        return id;
    }
}
