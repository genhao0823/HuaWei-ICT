package cloide.server.module.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.NodeCapabilities;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在显式隔离 MySQL 库中验证 V57 两表 DDL（DATETIME(6)、TEXT、唯一键名、utf8mb4）与 MiddlewareStore
 * 的真实方言 SQL：实例重名→RESOURCE_CONFLICT、(project, actor, request) 重复→DuplicateKeyException、
 * lockNext 事务内按 created_at,id 取 queued/accepted 并真正持有 FOR UPDATE 行锁、markAccepted 的
 * COALESCE 不覆盖首次 accepted_at、expireStale 只把过期 queued/accepted 置 uncertain、evidence_json
 * 中文与 emoji 的 UTF-8 往返、DATETIME(6) 微秒往返；并参照 H2 单测装配，用注入的
 * JdbcTemplate/TransactionTemplate 走一遍 MiddlewareService 创建备份→节点 poll→回执主路径。
 *
 * <p>repository 包的 RepositorySourceIdentityMySqlValidationIT.TargetDatabaseGuard 及其外部类均为
 * 包内可见，跨包注解引用无法编译，本类内嵌了一份同逻辑的 Guard 副本。</p>
 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = MiddlewareMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class MiddlewareMySqlValidationIT {

    /** 高位段 ID 避免与真实数据冲突；@AfterEach 只清理本类写入的行。 */
    private static final long PROJECT = 9100057L;
    private static final long NODE = 9100058L;
    private static final long ACTOR = 9100059L;
    private static final long LOCK_SERVER = 9100060L;
    private static final long EXPIRE_SERVER = 9100061L;
    private static final long MISC_SERVER = 9100062L;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final ObjectMapper json = new ObjectMapper();
    private MiddlewareStore store;
    private TransactionTemplate tx;

    @BeforeEach
    void wire() {
        store = new MiddlewareStore(jdbcTemplate, json);
        tx = new TransactionTemplate(transactionManager);
        // 先清一遍：上次运行若在 @AfterEach 前中断，残留行会让本次 seed 撞主键或唯一键。
        tearDown();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.update("DELETE FROM project_connection_checks WHERE project_id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM middleware_upgrade_checks WHERE project_id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM project_middleware_operations WHERE project_id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM project_middleware_instances WHERE project_id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM node_job_capabilities WHERE server_id = ?", NODE);
        jdbcTemplate.update("DELETE FROM project_nodes WHERE server_id = ? AND project_id = ?", NODE, PROJECT);
        jdbcTemplate.update("DELETE FROM project_members WHERE project_id = ? AND user_id = ?", PROJECT, ACTOR);
        jdbcTemplate.update("DELETE FROM projects WHERE id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM servers WHERE id = ?", NODE);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", ACTOR);
    }

    @Test
    void v57CreatesTablesWithMySqlColumnTypesAndUniqueKeyNames() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '57' AND success = 1",
                Integer.class));
        assertEquals(2, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name IN
                    ('project_middleware_instances','project_middleware_operations')
                """, Integer.class));

        assertEquals("datetime(6)", columnType("project_middleware_instances", "created_at"));
        assertEquals("datetime(6)", columnType("project_middleware_operations", "created_at"));
        assertEquals("datetime(6)", columnType("project_middleware_operations", "updated_at"));
        assertEquals("datetime(6)", columnType("project_middleware_operations", "deadline"));
        assertEquals("datetime(6)", columnType("project_middleware_operations", "accepted_at"));
        assertEquals("datetime(6)", columnType("project_middleware_operations", "finished_at"));
        assertEquals("text", columnType("project_middleware_operations", "evidence_json"));
        assertEquals("char(36)", columnType("project_middleware_operations", "operation_id"));
        assertEquals("bigint unsigned", columnType("project_middleware_operations", "alert_id"));

        String collation = jdbcTemplate.queryForObject("""
                SELECT table_collation FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'project_middleware_operations'
                """, String.class);
        assertTrue(collation.startsWith("utf8mb4"), collation);

        List<String> instanceUniques = uniqueIndexes("project_middleware_instances");
        assertTrue(instanceUniques.contains("uk_middleware_instances_name"));
        List<String> operationUniques = uniqueIndexes("project_middleware_operations");
        assertTrue(operationUniques.contains("uk_middleware_operations_id"));
        assertTrue(operationUniques.contains("uk_middleware_operations_request"));
    }

    @Test
    void v77RecordsUpgradeChecksWithoutChangingOlderOperations() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '77' AND success = 1",
                Integer.class));
        assertEquals("datetime(6)", columnType("middleware_upgrade_checks", "recorded_at"));
        assertEquals("char(36)", columnType("middleware_upgrade_checks", "backup_operation_id"));
        assertEquals("varchar(200)", columnType("middleware_upgrade_checks", "product_image"));
        List<String> uniques = uniqueIndexes("middleware_upgrade_checks");
        assertTrue(uniques.contains("uk_middleware_upgrade_checks_basis"));
    }

    @Test
    void v78RecordsServiceDependenciesWithoutImplyingAConnection() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '78' AND success = 1",
                Integer.class));
        assertEquals("datetime(6)", columnType("project_service_dependencies", "recorded_at"));
        assertEquals("varchar(64)", columnType("project_service_dependencies", "service"));
        assertEquals("varchar(20)", columnType("project_service_dependencies", "environment"));
        List<String> uniques = uniqueIndexes("project_service_dependencies");
        assertTrue(uniques.contains("uk_project_service_dependencies_edge"));
    }

    @Test
    void v79RecordsConnectionChecksWithoutAcceptingACallerResult() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '79' AND success = 1",
                Integer.class));
        assertEquals("datetime(6)", columnType("project_connection_checks", "created_at"));
        assertEquals("char(36)", columnType("project_connection_checks", "check_id"));
        assertEquals("varchar(253)", columnType("project_connection_checks", "listen_host"));
        assertTrue(columnType("project_connection_checks", "reachable").startsWith("tinyint"));
        List<String> uniques = uniqueIndexes("project_connection_checks");
        assertTrue(uniques.contains("uk_project_connection_checks_request"));
    }

    @Test
    void v97WidensConnectionCheckListenHostForHostnames() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '97' AND success = 1",
                Integer.class));
        assertEquals("varchar(253)", columnType("project_connection_checks", "listen_host"));
        assertEquals("NO", jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_connection_checks' AND column_name = 'listen_host'
                """, String.class));
        String host = "a".repeat(253);
        String checkId = UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO project_connection_checks
                  (check_id,project_id,dependency_id,request_id,actor_id,app_server_id,listen_host,listen_port,
                   status,deadline,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,NOW(6),NOW(6))
                """, checkId, PROJECT, 1L, UUID.randomUUID().toString(), ACTOR, NODE, host, 5432, "queued");
        assertEquals(host, jdbcTemplate.queryForObject(
                "SELECT listen_host FROM project_connection_checks WHERE check_id = ?", String.class, checkId));
    }

    @Test
    void v80RecordsAlertDiagnosesWithoutTakingACallerRelease() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '80' AND success = 1",
                Integer.class));
        assertEquals("datetime(6)", columnType("project_alert_diagnoses", "created_at"));
        assertEquals("char(36)", columnType("project_alert_diagnoses", "diagnosis_id"));
        assertEquals("varchar(20)", columnType("project_alert_diagnoses", "suggested_action"));
        assertEquals("varchar(20)", columnType("project_alert_diagnoses", "source"));
        List<String> uniques = uniqueIndexes("project_alert_diagnoses");
        assertTrue(uniques.contains("uk_project_alert_diagnoses_request"));
    }

    @Test
    void v81FreezesANullableLogExcerptOnTheDiagnosis() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '81' AND success = 1",
                Integer.class));
        assertEquals("varchar(1200)", columnType("project_alert_diagnoses", "log_excerpt"));
        assertEquals("YES", jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_alert_diagnoses' AND column_name = 'log_excerpt'
                """, String.class));
    }

    @Test
    void v82FreezesANullableMetricExcerptOnTheDiagnosis() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '82' AND success = 1",
                Integer.class));
        assertEquals("varchar(1200)", columnType("project_alert_diagnoses", "metric_excerpt"));
        assertEquals("YES", jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_alert_diagnoses' AND column_name = 'metric_excerpt'
                """, String.class));
    }

    @Test
    void v84FreezesDeliveryOnTheRelease() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '84' AND success = 1",
                Integer.class));
        assertEquals("varchar(20)", columnType("project_releases", "delivery"));
        assertEquals("NO", jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_releases' AND column_name = 'delivery'
                """, String.class));
        String fallback = jdbcTemplate.queryForObject("""
                SELECT column_default FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_releases' AND column_name = 'delivery'
                """, String.class);
        assertEquals("http", fallback == null ? null : fallback.replace("'", ""));
    }

    @Test
    void v83FreezesANullableRecoveryExcerptOnTheDiagnosis() {
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '83' AND success = 1",
                Integer.class));
        assertEquals("varchar(1200)", columnType("project_alert_diagnoses", "recovery_excerpt"));
        assertEquals("YES", jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_alert_diagnoses' AND column_name = 'recovery_excerpt'
                """, String.class));
    }

    @Test
    void insertInstanceMapsDuplicateNameToResourceConflict() {
        LocalDateTime now = LocalDateTime.of(2099, 1, 1, 10, 0, 0);
        MiddlewareInstance first = store.insertInstance(PROJECT, MISC_SERVER, "pg-conflict", "postgres",
                "/srv/cloide/pg-conflict", null, ACTOR, now);
        assertTrue(first.id() > 0);
        // uk_middleware_instances_name 命中时必须翻译成业务冲突而非裸 DuplicateKeyException。
        BusinessException conflict = assertThrows(BusinessException.class, () -> store.insertInstance(PROJECT,
                MISC_SERVER, "pg-conflict", "redis-cache", "/srv/cloide/other", null, ACTOR, now));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, conflict.getErrorCode());
    }

    @Test
    void insertOperationSurfacesDuplicateKeyForRequestAndOperationId() {
        String request = UUID.randomUUID().toString();
        LocalDateTime createdAt = LocalDateTime.of(2099, 1, 1, 10, 0, 0);
        var first = operation(UUID.randomUUID().toString(), request, MISC_SERVER, "queued",
                createdAt.plusHours(1), createdAt);
        store.insertOperation(first);
        // 同 (project, actor, request)：uk_middleware_operations_request 直接抛 DuplicateKeyException。
        assertThrows(DuplicateKeyException.class, () -> store.insertOperation(
                operation(UUID.randomUUID().toString(), request, MISC_SERVER, "queued",
                        createdAt.plusHours(1), createdAt.plusMinutes(1))));
        // 同 operation_id：uk_middleware_operations_id 同样拒绝。
        assertThrows(DuplicateKeyException.class, () -> store.insertOperation(
                operation(first.operationId(), UUID.randomUUID().toString(), MISC_SERVER, "queued",
                        createdAt.plusHours(1), createdAt.plusMinutes(2))));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM project_middleware_operations WHERE server_id = ?", Integer.class,
                MISC_SERVER));
    }

    @Test
    void lockNextOrdersQueuedAndAcceptedByCreatedAtIdAndHoldsForUpdateLock() {
        LocalDateTime base = LocalDateTime.of(2099, 1, 1, 10, 0, 0);
        var finished = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), LOCK_SERVER,
                "succeeded", base.plusHours(1), base.minusMinutes(10));
        var first = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), LOCK_SERVER,
                "queued", base.plusHours(1), base);
        var second = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), LOCK_SERVER,
                "queued", base.plusHours(1), base);
        var accepted = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), LOCK_SERVER,
                "accepted", base.plusHours(1), base.plusMinutes(1));
        store.insertOperation(finished);
        store.insertOperation(first);
        store.insertOperation(second);
        store.insertOperation(accepted);

        var probe = new TransactionTemplate(transactionManager);
        probe.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        probe.setTimeout(5);

        tx.executeWithoutResult(status -> {
            // 终态行即使 created_at 最早也不参与；queued/accepted 中按 created_at,id 升序取第一条。
            var locked = store.lockNext(LOCK_SERVER).orElseThrow();
            assertEquals(first.operationId(), locked.operationId());
            assertEquals("queued", locked.status());
            // FOR UPDATE 真实持锁：另一事务 NOWAIT 立刻失败（ER_LOCK_NOWAIT=3572）。
            var error = assertThrows(DataAccessException.class, () -> probe.execute(inner ->
                    jdbcTemplate.queryForObject("""
                            SELECT id FROM project_middleware_operations WHERE operation_id=? FOR UPDATE NOWAIT
                            """, Long.class, first.operationId())));
            var sqlError = assertInstanceOf(SQLException.class, error.getMostSpecificCause());
            assertEquals(3572, sqlError.getErrorCode());
            // 接单后仍在 queued/accepted 集合内且依旧最早，下一次 lockNext 仍取到同一行。
            store.markAccepted(first.operationId(), base.plusMinutes(2));
            var again = store.lockNext(LOCK_SERVER).orElseThrow();
            assertEquals(first.operationId(), again.operationId());
            assertEquals("accepted", again.status());
        });
        String statusAfterCommit = probe.execute(status -> jdbcTemplate.queryForObject(
                "SELECT status FROM project_middleware_operations WHERE operation_id=? FOR UPDATE NOWAIT",
                String.class, first.operationId()));
        assertEquals("accepted", statusAfterCommit);
    }

    @Test
    void markAcceptedKeepsFirstAcceptedAtAndAdvancesUpdatedAt() {
        LocalDateTime acceptedAt = LocalDateTime.of(2099, 1, 1, 10, 0, 0, 123456000);
        LocalDateTime later = acceptedAt.plusMinutes(5);
        var row = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), MISC_SERVER,
                "queued", acceptedAt.plusHours(1), acceptedAt);
        store.insertOperation(row);
        store.markAccepted(row.operationId(), acceptedAt);
        store.markAccepted(row.operationId(), later);
        assertEquals("accepted", store.read(PROJECT, row.operationId()).status());
        assertEquals(acceptedAt, jdbcTemplate.queryForObject("""
                SELECT accepted_at FROM project_middleware_operations WHERE operation_id=?
                """, LocalDateTime.class, row.operationId()));
        assertEquals(later, jdbcTemplate.queryForObject("""
                SELECT updated_at FROM project_middleware_operations WHERE operation_id=?
                """, LocalDateTime.class, row.operationId()));
    }

    @Test
    void expireStaleOnlyMarksOverdueQueuedAndAcceptedAsUncertain() {
        LocalDateTime created = LocalDateTime.of(2020, 1, 1, 0, 0, 0);
        var overdueQueued = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), EXPIRE_SERVER,
                "queued", created.plusHours(1), created);
        var overdueAccepted = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                EXPIRE_SERVER, "accepted", created.plusHours(1), created.plusSeconds(1));
        var stillFresh = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), EXPIRE_SERVER,
                "queued", LocalDateTime.of(2099, 1, 1, 0, 0, 0), created.plusSeconds(2));
        var alreadyDone = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), EXPIRE_SERVER,
                "succeeded", created.plusHours(1), created.plusSeconds(3));
        store.insertOperation(overdueQueued);
        store.insertOperation(overdueAccepted);
        store.insertOperation(stillFresh);
        store.insertOperation(alreadyDone);

        LocalDateTime now = LocalDateTime.of(2021, 6, 1, 0, 0, 0);
        // 上下文里真实的 MiddlewareService 每 30 秒也会按当前时间扫一次过期行，可能先一步处理这两行；
        // 因此不断言本次返回的行数，只断言最终状态与“终态行不再被扫到”。
        int expired = store.expireStale(LocalDateTime.of(2020, 6, 1, 0, 0, 0), now);
        assertTrue(expired <= 2, "expired=" + expired);

        var expiredRow = store.read(PROJECT, overdueQueued.operationId());
        assertEquals("uncertain", expiredRow.status());
        assertEquals("deadline_exceeded", expiredRow.lastError());
        assertNotNull(jdbcTemplate.queryForObject("""
                SELECT finished_at FROM project_middleware_operations WHERE operation_id=?
                """, LocalDateTime.class, overdueQueued.operationId()));
        assertEquals("uncertain", store.read(PROJECT, overdueAccepted.operationId()).status());
        assertEquals("queued", store.read(PROJECT, stillFresh.operationId()).status());
        assertEquals("succeeded", store.read(PROJECT, alreadyDone.operationId()).status());
        // 终态行不会被再次扫到：重放为 0 行。
        assertEquals(0, store.expireStale(LocalDateTime.of(2020, 6, 1, 0, 0, 0), now));
    }

    @Test
    void evidenceJsonRoundTripsChineseAndEmojiThroughUtf8mb4() {
        LocalDateTime now = LocalDateTime.of(2099, 1, 1, 10, 0, 0);
        var row = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), MISC_SERVER,
                "queued", now.plusHours(1), now);
        store.insertOperation(row);
        String evidence = json.createObjectNode()
                .put("说明", "备份完成 ✅ 归档已校验 🚀")
                .put("节点", "节点-①")
                .toString();
        store.complete(row.operationId(), "succeeded", evidence, null, now);
        assertEquals(evidence, jdbcTemplate.queryForObject("""
                SELECT evidence_json FROM project_middleware_operations WHERE operation_id=?
                """, String.class, row.operationId()));
        var read = store.read(PROJECT, row.operationId());
        assertEquals("succeeded", read.status());
        assertEquals("备份完成 ✅ 归档已校验 🚀", read.evidence().path("说明").asText());
        assertEquals("节点-①", read.evidence().path("节点").asText());
    }

    @Test
    void datetime6RoundTripsMicroseconds() {
        LocalDateTime created = LocalDateTime.of(2099, 1, 1, 10, 0, 0, 123456000);
        LocalDateTime deadline = LocalDateTime.of(2099, 1, 1, 11, 0, 0, 654321000);
        var row = operation(UUID.randomUUID().toString(), UUID.randomUUID().toString(), MISC_SERVER,
                "queued", deadline, created);
        store.insertOperation(row);
        assertEquals(created, jdbcTemplate.queryForObject("""
                SELECT created_at FROM project_middleware_operations WHERE operation_id=?
                """, LocalDateTime.class, row.operationId()));
        assertEquals(deadline, jdbcTemplate.queryForObject("""
                SELECT deadline FROM project_middleware_operations WHERE operation_id=?
                """, LocalDateTime.class, row.operationId()));
        // 读取按字面量（后端审计 #09）：不再经过 getTimestamp().toLocalDateTime()，结果与 JVM 默认时区、
        // MySQL 服务器时区都无关，微秒保留。
        assertEquals("2099-01-01T11:00:00.654321", store.read(PROJECT, row.operationId()).deadline());
        store.insertInstance(PROJECT, MISC_SERVER, "pg-micros", "postgres", "/srv/cloide/pg-micros", null, ACTOR,
                created);
        assertEquals(created, jdbcTemplate.queryForObject("""
                SELECT created_at FROM project_middleware_instances WHERE project_id=? AND name=?
                """, LocalDateTime.class, PROJECT, "pg-micros"));
    }

    /**
     * 后端审计 #09：reported_at 由数据库生成（CURRENT_TIMESTAMP）。连接把会话时区固定为 UTC、读取按字面量，
     * 所以它等于 UTC 当前时间，与 MySQL 服务器时区和 JVM 时区无关。
     */
    @Test
    void nodeCapabilitiesReportedAtIsUtcRegardlessOfServerAndJvmTimeZone() throws Exception {
        seedServiceFixtures();
        login(ACTOR);
        var access = new ProjectAccess(jdbcTemplate);
        var capabilities = new NodeCapabilities(jdbcTemplate, json, access);

        capabilities.record(NODE, json.readTree(
                "{\"os\":\"linux\",\"arch\":\"amd64\",\"cpus\":4,\"toolchains\":[\"git\"],\"repositories\":[]}"));

        LocalDateTime reportedAt = capabilities.get(PROJECT, NODE).reportedAt();
        LocalDateTime utcNow = LocalDateTime.now(ZoneOffset.UTC);
        assertTrue(reportedAt.isAfter(utcNow.minusMinutes(1)) && reportedAt.isBefore(utcNow.plusMinutes(1)),
                "reportedAt=" + reportedAt + "，UTC 当前时间=" + utcNow);
    }

    /** 主路径：register → create(backup) → next(poll) → accepted → finish → 幂等重放，全部走真实 MySQL。 */
    @Test
    void serviceRunsBackupPollReceiptPathOnMySql() {
        seedServiceFixtures();
        var access = new ProjectAccess(jdbcTemplate);
        var middleware = new MiddlewareService(store, access, new NodeCapabilities(jdbcTemplate, json, access),
                json, Clock.fixed(Instant.parse("2099-01-01T10:00:00Z"), ZoneOffset.UTC), tx,
                new DefaultListableBeanFactory().getBeanProvider(MiddlewareChannel.class));
        login(ACTOR);
        long instanceId = middleware.register(PROJECT, "orders-pg-mysql", NODE, "postgres",
                "/srv/cloide/orders-pg-mysql", "/mnt/backup/pg-wal").id();

        UUID request = UUID.randomUUID();
        var created = middleware.create(PROJECT, request, instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-mysql-001", null, null, null, null);
        assertEquals("queued", created.status());
        assertNull(created.outcome());

        var dispatch = tx.execute(status -> middleware.next(NODE)).orElseThrow();
        assertEquals("middleware.execute", dispatch.type());
        assertEquals("/srv/cloide/orders-pg-mysql", dispatch.payload().get("instance_path"));
        assertEquals("/mnt/backup/orders-pg-mysql-001", dispatch.payload().get("archive_path"));
        assertEquals("backup", dispatch.payload().get("action"));

        tx.executeWithoutResult(status -> middleware.accepted(NODE, created.operationId()));
        ObjectNode evidence = json.createObjectNode().put("sha256", "a".repeat(64)).put("bytes", 2048);
        tx.executeWithoutResult(status ->
                middleware.finish(NODE, created.operationId(), "succeeded", evidence, "ok"));

        var done = middleware.read(PROJECT, created.operationId());
        assertEquals("succeeded", done.status());
        assertEquals("backup_created", done.outcome());
        assertEquals("备份已生成", done.outcomeMessage());
        assertEquals(2048, done.evidence().path("bytes").asInt());

        // 同一 request 重放返回同一作业，不产生第二行。
        var replay = middleware.create(PROJECT, request, instanceId, "backup", "logical",
                "/mnt/backup/orders-pg-mysql-001", null, null, null, null);
        assertEquals(created.operationId(), replay.operationId());
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM project_middleware_operations WHERE project_id=? AND instance_id=?
                """, Integer.class, PROJECT, instanceId));
    }

    private MiddlewareStore.MiddlewareOperationRow operation(String operationId, String requestId, long serverId,
            String status, LocalDateTime deadline, LocalDateTime createdAt) {
        return new MiddlewareStore.MiddlewareOperationRow(operationId, requestId, PROJECT, serverId, 1L, ACTOR,
                "backup", "postgres", "logical", "/mnt/backup/mysql-it", null, null, null, null, status, deadline,
                createdAt, createdAt, null);
    }

    /** 真实 MySQL 表的必填列（H2 单测用的是手写最小表）。 */
    private void seedServiceFixtures() {
        jdbcTemplate.update("""
                INSERT INTO users (id, username, password_hash, role, review_status) VALUES (?, ?, ?, 'user', 'approved')
                """, ACTOR, "mw-mysql-it-" + ACTOR, "{noop}not-a-login");
        jdbcTemplate.update("""
                INSERT INTO servers (id, name, host, ssh_host, ssh_user, ssh_auth_type, deleted)
                VALUES (?, 'mw-mysql-it', '127.0.0.1', '127.0.0.1', 'cloide', 'password', 0)
                """, NODE);
        jdbcTemplate.update("INSERT INTO projects (id, name) VALUES (?, ?)", PROJECT, "middleware-mysql-it");
        jdbcTemplate.update("INSERT INTO project_members (project_id, user_id, member_role) VALUES (?, ?, ?)",
                PROJECT, ACTOR, "developer");
        jdbcTemplate.update("INSERT INTO project_nodes (server_id, project_id, environment) VALUES (?, ?, ?)",
                NODE, PROJECT, "dev");
        var details = json.createObjectNode();
        details.put("os", "linux").put("arch", "amd64").put("cpus", 2);
        details.putArray("toolchains");
        details.putArray("repositories");
        details.putArray("actions").add("middleware.ops.v1");
        // MySQL 不接受 H2 的 “? FORMAT JSON” 写法，直接传 JSON 字符串。
        jdbcTemplate.update("INSERT INTO node_job_capabilities (server_id, details_json) VALUES (?, ?)",
                NODE, details.toString());
    }

    private void login(long id) {
        var principal = new AuthenticatedUser(id, "user-" + id, "user", "approved", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }

    private String columnType(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private List<String> uniqueIndexes(String table) {
        return jdbcTemplate.queryForList("""
                SELECT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = ? AND non_unique = 0
                """, String.class, table);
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
