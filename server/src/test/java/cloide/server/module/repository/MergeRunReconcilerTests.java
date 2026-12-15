package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.module.job.ProjectRunService;
import cloide.server.module.job.ProjectRunTestSupport;
import cloide.server.module.project.service.NodeCapabilities;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/** A4 合并运行对账（V63）：GitHub 确认重试与退避、无 ready 快照时自动 A2 同步、补派发。回环 GitHub 夹具 + H2。 */
class MergeRunReconcilerTests {
    private static final long PROJECT = 1L, REMOTE = 8L, NODE = 11L, EXECUTOR = 7L, ADMIN = 5L;
    private static final String SHA = "a".repeat(40);
    private static final String TREE = "e".repeat(40);
    private final ObjectMapper json = new ObjectMapper();
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final NodeCapabilities capabilities = mock(NodeCapabilities.class);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-03T08:00:00Z"));
    private final AtomicInteger pullCalls = new AtomicInteger();
    private volatile int pullStatus = 200;
    private volatile boolean pullMerged = true;
    private volatile String pullSha = SHA;
    private volatile int commitStatus = 200;
    @TempDir Path temp;
    private HttpServer server;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private MergeBuildService merges;
    private ProjectRunService runs;
    private MergeRunReconciler reconciler;

    @BeforeEach
    void open() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                script("V39__create_project_runs.sql"), script("V44__project_github_repositories.sql"),
                script("V51__repository_source_identity.sql"), script("V52__project_runs_sweep_index.sql"),
                script("V53__source_syncs.sql"), script("V54__snapshot_baselines.sql"),
                script("V64__project_runs_cancel_reason.sql"),
                script("V73__project_run_events.sql"),
                script("V74__project_run_frozen_request.sql"),
                script("V75__node_dispatch_leases.sql"),
                script("V76__project_run_environment.sql"),
                script("V58__merge_build_runs.sql"), script("V59__repository_entry_origin.sql"),
                script("V63__merge_run_reconcile.sql"), script("V88__project_job_quotas.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        var pem = temp.resolve("app.pem");
        Files.writeString(pem, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(gen.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        var app = new GitHubApp(json, Clock.systemUTC(), URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "91", pem.toString(), 17, "acme", "acme/template", "fixture-secret");
        var repositories = new RepositoryService(jdbc, access, app, null, null, json, tx);
        var identity = new SourceIdentityService(jdbc, access, app, repositories, json, tx, clock);
        var factory = new DefaultListableBeanFactory();
        runs = ProjectRunTestSupport.service(jdbc, access,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), clock);
        factory.registerSingleton("projectRunService", runs);
        merges = new MergeBuildService(jdbc, access, repositories, factory.getBeanProvider(ProjectRunService.class), clock);
        reconciler = new MergeRunReconciler(jdbc, merges, app, capabilities, identity, repositories,
                new SourceSyncStore(jdbc), new DefaultListableBeanFactory().getBeanProvider(SourceSyncService.class),
                tx, clock);
        var mergeFactory = new DefaultListableBeanFactory();
        mergeFactory.registerSingleton("mergeBuildService", merges);
        runs.attachMergeBuilds(mergeFactory.getBeanProvider(MergeBuildService.class));
        var reconcilerFactory = new DefaultListableBeanFactory();
        reconcilerFactory.registerSingleton("mergeRunReconciler", reconciler);
        merges.attachReconciler(reconcilerFactory.getBeanProvider(MergeRunReconciler.class));
        when(access.principal()).thenReturn(new AuthenticatedUser(ADMIN, "operator", "admin", "approved", null, null));
        when(access.canRun(EXECUTOR, PROJECT, NODE)).thenReturn(true);
        jdbc.execute("""
                CREATE TABLE project_nodes (
                  server_id BIGINT PRIMARY KEY, project_id BIGINT NOT NULL, environment VARCHAR(20) NOT NULL)
                """);
        jdbc.update("INSERT INTO project_nodes VALUES (?,?, 'test')", NODE, PROJECT);
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id,remote_id,owner_name,repo_name,default_branch,installation_id,generation,active,linked_by,linked_at)
                VALUES (?,?,?,?,?,?,?,1,?,CURRENT_TIMESTAMP(6))
                """, PROJECT, REMOTE, "acme", "orders", "main", 17, 1, ADMIN);
        jdbc.update("""
                INSERT INTO project_github_pulls
                  (project_id,remote_id,task_id,pr_number,head_sha,base_sha,pr_state,remote_updated,requested_by)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, PROJECT, REMOTE, UUID.randomUUID().toString(), 9, "c".repeat(40), "d".repeat(40), "open",
                "2026-12-03T07:00:00Z", EXECUTOR);
        merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 0, true, "refs/heads/main", NODE, "orders", EXECUTOR);
    }

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void recoveryModeLeavesRunsUntouchedAndDoesNotCallGitHub() throws Exception {
        merged(null);
        int before = pullCalls.get();
        reconciler.recovering = true;
        tx.executeWithoutResult(s -> reconciler.reconcile());
        assertEquals("awaiting_confirmation", field("status"));
        assertEquals(0, count("project_runs"));
        assertEquals(before, pullCalls.get());
        // 企业确认、关闭恢复模式后照常推进。
        reconciler.recovering = false;
        tx.executeWithoutResult(s -> reconciler.reconcile());
        assertEquals("dispatched", field("status"));
    }

    @Test
    void awaitingRunIsConfirmedFromGitHubAndDispatchedOnce() throws Exception {
        merged(null);
        assertEquals("awaiting_confirmation", field("status"));
        tx.executeWithoutResult(s -> reconciler.reconcile());
        assertEquals("dispatched", field("status"));
        assertEquals(SHA, field("merge_sha"));
        assertEquals(1, count("project_runs"));
        assertEquals(1, pullCalls.get());
        tx.executeWithoutResult(s -> reconciler.reconcile());
        assertEquals(1, count("project_runs"));
        assertEquals(1, pullCalls.get());
        // 之后的同 SHA webhook 投递也不会再派一份作业。
        merged(SHA);
        assertEquals(1, count("project_runs"));
    }

    @Test
    void gitHubOutageBacksOffExponentiallyAndThenPauses() throws Exception {
        merged(null);
        pullStatus = 502;
        reconciler.reconcile();
        assertEquals(1, pullCalls.get());
        assertEquals(1, ((Number) field("confirm_attempts")).intValue());
        // 未到下次对账时间：不访问 GitHub。
        clock.plus(Duration.ofSeconds(29));
        reconciler.reconcile();
        assertEquals(1, pullCalls.get());
        clock.plus(Duration.ofSeconds(2));
        reconciler.reconcile();
        assertEquals(2, pullCalls.get());
        // 第二次失败后退避 60 秒。
        clock.plus(Duration.ofSeconds(59));
        reconciler.reconcile();
        assertEquals(2, pullCalls.get());
        for (int i = 0; i < 20 && "awaiting_confirmation".equals(field("status")); i++) {
            clock.plus(MergeRunReconciler.MAX_BACKOFF);
            reconciler.reconcile();
        }
        assertEquals("paused", field("status"));
        assertEquals("merge_sha_confirm_exhausted", field("last_error"));
        assertEquals(MergeRunReconciler.MAX_ATTEMPTS, pullCalls.get());
        assertEquals(0, count("project_runs"));
    }

    @Test
    void gitHubSayingNotMergedIsRecheckedThenPauses() throws Exception {
        merged(null);
        pullMerged = false;
        reconciler.reconcile();
        // GitHub 读路径可能短暂滞后：先退避重查。
        assertEquals("awaiting_confirmation", field("status"));
        for (int i = 1; i < MergeRunReconciler.STATE_RETRIES; i++) {
            clock.plus(MergeRunReconciler.MAX_BACKOFF);
            reconciler.reconcile();
        }
        assertEquals("paused", field("status"));
        assertEquals("pull_not_merged", field("last_error"));
        assertEquals(MergeRunReconciler.STATE_RETRIES, pullCalls.get());
        assertEquals(0, count("project_runs"));
    }

    @Test
    void missingPullIsRecheckedThenPausesAsNotFound() throws Exception {
        merged(null);
        pullStatus = 404;
        for (int i = 0; i < MergeRunReconciler.STATE_RETRIES; i++) {
            reconciler.reconcile();
            clock.plus(MergeRunReconciler.MAX_BACKOFF);
        }
        assertEquals("paused", field("status"));
        assertEquals("pull_not_found", field("last_error"));
        assertEquals(0, count("project_runs"));
    }

    @Test
    void confirmationFromGitHubCanStillPlanASourceSyncWithoutAUserSession() throws Exception {
        when(capabilities.nodeSupports(PROJECT, NODE, "source.sync.v1")).thenReturn(true);
        merged(null);
        // 定时对账没有登录会话：任何读取当前用户的调用都应失败，证明对账路径不依赖它。
        when(access.principal()).thenThrow(new IllegalStateException("no session in scheduler"));
        reconciler.reconcile();
        assertEquals(SHA, field("merge_sha"));
        assertEquals("syncing", field("status"));
        clock.plus(Duration.ofSeconds(1));
        reconciler.reconcile();
        assertNotNull(field("sync_id"));
        jdbc.update("UPDATE source_syncs SET status='ready'");
        reconciler.reconcile();
        assertEquals("dispatched", field("status"));
        assertNotNull(field("snapshot_id"));
        assertEquals(1, count("project_runs"));
    }

    @Test
    void refOutsideTheSourcePolicyDispatchesWithoutSync() throws Exception {
        when(capabilities.nodeSupports(PROJECT, NODE, "source.sync.v1")).thenReturn(true);
        jdbc.update("INSERT INTO repository_source_policies(remote_id,policy_version,allowed_refs,updated_by) VALUES (?,?,?,?)",
                REMOTE, 1, "[\"refs/heads/release\"]", ADMIN);
        merged(SHA);
        assertEquals("dispatched", field("status"));
        assertNull(field("sync_id"));
        assertEquals(1, count("project_runs"));
    }

    @Test
    void mergedWithoutShaYetKeepsWaiting() throws Exception {
        merged(null);
        pullSha = "";
        reconciler.reconcile();
        assertEquals("awaiting_confirmation", field("status"));
        assertEquals(1, ((Number) field("confirm_attempts")).intValue());
        pullSha = SHA;
        clock.plus(MergeRunReconciler.BASE_BACKOFF);
        reconciler.reconcile();
        assertEquals("dispatched", field("status"));
    }

    @Test
    void policyDisabledBeforeConfirmationPausesInsteadOfDispatching() throws Exception {
        merged(null);
        merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 1, false, "refs/heads/main", NODE, "orders", EXECUTOR);
        reconciler.reconcile();
        assertEquals("paused", field("status"));
        assertEquals("policy_changed", field("last_error"));
        assertEquals(0, count("project_runs"));
    }

    @Test
    void missingReadySnapshotTriggersSourceSyncThenDispatchesWithTheSnapshot() throws Exception {
        when(capabilities.nodeSupports(PROJECT, NODE, "source.sync.v1")).thenReturn(true);
        merged(SHA);
        assertEquals("syncing", field("status"));
        assertEquals(0, count("project_runs"));
        reconciler.reconcile();
        String syncId = (String) field("sync_id");
        assertNotNull(syncId);
        var sync = jdbc.queryForMap("SELECT snapshot_id,server_id,status,commit_sha,tree_sha,created_by FROM source_syncs WHERE sync_id=?", syncId);
        assertEquals("queued", sync.get("STATUS"));
        assertEquals(SHA, sync.get("COMMIT_SHA"));
        assertEquals(TREE, sync.get("TREE_SHA"));
        assertEquals(NODE, ((Number) sync.get("SERVER_ID")).longValue());
        assertEquals(EXECUTOR, ((Number) sync.get("CREATED_BY")).longValue());
        String snapshot = (String) sync.get("SNAPSHOT_ID");
        assertEquals("refs/heads/main", jdbc.queryForObject("SELECT ref FROM source_snapshots WHERE snapshot_id=?",
                String.class, snapshot));
        // 同步未就绪：保持等待，不派发、不重复登记。
        reconciler.reconcile();
        assertEquals("syncing", field("status"));
        assertEquals(1, count("source_syncs"));
        jdbc.update("UPDATE source_syncs SET status='ready' WHERE sync_id=?", syncId);
        reconciler.reconcile();
        assertEquals("dispatched", field("status"));
        assertEquals(snapshot, field("snapshot_id"));
        assertNull(field("last_error"));
        assertEquals(snapshot, jdbc.queryForObject("SELECT snapshot_id FROM project_runs", String.class));
        assertEquals(1, count("project_runs"));
    }

    @Test
    void policyDisabledOrBindingRegeneratedWhileSyncingPausesInsteadOfDispatching() throws Exception {
        when(capabilities.nodeSupports(PROJECT, NODE, "source.sync.v1")).thenReturn(true);
        merged(SHA);
        reconciler.reconcile();
        jdbc.update("UPDATE source_syncs SET status='ready'");
        merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 1, false, "refs/heads/main", NODE, "orders", EXECUTOR);
        reconciler.reconcile();
        assertEquals("paused", field("status"));
        assertEquals("policy_changed", field("last_error"));
        assertEquals(0, count("project_runs"));

        // 策略恢复后的新运行：同步期间仓库被换绑到新代次，旧代次的运行不得用新绑定派发。
        jdbc.update("DELETE FROM project_merge_runs");
        jdbc.update("DELETE FROM source_syncs");
        merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 2, true, "refs/heads/main", NODE, "orders", EXECUTOR);
        merged(SHA);
        assertEquals("syncing", field("status"));
        jdbc.update("UPDATE project_repository_bindings SET generation=2");
        merges.dispatchPending((String) field("id"), false, "source_sync_failed");
        assertEquals("paused", field("status"));
        assertEquals("binding_inactive", field("last_error"));
        assertEquals(0, count("project_runs"));
    }

    @Test
    void failedSyncFallsBackToRepositoryDispatchWithATrace() throws Exception {
        when(capabilities.nodeSupports(PROJECT, NODE, "source.sync.v1")).thenReturn(true);
        merged(SHA);
        reconciler.reconcile();
        jdbc.update("UPDATE source_syncs SET status='failed'");
        reconciler.reconcile();
        assertEquals("dispatched", field("status"));
        assertEquals("source_sync_failed", field("last_error"));
        assertNull(field("snapshot_id"));
        assertNull(jdbc.queryForObject("SELECT snapshot_id FROM project_runs", String.class));
    }

    @Test
    void unpreparableSyncFallsBackAfterTheAttemptLimit() throws Exception {
        when(capabilities.nodeSupports(PROJECT, NODE, "source.sync.v1")).thenReturn(true);
        merged(SHA);
        commitStatus = 502;
        jdbc.update("UPDATE project_merge_runs SET confirm_attempts=?", MergeRunReconciler.MAX_ATTEMPTS - 1);
        reconciler.reconcile();
        assertEquals("dispatched", field("status"));
        assertEquals("source_sync_unavailable", field("last_error"));
        assertEquals(0, count("source_syncs"));
        assertEquals(1, count("project_runs"));
    }

    @Test
    void nodeWithoutSyncCapabilityDispatchesDirectly() throws Exception {
        when(capabilities.nodeSupports(PROJECT, NODE, "source.sync.v1")).thenReturn(false);
        merged(SHA);
        assertEquals("dispatched", field("status"));
        assertNull(field("sync_id"));
        assertEquals(1, count("project_runs"));
    }

    @Test
    void queuedRunWithoutAJobIsRedispatchedOnlyAfterItIsStale() throws Exception {
        when(capabilities.nodeSupports(PROJECT, NODE, "source.sync.v1")).thenReturn(false);
        merged(SHA);
        // 模拟作业服务当时不可用：清掉作业，运行停在 queued。
        jdbc.update("DELETE FROM project_runs");
        jdbc.update("UPDATE project_merge_runs SET status='queued', job_id=NULL, updated_at=?",
                java.time.LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        reconciler.reconcile();
        assertEquals("queued", field("status"));
        clock.plus(MergeRunReconciler.STALE_QUEUED.plusSeconds(1));
        reconciler.reconcile();
        assertEquals("dispatched", field("status"));
        assertEquals(1, count("project_runs"));
    }

    private void merged(String sha) {
        var pull = new java.util.LinkedHashMap<String, Object>();
        pull.put("number", 9);
        pull.put("merged", true);
        pull.put("state", "closed");
        pull.put("base", Map.of("ref", "main"));
        if (sha != null) pull.put("merge_commit_sha", sha);
        var payload = Map.of("installation", Map.of("id", 17), "repository", Map.of("id", REMOTE), "pull_request", pull);
        tx.executeWithoutResult(s -> merges.onMergedPull(UUID.randomUUID(), json.valueToTree(payload)));
    }

    private Object field(String column) {
        return jdbc.queryForMap("SELECT " + column + " FROM project_merge_runs").values().iterator().next();
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void serve(HttpExchange e) {
        try {
            String p = e.getRequestURI().getPath();
            if (p.equals("/app/installations/17/access_tokens")) {
                reply(e, 201, Map.of("token", "short-lived"));
            } else if (p.equals("/repos/acme/orders/pulls/9")) {
                pullCalls.incrementAndGet();
                var body = new java.util.LinkedHashMap<String, Object>();
                body.put("number", 9);
                body.put("merged", pullMerged);
                body.put("merge_commit_sha", pullSha);
                reply(e, pullStatus, body);
            } else if (p.equals("/repos/acme/orders/git/commits/" + SHA)) {
                reply(e, commitStatus, Map.of("tree", Map.of("sha", TREE)));
            } else {
                reply(e, 404, Map.of());
            }
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        } finally {
            e.close();
        }
    }

    private void reply(HttpExchange e, int code, Object data) throws Exception {
        byte[] bytes = json.writeValueAsBytes(data);
        e.sendResponseHeaders(code, bytes.length);
        e.getResponseBody().write(bytes);
    }

    private static ClassPathResource script(String name) {
        return new ClassPathResource("db/migration/" + name);
    }

    static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant now) { this.now = now; }
        void plus(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
