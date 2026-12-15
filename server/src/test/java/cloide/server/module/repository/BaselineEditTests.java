package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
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

class BaselineEditTests {
    private static final long PROJECT = 50L;
    private static final String COMMIT = "a".repeat(40);
    private static final String SNAPSHOT = "11111111-1111-1111-1111-111111111111";
    private static final String OTHER = "22222222-2222-2222-2222-222222222222";
    private static final String MINE = "00000000-0000-0000-0000-000000000004";
    private static final String THEIRS = "00000000-0000-0000-0000-000000000002";
    private static final String TASK = "33333333-3333-3333-3333-333333333333";
    private JdbcTemplate jdbc;
    private BaselineEditService edits;

    @BeforeEach
    void open() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT);
                """);
        jdbc.update("INSERT INTO servers VALUES (13,0)");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V38__project_members_environments_and_nodes.sql"),
                new ClassPathResource("db/migration/V41__browser_workspaces.sql"),
                new ClassPathResource("db/migration/V46__workspace_runtime.sql"),
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V43__project_coding_tasks.sql"),
                new ClassPathResource("db/migration/V94__coding_approval_expiry.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V54__snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V55__coding_snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V56__workspace_snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V65__workspace_tracked_diff.sql"),
                new ClassPathResource("db/migration/V67__workspace_untracked_sizes.sql"),
                new ClassPathResource("db/migration/V107__cluster_instances.sql"),
                new ClassPathResource("db/migration/V108__cluster_instance_evictions.sql"),
                new ClassPathResource("db/migration/V114__workspace_cluster_routing.sql")).execute(db);
        jdbc.update("INSERT INTO users VALUES (1,'admin','approved'),(2,'user','approved'),(3,'user','approved'),(4,'user','approved')");
        jdbc.update("INSERT INTO projects(id,name) VALUES (50,'orders')");
        jdbc.update("INSERT INTO project_members VALUES (50,2,'developer'),(50,3,'owner'),(50,4,'developer')");
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, generation, active, linked_by)
                VALUES (50,88,'acme','orders','main',17,1,1,5)
                """);
        insertSnapshot(SNAPSHOT);
        insertSnapshot(OTHER);
        insertWorkspace(MINE, 4, SNAPSHOT, "diff --git a/Order.java b/Order.java\n+human", 0);
        insertWorkspace(THEIRS, 2, SNAPSHOT, "diff --git a/Order.java b/Order.java\n+other", 0);
        insertWorkspace("00000000-0000-0000-0000-000000000099", 4, OTHER, "other snapshot", 0);
        insertWorkspace("00000000-0000-0000-0000-000000000098", 3, SNAPSHOT, "inactive", 0);
        jdbc.update("UPDATE workspaces SET active=FALSE WHERE id=?", "00000000-0000-0000-0000-000000000098");
        jdbc.update("""
                INSERT INTO project_coding_tasks
                  (task_id,project_id,server_id,created_by,request_id,repository,base_sha,prompt,permission_mode,plan_only,status,last_seq,snapshot_id)
                VALUES (?,?,13,2,?,'orders',?,'改订单','build',FALSE,'running',3,?)
                """, TASK, PROJECT, UUID.randomUUID().toString(), COMMIT, SNAPSHOT);
        jdbc.update("INSERT INTO project_coding_events(task_id,seq,event_json) VALUES (?,?,?)",
                TASK, 2, "{\"type\":\"change\",\"path\":\"Order.java\",\"beforeHash\":\"ab\",\"afterHash\":\"cd\",\"content\":\"ai line\"}");
        jdbc.update("INSERT INTO project_coding_events(task_id,seq,event_json) VALUES (?,?,?)",
                TASK, 3, "{\"type\":\"patch\",\"text\":\"do not inline\"}");
        var access = new ProjectAccess(jdbc);
        var identities = new SourceIdentityService(jdbc, access, null, null, new ObjectMapper(), null, Clock.systemUTC());
        edits = new BaselineEditService(jdbc, access, identities, new ObjectMapper());
    }

    @AfterEach
    void close() {
        SecurityContextHolder.clearContext();
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void sameSnapshotKeepsHumanDiffAndCodingChangeApart() {
        insertRun("55555555-5555-5555-5555-555555555555", SNAPSHOT, COMMIT, "succeeded", 0);
        insertRun("66666666-6666-6666-6666-666666666666", SNAPSHOT, "c".repeat(40), "failed", 1);
        insertRun("77777777-7777-7777-7777-777777777777", OTHER, COMMIT, "succeeded", 0);
        login(4);
        var mine = edits.read(PROJECT, SNAPSHOT);
        assertEquals(COMMIT, mine.recordedCommitSha());
        assertEquals(1, mine.workspaces().size());
        assertEquals(MINE, mine.workspaces().getFirst().workspaceId());
        assertEquals("diff --git a/Order.java b/Order.java\n+human", mine.workspaces().getFirst().trackedDiff());
        assertEquals(false, mine.workspaces().getFirst().diffTruncated());
        assertEquals(1, mine.codingTasks().size());
        var task = mine.codingTasks().getFirst();
        assertEquals(TASK, task.taskId());
        assertTrue(task.patchRecorded());
        assertEquals(1, task.changes().size());
        assertEquals("change", task.changes().getFirst().type());
        assertEquals("Order.java", task.changes().getFirst().path());
        assertEquals("ai line", task.changes().getFirst().content());
        assertFalse(task.changes().stream().anyMatch(change -> "do not inline".equals(change.content())));
        assertEquals(List.of(new BaselineEditService.SharedPath("Order.java", MINE, 4, TASK, 2, "tracked")), mine.sharedPaths());
        assertFalse(mine.sharedPathsPartial());
        assertEquals(List.of("55555555-5555-5555-5555-555555555555", "66666666-6666-6666-6666-666666666666"),
                mine.testRuns().stream().map(BaselineEditService.TestCheckout::jobId).toList());
        assertEquals(COMMIT, mine.testRuns().getFirst().commitSha());
        assertEquals(0, mine.testRuns().getFirst().exitCode());
        assertEquals("failed", mine.testRuns().get(1).status());
        assertEquals("c".repeat(40), mine.testRuns().get(1).commitSha());
        assertEquals(1, mine.testRuns().get(1).exitCode());
        assertEquals(COMMIT, jdbc.queryForObject("SELECT commit_sha FROM source_snapshots WHERE snapshot_id=?", String.class, SNAPSHOT));

        login(3);
        var both = edits.read(PROJECT, SNAPSHOT);
        assertEquals(List.of(THEIRS, MINE), both.workspaces().stream().map(BaselineEditService.WorkspaceEdit::workspaceId).toList());
        assertEquals("diff --git a/Order.java b/Order.java\n+other", both.workspaces().getFirst().trackedDiff());
        assertEquals(List.of(
                new BaselineEditService.SharedPath("Order.java", THEIRS, 2, TASK, 2, "tracked"),
                new BaselineEditService.SharedPath("Order.java", MINE, 4, TASK, 2, "tracked")), both.sharedPaths());

        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> edits.read(PROJECT, OTHER.replace('2', '9'))).getErrorCode());
    }

    @Test
    void longListsReportTruncationWithoutDroppingTheFlag() {
        login(3);
        for (int i = 0; i < 40; i++) {
            insertWorkspace(String.format("10000000-0000-0000-0000-%012d", i), 3, SNAPSHOT, "extra", 0);
        }
        var wide = edits.read(PROJECT, SNAPSHOT);
        assertEquals(32, wide.workspaces().size());
        assertTrue(wide.workspacesTruncated());
        for (int i = 0; i < 40; i++) {
            jdbc.update("""
                    INSERT INTO project_coding_tasks
                      (task_id,project_id,server_id,created_by,request_id,repository,base_sha,prompt,permission_mode,plan_only,status,last_seq,snapshot_id)
                    VALUES (?,?,13,2,?,'orders',?,'改订单','build',FALSE,'running',0,?)
                    """, String.format("44444444-4444-4444-4444-%012d", i), PROJECT, UUID.randomUUID().toString(), COMMIT, SNAPSHOT);
        }
        var many = edits.read(PROJECT, SNAPSHOT);
        assertEquals(32, many.codingTasks().size());
        assertTrue(many.codingTasksTruncated());
        for (int i = 0; i < 40; i++) {
            insertRun(String.format("88888888-8888-8888-8888-%012d", i), SNAPSHOT, COMMIT, "succeeded", 0);
        }
        var tested = edits.read(PROJECT, SNAPSHOT);
        assertEquals(32, tested.testRuns().size());
        assertTrue(tested.testRunsTruncated());

        for (int i = 0; i < 70; i++) {
            jdbc.update("INSERT INTO project_coding_events(task_id,seq,event_json) VALUES (?,?,?)",
                    TASK, 10 + i, "{\"type\":\"change\",\"path\":\"More.java\",\"beforeHash\":\"ab\",\"afterHash\":\"cd\",\"content\":\"n\"}");
        }
        var deep = edits.read(PROJECT, SNAPSHOT);
        assertEquals(64, deep.codingTasks().getFirst().changes().size());
        assertTrue(deep.codingTasks().getFirst().changesTruncated());
        assertTrue(deep.codingTasks().getFirst().patchRecorded());
    }

    @Test
    void uncollectedDiffStaysNull() {
        login(4);
        jdbc.update("UPDATE workspaces SET working_tree_diff=NULL, working_tree_diff_truncated=NULL, working_tree_clean=NULL WHERE id=?", MINE);
        var row = edits.read(PROJECT, SNAPSHOT).workspaces().getFirst();
        assertNull(row.trackedDiff());
        assertNull(row.diffTruncated());
        assertNull(row.clean());
        assertTrue(edits.read(PROJECT, SNAPSHOT).sharedPaths().isEmpty());
    }

    @Test
    void sharedPathNamesBothSidesWithoutCopyingEitherBody() {
        assertEquals(List.of("foo bar.java", "old.java", "new.java", "gone.java"),
                BaselineEditService.trackedPaths("""
                        diff --git "a/foo bar.java" "b/foo bar.java"
                        diff --git a/old.java b/new.java
                        diff --git a/gone.java /dev/null
                        """));
        login(4);
        jdbc.update("UPDATE workspaces SET working_tree_untracked=1, working_tree_untracked_files=? WHERE id=?",
                "[{\"path\":\"Pay.java\",\"bytes\":4}]", MINE);
        jdbc.update("INSERT INTO project_coding_events(task_id,seq,event_json) VALUES (?,?,?)",
                TASK, 4, "{\"type\":\"change\",\"path\":\"Pay.java\",\"beforeHash\":\"ab\",\"afterHash\":\"cd\",\"content\":\"secret body\"}");
        var named = edits.read(PROJECT, SNAPSHOT);
        assertEquals(List.of(
                new BaselineEditService.SharedPath("Order.java", MINE, 4, TASK, 2, "tracked"),
                new BaselineEditService.SharedPath("Pay.java", MINE, 4, TASK, 2, "untracked")), named.sharedPaths());
        assertFalse(named.sharedPaths().toString().contains("secret body"));
        assertFalse(named.sharedPaths().toString().contains("+human"));
        assertEquals("diff --git a/Order.java b/Order.java\n+human", named.workspaces().getFirst().trackedDiff());
        assertEquals("secret body", named.codingTasks().getFirst().changes().get(1).content());

        jdbc.update("UPDATE workspaces SET working_tree_diff_truncated=1 WHERE id=?", MINE);
        assertTrue(edits.read(PROJECT, SNAPSHOT).sharedPathsPartial());

        var diff = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            String path = String.format("f%02d.java", i);
            diff.append("diff --git a/").append(path).append(" b/").append(path).append('\n');
            jdbc.update("INSERT INTO project_coding_events(task_id,seq,event_json) VALUES (?,?,?)",
                    TASK, 20 + i, "{\"type\":\"change\",\"path\":\"" + path + "\",\"content\":\"n\"}");
        }
        jdbc.update("UPDATE workspaces SET working_tree_diff=?, working_tree_diff_truncated=0, working_tree_untracked=0, working_tree_untracked_files=NULL WHERE id=?",
                diff.toString(), MINE);
        var page = edits.read(PROJECT, SNAPSHOT);
        assertEquals(32, page.sharedPaths().size());
        assertTrue(page.sharedPathsPartial());
        assertEquals("f00.java", page.sharedPaths().getFirst().path());
        assertEquals("f31.java", page.sharedPaths().get(31).path());
    }

    private void insertSnapshot(String id) {
        jdbc.update("""
                INSERT INTO source_snapshots
                  (snapshot_id, project_id, remote_id, ref, commit_sha, tree_sha, binding_generation, policy_version, resolved_at, created_by)
                VALUES (?,?,88,'refs/heads/main',?,?,1,1,CURRENT_TIMESTAMP(6),5)
                """, id, PROJECT, COMMIT, "b".repeat(40));
    }

    private void insertRun(String jobId, String snapshot, String commit, String status, int exitCode) {
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id, request_id, project_id, created_by, server_id, repository, commit_sha, snapshot_id, status, exit_code, created_at)
                VALUES (?,?,?,4,13,'orders',?,?,?,?,CURRENT_TIMESTAMP(6))
                """, jobId, UUID.randomUUID().toString(), PROJECT, commit, snapshot, status, exitCode);
    }

    private void insertWorkspace(String id, long owner, String snapshot, String diff, int truncated) {
        jdbc.update("""
                INSERT INTO workspaces
                  (id, project_id, server_id, owner_id, name, hostname, active, snapshot_id,
                   working_tree_head, working_tree_clean, working_tree_diff, working_tree_diff_truncated)
                VALUES (?,?,13,?,?,?,TRUE,?,?,1,?,?)
                """, id, PROJECT, owner, "name-" + id.substring(0, 8), id + ".example.test", snapshot, COMMIT, diff, truncated);
    }

    private void login(long id) {
        String role = id == 1 ? "admin" : "user";
        var principal = new AuthenticatedUser(id, "user-" + id, role, "approved", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }
}
