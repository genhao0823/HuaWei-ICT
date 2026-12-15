package cloide.server.module.coding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.GlobalExceptionHandler;
import cloide.server.module.gateway.ModelGatewayService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * H2（MySQL 模式）由 Flyway 执行编码任务相关真实迁移脚本，经 MockMvc 与服务层验证子任务继承、收窄、级联取消和查询。
 */
class CodingSubtaskTests {
    private static final long PROJECT = 2L, NODE = 4L, OTHER_NODE = 5L;
    private static final long USER = 1L, OWNER = 6L, OTHER = 7L;
    private static final long REMOTE = 88L;
    private static final String BASE_SHA = "a".repeat(40);
    private static final String OTHER_SHA = "c".repeat(40);
    private static final String TREE = "b".repeat(40);
    private static final String SNAPSHOT = "11111111-1111-1111-1111-111111111111";

    private final ObjectMapper json = new ObjectMapper();
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final UUID worker = UUID.randomUUID();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ModelGatewayService gateway;
    private CodingService service;
    private MockMvc mvc;
    @TempDir
    Path migrationDir;

    @BeforeEach
    void setUp() throws IOException {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        migrate(db);
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        gateway = mock(ModelGatewayService.class);
        when(gateway.attach(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
        var baselines = new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc));
        service = new CodingService(jdbc, access, json, Clock.systemUTC(), baselines, provider(gateway));
        when(access.principal()).thenReturn(new AuthenticatedUser(USER, "dev", "user", "approved", null, null));
        when(access.canRun(USER, PROJECT, NODE)).thenReturn(true);
        when(access.canRun(USER, PROJECT, OTHER_NODE)).thenReturn(true);
        when(access.canRun(OWNER, PROJECT, NODE)).thenReturn(true);
        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(access).requireOwner(anyLong());
        seedSnapshot();
        ObjectMapper web = new ObjectMapper().registerModule(new JavaTimeModule());
        web.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        web.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mvc = MockMvcBuilders.standaloneSetup(new CodingController(service))
                .setControllerAdvice(new GlobalExceptionHandler(60L))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(web))
                .build();
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void childInheritsParentModePlanBaselineAndSnapshot() throws Exception {
        JsonNode parent = postCreate(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "parent", "yolo", true, SNAPSHOT, null));
        String parentId = parent.path("taskId").asText();
        assertTrue(parent.path("parentTaskId").isNull());

        mvc.perform(post("/api/projects/{projectId}/coding-tasks", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(new CodingController.Create(
                                UUID.randomUUID(), NODE, null, null, "child", null, null, null,
                                UUID.fromString(parentId)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("yolo"))
                .andExpect(jsonPath("$.data.plan").value(true))
                .andExpect(jsonPath("$.data.repository").value("orders"))
                .andExpect(jsonPath("$.data.baseSha").value(BASE_SHA))
                .andExpect(jsonPath("$.data.snapshotId").value(SNAPSHOT))
                .andExpect(jsonPath("$.data.parentTaskId").value(parentId));

        CodingService.Task top = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "top", null, null, null, null));
        assertEquals("build", top.mode());
        assertFalse(top.plan());
        assertNull(top.parentTaskId());
    }

    @Test
    void narrowingFromYoloToGuardedToBuildAndPlanIsAllowed() {
        CodingService.Task yolo = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "root", "yolo", false, null, null));
        CodingService.Task guarded = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "guarded", "guarded", null, null,
                UUID.fromString(yolo.taskId())));
        assertEquals("guarded", guarded.mode());
        assertFalse(guarded.plan());
        CodingService.Task build = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "build", "build", null, null,
                UUID.fromString(guarded.taskId())));
        assertEquals("build", build.mode());
        CodingService.Task planned = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "plan", "build", true, null,
                UUID.fromString(yolo.taskId())));
        assertEquals("build", planned.mode());
        assertTrue(planned.plan());
        assertEquals(yolo.taskId(), planned.parentTaskId());
    }

    @Test
    void wideningPermissionsRejectedWithStructuredReason() throws Exception {
        CodingService.Task buildParent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "build-parent", "build", false, null, null));
        UUID buildParentId = UUID.fromString(buildParent.taskId());
        var guarded = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                new CodingController.Create(UUID.randomUUID(), NODE, null, null, "sub", "guarded", null, null,
                        buildParentId))));
        assertEquals(ErrorCode.FORBIDDEN, guarded.getErrorCode());
        var guardedData = assertInstanceOf(CodingService.PermissionNarrowing.class, guarded.getData());
        assertEquals("mode_wider_than_parent", guardedData.reason());
        assertEquals("build", guardedData.parentMode());
        assertEquals("guarded", guardedData.effectiveMode());
        assertFalse(guardedData.parentPlan());
        assertFalse(guardedData.effectivePlan());

        var yolo = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                new CodingController.Create(UUID.randomUUID(), NODE, null, null, "sub", "yolo", null, null,
                        buildParentId))));
        assertEquals(ErrorCode.FORBIDDEN, yolo.getErrorCode());
        assertEquals("mode_wider_than_parent",
                ((CodingService.PermissionNarrowing) yolo.getData()).reason());

        mvc.perform(post("/api/projects/{projectId}/coding-tasks", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(new CodingController.Create(
                                UUID.randomUUID(), NODE, null, null, "sub", "guarded", null, null,
                                buildParentId))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300))
                .andExpect(jsonPath("$.data.reason").value("mode_wider_than_parent"))
                .andExpect(jsonPath("$.data.parentMode").value("build"))
                .andExpect(jsonPath("$.data.effectiveMode").value("guarded"));

        CodingService.Task guardedParent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "guarded-parent", "guarded", false, null, null));
        var guardedToYolo = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                new CodingController.Create(UUID.randomUUID(), NODE, null, null, "sub", "yolo", null, null,
                        UUID.fromString(guardedParent.taskId())))));
        assertEquals(ErrorCode.FORBIDDEN, guardedToYolo.getErrorCode());
        assertEquals("mode_wider_than_parent",
                ((CodingService.PermissionNarrowing) guardedToYolo.getData()).reason());

        CodingService.Task planParent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "plan-parent", "yolo", true, null, null));
        var planWiden = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                new CodingController.Create(UUID.randomUUID(), NODE, null, null, "sub", "build", false, null,
                        UUID.fromString(planParent.taskId())))));
        assertEquals(ErrorCode.FORBIDDEN, planWiden.getErrorCode());
        var planData = assertInstanceOf(CodingService.PermissionNarrowing.class, planWiden.getData());
        assertEquals("plan_only_parent_forbids_write", planData.reason());
        assertEquals("yolo", planData.parentMode());
        assertTrue(planData.parentPlan());
        assertEquals("build", planData.effectiveMode());
        assertFalse(planData.effectivePlan());
    }

    @Test
    void onlyParentCreatorOrProjectOwnerMayCreateChild() {
        CodingService.Task parent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "parent", "build", false, null, null));
        UUID parentId = UUID.fromString(parent.taskId());
        when(access.principal()).thenReturn(new AuthenticatedUser(OTHER, "other", "user", "approved", null, null));
        when(access.canRun(OTHER, PROJECT, NODE)).thenReturn(true);
        var rejected = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                new CodingController.Create(UUID.randomUUID(), NODE, null, null, "sub", null, null, null,
                        parentId))));
        assertEquals(ErrorCode.FORBIDDEN, rejected.getErrorCode());
        assertEquals(1, taskCount());

        when(access.principal()).thenReturn(new AuthenticatedUser(OWNER, "owner", "user", "approved", null, null));
        doNothing().when(access).requireOwner(PROJECT);
        CodingService.Task owned = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "sub", null, null, null, parentId));
        assertEquals(parent.taskId(), owned.parentTaskId());
        assertEquals(2, taskCount());
    }

    @Test
    void terminalParentStatusesRejectChildCreation() {
        for (String status : List.of("ready_for_review", "cancelled", "failed", "uncertain", "cancelling")) {
            CodingService.Task parent = create(new CodingController.Create(
                    UUID.randomUUID(), NODE, "orders", BASE_SHA, "parent", "build", false, null, null));
            UUID parentId = UUID.fromString(parent.taskId());
            jdbc.update("UPDATE project_coding_tasks SET status=? WHERE task_id=?", status, parent.taskId());
            var rejected = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                    new CodingController.Create(UUID.randomUUID(), NODE, null, null, "sub", null, null, null,
                            parentId))));
            assertEquals(ErrorCode.RESOURCE_CONFLICT, rejected.getErrorCode());
            var gate = assertInstanceOf(CodingService.SubtaskGate.class, rejected.getData());
            assertEquals("parent_not_open", gate.reason());
            assertEquals(parent.taskId(), gate.parentTaskId());
            assertEquals(status, gate.parentStatus());
        }
    }

    @Test
    void targetNodeAndBaselineMismatchesAreRejected() {
        CodingService.Task parent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "parent", "build", false, null, null));
        UUID parentId = UUID.fromString(parent.taskId());

        var nodeMismatch = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                new CodingController.Create(UUID.randomUUID(), OTHER_NODE, null, null, "sub", null, null, null,
                        parentId))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, nodeMismatch.getErrorCode());
        assertEquals("parent_target_mismatch",
                ((CodingService.SubtaskGate) nodeMismatch.getData()).reason());

        var commitMismatch = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                new CodingController.Create(UUID.randomUUID(), NODE, "orders", OTHER_SHA, "sub", null, null, null,
                        parentId))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, commitMismatch.getErrorCode());
        assertEquals("parent_baseline_mismatch",
                ((CodingService.SubtaskGate) commitMismatch.getData()).reason());

        CodingService.Task snapshotParent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, null, null, "snap-parent", "build", false, SNAPSHOT, null));
        var snapshotMismatch = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                new CodingController.Create(UUID.randomUUID(), NODE, "orders", BASE_SHA, "sub", null, null, null,
                        UUID.fromString(snapshotParent.taskId())))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, snapshotMismatch.getErrorCode());
        assertEquals("parent_baseline_mismatch",
                ((CodingService.SubtaskGate) snapshotMismatch.getData()).reason());
    }

    @Test
    void nestedDepthAboveThreeIsRejected() {
        CodingService.Task root = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "root", "build", false, null, null));
        CodingService.Task depth1 = childOf(root);
        CodingService.Task depth2 = childOf(depth1);
        CodingService.Task depth3 = childOf(depth2);
        assertEquals(depth2.taskId(), depth3.parentTaskId());
        var rejected = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT,
                childBody(depth3))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, rejected.getErrorCode());
        var gate = assertInstanceOf(CodingService.SubtaskGate.class, rejected.getData());
        assertEquals("subtask_depth_exceeded", gate.reason());
        assertEquals(depth3.taskId(), gate.parentTaskId());
    }

    @Test
    void sameRequestIdReplaySucceedsButSwitchingParentConflicts() {
        CodingService.Task firstParent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "p1", "build", false, null, null));
        CodingService.Task secondParent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "p2", "build", false, null, null));
        UUID requestId = UUID.randomUUID();
        CodingController.Create body = new CodingController.Create(
                requestId, NODE, null, null, "sub", null, null, null, UUID.fromString(firstParent.taskId()));
        CodingService.Task saved = create(body);
        CodingService.Task replay = create(body);
        assertEquals(saved.taskId(), replay.taskId());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_coding_tasks WHERE request_id=?", Integer.class,
                requestId.toString()));

        CodingController.Create switched = new CodingController.Create(
                requestId, NODE, null, null, "sub", null, null, null, UUID.fromString(secondParent.taskId()));
        var conflict = assertThrows(BusinessException.class, () -> commit(() -> service.create(PROJECT, switched)));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, conflict.getErrorCode());
    }

    @Test
    void cancellingParentCascadesMultiLevelAndRevokesLeases() {
        CodingService.Task root = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "root", "build", false, null, null));
        CodingService.Task queuedChild = childOf(root);
        CodingService.Task runningChild = childOf(root);
        CodingService.Task approvalGrandchild = childOf(runningChild);
        CodingService.Task queuedGreatGrandchild = childOf(queuedChild);
        jdbc.update("UPDATE project_coding_tasks SET status='running' WHERE task_id=?", root.taskId());
        jdbc.update("UPDATE project_coding_tasks SET status='running' WHERE task_id=?", runningChild.taskId());
        jdbc.update("UPDATE project_coding_tasks SET status='awaiting_approval' WHERE task_id=?",
                approvalGrandchild.taskId());

        CodingService.Task cancelled = commit(() -> service.cancel(PROJECT, UUID.fromString(root.taskId())));
        assertEquals("cancelling", cancelled.status());
        assertEquals("cancelled", taskStatus(queuedChild));
        assertEquals("cancelling", taskStatus(runningChild));
        assertEquals("cancelling", taskStatus(approvalGrandchild));
        assertEquals("cancelled", taskStatus(queuedGreatGrandchild));

        verify(gateway).revokeTask(root.taskId(), "cancelled");
        verify(gateway).revokeTask(queuedChild.taskId(), "parent_cancelled");
        verify(gateway).revokeTask(runningChild.taskId(), "parent_cancelled");
        verify(gateway).revokeTask(approvalGrandchild.taskId(), "parent_cancelled");
        verify(gateway).revokeTask(queuedGreatGrandchild.taskId(), "parent_cancelled");
    }

    @Test
    void pollConvergesQueuedAndRunningSubtasksWhenAncestorCancelled() {
        CodingService.Task root = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "root", "build", false, null, null));
        CodingService.Task queuedChild = childOf(root);
        jdbc.update("UPDATE project_coding_tasks SET status='cancelled' WHERE task_id=?", root.taskId());
        Map<String, Object> claim = poll(null);
        assertEquals("idle", claim.get("action"));
        assertEquals("cancelled", taskStatus(queuedChild));
        verify(gateway).revokeTask(queuedChild.taskId(), "parent_cancelled");

        CodingService.Task root2 = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "root2", "build", false, null, null));
        CodingService.Task runningChild = childOf(root2);
        jdbc.update("UPDATE project_coding_tasks SET status='cancelling' WHERE task_id=?", root2.taskId());
        jdbc.update("""
                UPDATE project_coding_tasks SET status='running',worker_id=?,last_seen=CURRENT_TIMESTAMP(6),last_seq=3
                WHERE task_id=?
                """, worker.toString(), runningChild.taskId());
        Map<String, Object> renew = poll(UUID.fromString(runningChild.taskId()));
        assertEquals("cancel", renew.get("action"));
        assertEquals(false, renew.get("revoked"));
        assertEquals(3, renew.get("lastSeq"));
        assertEquals("cancelling", taskStatus(runningChild));
        verify(gateway).revokeTask(runningChild.taskId(), "parent_cancelled");
    }

    @Test
    void subtasksEndpointListsDirectChildrenAndRejectsMissingParent() throws Exception {
        CodingService.Task parent = create(new CodingController.Create(
                UUID.randomUUID(), NODE, "orders", BASE_SHA, "parent", "build", false, null, null));
        CodingService.Task childA = childOf(parent);
        CodingService.Task childB = childOf(parent);
        CodingService.Task grandchild = childOf(childA);

        MvcResult result = mvc.perform(get("/api/projects/{projectId}/coding-tasks/{taskId}/subtasks",
                        PROJECT, parent.taskId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        JsonNode data = json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        List<String> ids = new ArrayList<>();
        for (JsonNode item : data) ids.add(item.path("taskId").asText());
        List<String> expected = jdbc.queryForList("""
                SELECT task_id FROM project_coding_tasks
                WHERE project_id=? AND parent_task_id=? ORDER BY created_at ASC,task_id ASC
                """, String.class, PROJECT, parent.taskId());
        assertEquals(expected, ids);
        assertEquals(2, ids.size());
        assertTrue(ids.contains(childA.taskId()));
        assertTrue(ids.contains(childB.taskId()));
        assertFalse(ids.contains(grandchild.taskId()));
        assertEquals(parent.taskId(), data.get(0).path("parentTaskId").asText());

        mvc.perform(get("/api/projects/{projectId}/coding-tasks/{taskId}/subtasks", PROJECT, UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));
    }

    private JsonNode postCreate(CodingController.Create body) throws Exception {
        MvcResult result = mvc.perform(post("/api/projects/{projectId}/coding-tasks", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private CodingService.Task create(CodingController.Create body) {
        return commit(() -> service.create(PROJECT, body));
    }

    private CodingService.Task childOf(CodingService.Task parent) {
        return create(childBody(parent));
    }

    private CodingController.Create childBody(CodingService.Task parent) {
        return new CodingController.Create(UUID.randomUUID(), NODE, null, null, "sub", null, null, null,
                UUID.fromString(parent.taskId()));
    }

    private Map<String, Object> poll(UUID taskId) {
        return commit(() -> service.poll(NODE, new CodingNodeController.Poll(worker, PROJECT, "orders", taskId)));
    }

    private String taskStatus(CodingService.Task task) {
        return service.get(PROJECT, UUID.fromString(task.taskId())).status();
    }

    private int taskCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks WHERE project_id=?",
                Integer.class, PROJECT);
    }

    private <T> T commit(Supplier<T> call) {
        return tx.execute(status -> call.get());
    }

    private void seedSnapshot() {
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, generation, active, linked_by)
                VALUES (?,?, 'acme', 'orders', 'main', 17, 1, 1, 5)
                """, PROJECT, REMOTE);
        jdbc.update("""
                INSERT INTO source_snapshots
                  (snapshot_id, project_id, remote_id, ref, commit_sha, tree_sha, binding_generation, policy_version, resolved_at, created_by)
                VALUES (?,?,?,'refs/heads/main',?,?,1,1,CURRENT_TIMESTAMP(6),5)
                """, SNAPSHOT, PROJECT, REMOTE, BASE_SHA, TREE);
        jdbc.update("""
                INSERT INTO source_syncs
                  (sync_id, project_id, repository_id, snapshot_id, server_id, created_by, binding_generation,
                   commit_sha, tree_sha, status, deadline, created_at, updated_at)
                VALUES (?,?,?,?,?,5,1,?,?,?,'2099-01-01 00:00:00',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), PROJECT, REMOTE, SNAPSHOT, NODE, BASE_SHA, TREE, "ready");
    }

    private void migrate(JdbcDataSource db) throws IOException {
        // 历史迁移包含 MySQL 专属语法，H2 只执行本专题相关脚本；复制到临时目录后交给 Flyway 按版本顺序执行。
        for (String name : List.of(
                "V43__project_coding_tasks.sql",
                "V44__project_github_repositories.sql",
                "V51__repository_source_identity.sql",
                "V53__source_syncs.sql",
                "V55__coding_snapshot_baselines.sql",
                "V87__server_drains.sql",
                "V94__coding_approval_expiry.sql",
                "V111__coding_task_parent.sql")) {
            try (var in = new ClassPathResource("db/migration/" + name).getInputStream()) {
                Files.copy(in, migrationDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        String location = "filesystem:" + migrationDir.toAbsolutePath().toString().replace('\\', '/');
        Flyway.configure().dataSource(db).locations(location).load().migrate();
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getObject(Object... args) { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
        };
    }
}
