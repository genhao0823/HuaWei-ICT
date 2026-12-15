package cloide.server.module.job;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.MergeBuildService;
import cloide.server.module.repository.RepositoryService;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在显式隔离 MySQL 库中验证 V58 两表 DDL 与三个唯一键，并按 MergeBuildTests 的装配方式（手工 new
 * MergeBuildService / ProjectRunService，mock ProjectAccess 与 RepositoryService，JdbcTemplate 用注入的
 * MySQL）验证：策略版本化与幂等、已确认合并派发一次且重放不重复、未确认 SHA 等待后确认一次、
 * 终态作业同步（syncTerminalJobs）。
 *
 * <p>repository 包的 TargetDatabaseGuard 为包内可见，跨包无法引用，这里内嵌了一份同逻辑副本。</p>
 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = MergeBuildMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class MergeBuildMySqlValidationIT {

    /** 高位段 ID 避免与真实数据冲突；@AfterEach 只清理本类写入的行。 */
    private static final long PROJECT = 9100071L;
    private static final long REMOTE = 9100072L;
    private static final long NODE = 9100073L;
    private static final long EXECUTOR = 9100074L;
    private static final long ADMIN = 9100075L;
    private static final long PULL = 9L;
    private static final String SERVICE_NAME = "orders-mysql-it";
    private static final String SHA = "a".repeat(40);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final Clock clock = Clock.fixed(Instant.parse("2099-01-01T08:00:00Z"), ZoneOffset.UTC);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final RepositoryService repositories = mock(RepositoryService.class);
    private final ObjectMapper json = new ObjectMapper();
    private MergeBuildService merges;
    private ProjectRunService runs;
    private TransactionTemplate tx;

    @BeforeEach
    void open() {
        tx = new TransactionTemplate(transactionManager);
        var factory = new DefaultListableBeanFactory();
        runs = new ProjectRunService(new ProjectRunStore(jdbcTemplate), access,
                new SourceBaselineService(jdbcTemplate, access, new SourceSyncStore(jdbcTemplate)), clock,
                factory.getBeanProvider(RunWakeupEvents.class));
        factory.registerSingleton("projectRunService", runs);
        merges = new MergeBuildService(jdbcTemplate, access, repositories,
                factory.getBeanProvider(ProjectRunService.class), clock);
        var mergeFactory = new DefaultListableBeanFactory();
        mergeFactory.registerSingleton("mergeBuildService", merges);
        runs.attachMergeBuilds(mergeFactory.getBeanProvider(MergeBuildService.class));
        when(access.principal()).thenReturn(new AuthenticatedUser(ADMIN, "operator", "admin", "approved", null, null));
        when(access.canRun(EXECUTOR, PROJECT, NODE)).thenReturn(true);
        when(repositories.activeBinding(PROJECT, REMOTE))
                .thenReturn(new RepositoryService.ActiveBinding(PROJECT, REMOTE, "acme", SERVICE_NAME, "main", 17, 1));
        // 先清一遍：上次运行若在 @AfterEach 前中断，残留行会让本次 seed 撞唯一键。
        close();
        seedFixtures();
    }

    @AfterEach
    void close() {
        jdbcTemplate.update("DELETE FROM project_merge_runs WHERE project_id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM project_merge_build_policies WHERE project_id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM project_runs WHERE project_id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM project_nodes WHERE server_id = ?", NODE);
        jdbcTemplate.update("DELETE FROM project_github_pulls WHERE remote_id = ?", REMOTE);
        jdbcTemplate.update("DELETE FROM project_repository_bindings WHERE remote_id = ?", REMOTE);
    }

    @Test
    void v58CreatesTablesWithUniqueKeysEnforcedByMySql() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '58' AND success = 1",
                Integer.class));
        assertEquals(2, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name IN
                    ('project_merge_build_policies','project_merge_runs')
                """, Integer.class));
        assertEquals("datetime(6)", columnType("project_merge_build_policies", "created_at"));
        assertEquals("tinyint(1)", columnType("project_merge_build_policies", "enabled"));
        assertEquals("char(36)", columnType("project_merge_runs", "id"));
        assertEquals("char(40)", columnType("project_merge_runs", "merge_sha"));
        assertEquals("datetime(6)", columnType("project_merge_runs", "created_at"));

        List<String> policyUniques = jdbcTemplate.queryForList("""
                SELECT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_merge_build_policies' AND non_unique = 0
                """, String.class);
        assertTrue(policyUniques.contains("uk_project_merge_build_policies_version"));
        assertTrue(policyUniques.contains("uk_project_merge_build_policies_request"));
        List<String> runUniques = jdbcTemplate.queryForList("""
                SELECT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'project_merge_runs' AND non_unique = 0
                """, String.class);
        assertTrue(runUniques.contains("uk_project_merge_runs_key"));
        // 名字之外再钉住列组成与 merge_sha 可空（待确认 SHA 链路依赖它）。
        assertEquals("remote_id,binding_generation,pull_number,policy_version",
                uniqueColumns("project_merge_runs", "uk_project_merge_runs_key"));
        assertEquals("project_id,remote_id,policy_version",
                uniqueColumns("project_merge_build_policies", "uk_project_merge_build_policies_version"));
        assertEquals("project_id,authorized_by,request_id",
                uniqueColumns("project_merge_build_policies", "uk_project_merge_build_policies_request"));
        assertEquals("YES", jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_merge_runs' AND column_name = 'merge_sha'
                """, String.class));

        // 唯一键行为：同 (project, remote, policy_version) 重复被拒绝。
        insertPolicyRow(1L, UUID.randomUUID().toString());
        assertThrows(DuplicateKeyException.class, () -> insertPolicyRow(1L, UUID.randomUUID().toString()));
        // 同 (project, authorized_by, request_id) 换版本号也被拒绝。
        String request = UUID.randomUUID().toString();
        insertPolicyRow(2L, request);
        assertThrows(DuplicateKeyException.class, () -> insertPolicyRow(3L, request));
        // 同 (remote_id, binding_generation, pull_number, policy_version) 的合并运行被拒绝。
        insertRunRow(UUID.randomUUID().toString(), 1L, UUID.randomUUID().toString());
        assertThrows(DuplicateKeyException.class,
                () -> insertRunRow(UUID.randomUUID().toString(), 1L, UUID.randomUUID().toString()));
    }

    @Test
    void policyIsVersionedAndIdempotentOnMySql() throws Exception {
        UUID request = UUID.randomUUID();
        var first = merges.upsert(PROJECT, REMOTE, request, 0, true, "refs/heads/main", NODE, SERVICE_NAME,
                EXECUTOR);
        assertEquals(1, first.policyVersion());
        assertEquals(1, first.enabled());
        assertEquals(first.id(), merges.upsert(PROJECT, REMOTE, request, 0, true, "refs/heads/main", NODE,
                SERVICE_NAME, EXECUTOR).id());
        assertEquals(ErrorCode.SOURCE_REQUEST_CONFLICT, assertThrows(BusinessException.class,
                () -> merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 0, true, "refs/heads/main", NODE,
                        SERVICE_NAME, EXECUTOR)).getErrorCode());
        var next = merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 1, false, "refs/heads/main", NODE,
                SERVICE_NAME, EXECUTOR);
        assertEquals(2, next.policyVersion());
        assertEquals(0, next.enabled());
        // 同一 request 换参数重放不能静默返回旧策略。
        assertEquals(ErrorCode.SOURCE_REQUEST_CONFLICT, assertThrows(BusinessException.class,
                () -> merges.upsert(PROJECT, REMOTE, request, 0, false, "refs/heads/main", NODE, SERVICE_NAME,
                        EXECUTOR)).getErrorCode());
        // enabled=0 是派发闸门：最新策略停用后，合并事件不建合并运行、不派发作业（经 latest() 的 CASE 读出）。
        merged(UUID.randomUUID(), SHA);
        assertEquals(0, countOf("project_merge_runs"));
        assertEquals(0, countOf("project_runs"));
        when(access.canRun(EXECUTOR, PROJECT, NODE)).thenReturn(false);
        assertEquals(ErrorCode.FORBIDDEN, assertThrows(BusinessException.class,
                () -> merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 2, true, "refs/heads/main", NODE,
                        SERVICE_NAME, EXECUTOR)).getErrorCode());
        assertEquals(2, countOf("project_merge_build_policies"));
    }

    @Test
    void confirmedMergeDispatchesOneJobAndReplayDoesNotCreateAnotherOnMySql() throws Exception {
        enable();
        merged(UUID.randomUUID(), SHA);
        var first = run(1);
        assertEquals("dispatched", first.status());
        assertEquals(SHA, first.mergeSha());
        assertNotNull(first.jobId());
        assertEquals(1, countOf("project_runs"));
        merged(UUID.randomUUID(), SHA);
        assertEquals(1, countOf("project_merge_runs"));
        assertEquals(1, countOf("project_runs"));
        assertEquals(first.jobId(), run(1).jobId());
        // 作业须先被节点领取，finish 才接受终态；终态回调把合并运行同步为 failed。
        assertEquals("job.execute", tx.execute(ignored -> runs.next(NODE)).orElseThrow().type());
        tx.executeWithoutResult(ignored -> runs.accepted(NODE, first.jobId()));
        tx.executeWithoutResult(ignored -> runs.finish(NODE, first.jobId(), "failed", 1, "tests failed"));
        assertEquals("failed", run(1).status());
        assertEquals("failed", runs.read(PROJECT, first.jobId()).status());
        assertEquals("tests failed", runs.read(PROJECT, first.jobId()).output());
    }

    @Test
    void unconfirmedShaWaitsAndLaterDeliveryConfirmsExactlyOnceOnMySql() throws Exception {
        enable();
        merged(UUID.randomUUID(), null);
        assertEquals("awaiting_confirmation", run(1).status());
        assertEquals("merge_sha_unconfirmed", run(1).lastError());
        assertNull(run(1).mergeSha());
        assertEquals(0, countOf("project_runs"));
        merged(UUID.randomUUID(), SHA);
        assertEquals("dispatched", run(1).status());
        assertEquals(SHA, run(1).mergeSha());
        assertEquals(1, countOf("project_runs"));
        merged(UUID.randomUUID(), SHA);
        assertEquals(1, countOf("project_runs"));
        assertEquals(1, countOf("project_merge_runs"));
    }

    @Test
    void syncTerminalJobsMapsProjectRunTerminalsOnMySql() throws Exception {
        enable();
        merged(UUID.randomUUID(), SHA);
        var dispatched = run(1);
        assertEquals("dispatched", dispatched.status());
        assertNotNull(dispatched.jobId());
        // 作业已终态但回调丢失：兜底扫描把 dispatched 运行同步为 succeeded。
        assertEquals(1, jdbcTemplate.update(
                "UPDATE project_runs SET status='succeeded' WHERE job_id=?", dispatched.jobId()));
        merges.syncTerminalJobs();
        assertEquals("succeeded", run(1).status());

        // 第二代策略派生第二个运行，验证失败类终态（cancelled→failed）映射，且不动已同步的行。
        merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 1, true, "refs/heads/main", NODE, SERVICE_NAME,
                EXECUTOR);
        merged(UUID.randomUUID(), SHA);
        var second = run(2);
        assertEquals("dispatched", second.status());
        assertNotNull(second.jobId());
        assertEquals(1, jdbcTemplate.update(
                "UPDATE project_runs SET status='cancelled' WHERE job_id=?", second.jobId()));
        merges.syncTerminalJobs();
        assertEquals("failed", run(2).status());
        assertEquals("succeeded", run(1).status());
    }

    private MergeBuildService.Policy enable() {
        return merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 0, true, "refs/heads/main", NODE, SERVICE_NAME,
                EXECUTOR);
    }

    private void merged(UUID delivery, String sha) throws Exception {
        Map<String, Object> payload;
        if (sha == null) {
            payload = Map.of(
                    "installation", Map.of("id", 17),
                    "repository", Map.of("id", REMOTE),
                    "pull_request", Map.of(
                            "number", PULL,
                            "merged", true,
                            "state", "closed",
                            "base", Map.of("ref", "main"),
                            "updated_at", "2099-01-01T08:00:00Z"));
        } else {
            payload = Map.of(
                    "installation", Map.of("id", 17),
                    "repository", Map.of("id", REMOTE),
                    "pull_request", Map.of(
                            "number", PULL,
                            "merged", true,
                            "state", "closed",
                            "base", Map.of("ref", "main"),
                            "merge_commit_sha", sha,
                            "updated_at", "2099-01-01T08:00:00Z"));
        }
        merges.onMergedPull(delivery, json.valueToTree(payload));
    }

    private MergeBuildService.MergeRun run(long policyVersion) {
        return jdbcTemplate.query("""
                SELECT id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,
                       target_ref,server_id,service,executor_id,status,delivery_id,job_id,snapshot_id,last_error,
                       CAST(created_at AS CHAR) AS created_at, CAST(updated_at AS CHAR) AS updated_at
                FROM project_merge_runs WHERE project_id=? AND policy_version=?
                """, new DataClassRowMapper<>(MergeBuildService.MergeRun.class), PROJECT, policyVersion).getFirst();
    }

    private int countOf(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE project_id=?",
                Integer.class, PROJECT);
    }

    private String uniqueColumns(String table, String index) {
        return jdbcTemplate.queryForObject("""
                SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',')
                FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ?
                """, String.class, table, index);
    }

    private String columnType(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private void insertPolicyRow(long version, String requestId) {
        jdbcTemplate.update("""
                INSERT INTO project_merge_build_policies
                  (project_id,remote_id,policy_version,enabled,target_ref,server_id,service,executor_id,
                   authorized_by,request_id,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, PROJECT, REMOTE, version, 1, "refs/heads/main", NODE, SERVICE_NAME, EXECUTOR, ADMIN,
                requestId, LocalDateTime.of(2099, 1, 1, 8, 0));
    }

    private void insertRunRow(String id, long policyVersion, String delivery) {
        jdbcTemplate.update("""
                INSERT INTO project_merge_runs
                  (id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,
                   target_ref,server_id,service,executor_id,status,delivery_id,last_error,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, PROJECT, REMOTE, 1L, PULL, SHA, 1L, policyVersion, "refs/heads/main", NODE, SERVICE_NAME,
                EXECUTOR, "queued", delivery, null, LocalDateTime.of(2099, 1, 1, 8, 0),
                LocalDateTime.of(2099, 1, 1, 8, 0));
    }

    private void seedFixtures() {
        jdbcTemplate.update(
                "INSERT INTO project_nodes (server_id, project_id, environment) VALUES (?,?, 'test')", NODE, PROJECT);
        jdbcTemplate.update("""
                INSERT INTO project_repository_bindings
                  (project_id,remote_id,owner_name,repo_name,default_branch,installation_id,generation,active,linked_by,linked_at)
                VALUES (?,?,?,?,?,?,?,1,?,CURRENT_TIMESTAMP(6))
                """, PROJECT, REMOTE, "acme", SERVICE_NAME, "main", 17L, 1L, ADMIN);
        // H2 夹具传的是 ISO 字符串；MySQL 上直接传 LocalDateTime，避免对 DATETIME 的字符串时区解析差异。
        jdbcTemplate.update("""
                INSERT INTO project_github_pulls
                  (project_id,remote_id,task_id,pr_number,head_sha,base_sha,pr_state,remote_updated,requested_by)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, PROJECT, REMOTE, UUID.randomUUID().toString(), PULL, "c".repeat(40), "d".repeat(40), "open",
                LocalDateTime.of(2099, 1, 1, 7, 0), EXECUTOR);
    }

    /**
     * 与 cloide.server.module.repository.RepositorySourceIdentityMySqlValidationIT.TargetDatabaseGuard 逻辑
     * 完全一致的本地副本：原外部类与嵌套类均为包内可见，跨包注解引用无法编译。若后续将其提为 public
     * 或抽到公共位置，可改回统一引用。
     */
    static final class TargetDatabaseGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {

        @Override
        public void initialize(ConfigurableApplicationContext applicationContext) {
            if (!"true".equalsIgnoreCase(System.getenv("RUN_MYSQL_VALIDATION_TESTS"))) {
                throw new IllegalStateException("MySQL validation requires RUN_MYSQL_VALIDATION_TESTS=true");
            }
            String host = System.getenv("DB_HOST");
            String database = System.getenv("DB_NAME");
            if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                throw new IllegalStateException("MySQL validation requires a local DB_HOST");
            }
            if (database == null || database.isBlank()
                    || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException("MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
