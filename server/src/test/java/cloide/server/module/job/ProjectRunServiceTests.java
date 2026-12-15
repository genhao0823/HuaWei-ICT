package cloide.server.module.job;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.websocket.AgentConnectionRegistry;
import cloide.server.websocket.AgentMessage;
import cloide.server.websocket.AgentWebSocketSession;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.WebSocketSession;

class ProjectRunServiceTests {
    private static final long PROJECT = 2L, USER = 3L, NODE = 4L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-12T10:00:00Z"), ZoneOffset.UTC);
    private final RunRequest request = new RunRequest(NODE, "orders", "0".repeat(40), UUID.randomUUID(), null);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private ProjectRunService service;
    private TransactionTemplate tx;

    @BeforeEach
    void open() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V52__project_runs_sweep_index.sql"),
                new ClassPathResource("db/migration/V54__snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V64__project_runs_cancel_reason.sql"),
                new ClassPathResource("db/migration/V72__project_run_steps.sql"),
                new ClassPathResource("db/migration/V73__project_run_events.sql"),
                new ClassPathResource("db/migration/V74__project_run_frozen_request.sql"),
                new ClassPathResource("db/migration/V75__node_dispatch_leases.sql"),
                new ClassPathResource("db/migration/V76__project_run_environment.sql"),
                new ClassPathResource("db/migration/V87__server_drains.sql"),
                new ClassPathResource("db/migration/V88__project_job_quotas.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE project_nodes (
                  server_id BIGINT PRIMARY KEY, project_id BIGINT NOT NULL, environment VARCHAR(20) NOT NULL)
                """);
        jdbc.update("INSERT INTO project_nodes VALUES (?,?, 'test')", NODE, PROJECT);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        service = new ProjectRunService(new ProjectRunStore(jdbc), access,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), clock,
                new DefaultListableBeanFactory().getBeanProvider(RunWakeupEvents.class));
        when(access.canRun(USER, PROJECT, NODE)).thenReturn(true);
        login(USER);
    }

    /** 让替身返回当前登录用户；取消作业要拿它和作业发起人比较。 */
    private void login(long userId) {
        when(access.principal()).thenReturn(
                new cloide.server.security.AuthenticatedUser(userId, "user-" + userId, "user", "approved", null, null));
    }

    @org.junit.jupiter.api.AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    private <T> T committed(Supplier<T> action) {
        return tx.execute(ignored -> action.get());
    }

    private String enqueue() {
        return committed(() -> service.create(PROJECT, USER, request)).jobId();
    }

    @Test
    void duplicateRequestsAndLostDispatchUseTheSameImmutableJob() {
        String id = enqueue();
        assertEquals(id, enqueue());
        assertEquals(1, service.list(PROJECT).size());
        RunRequest different = new RunRequest(NODE, "other", request.commitSha(), request.requestId(), null);
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> committed(() -> service.create(PROJECT, USER, different))).getErrorCode());
        var first = committed(() -> service.next(NODE)).orElseThrow();
        assertEquals(id, first.payload().get("job_id"));
        assertEquals(first, committed(() -> service.next(NODE)).orElseThrow());
        assertEquals("dispatched", service.read(PROJECT, id).status());
    }

    @Test
    void duplicateResultAfterLostAckOnlyReconfirmsTheCommittedReport() {
        String id = enqueue();
        committed(() -> service.next(NODE));
        service.accepted(NODE, id);
        service.log(NODE, id, 1, "test started");
        service.log(NODE, id, 1, "test started");
        assertEquals(List.of(new ProjectRunStore.LogLine(1, "test started")), service.logs(PROJECT, id, 0));
        assertTrue(service.logs(PROJECT, id, 1).isEmpty());
        tx.executeWithoutResult(ignored -> service.finish(NODE, id, "succeeded", 0, "1 passed"));
        tx.executeWithoutResult(ignored -> service.finish(NODE, id, "succeeded", 0, "1 passed"));
        assertTrue(service.next(NODE).isEmpty());
        assertEquals("1 passed", service.read(PROJECT, id).output());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> service.finish(NODE, id, "failed", 1, "different")).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> service.finish(100L, id, "succeeded", 0, "1 passed")).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> service.read(200L, id)).getErrorCode());
    }

    @Test
    void revocationCancelsUnsentWorkAndAsksTheNodeAboutWorkAlreadySent() {
        String id = enqueue();
        when(access.canRun(USER, PROJECT, NODE)).thenReturn(false);
        assertTrue(committed(() -> service.next(NODE)).isEmpty());
        assertEquals("cancelled", service.read(PROJECT, id).status());
        // 后端审计 #18：因发起人失去派发权限而取消的作业记录原因。
        assertEquals("authorization_revoked", service.read(PROJECT, id).cancelReason());
        var second = new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null);
        var dispatched = committed(() -> service.create(PROJECT, USER, second));
        when(access.canRun(USER, PROJECT, NODE)).thenReturn(true);
        assertEquals("job.execute", committed(() -> service.next(NODE)).orElseThrow().type());
        when(access.canRun(USER, PROJECT, NODE)).thenReturn(false);
        assertEquals("job.cancel", committed(() -> service.next(NODE)).orElseThrow().type());
        assertEquals("cancelling", service.read(PROJECT, dispatched.jobId()).status());
        assertEquals("authorization_revoked", service.read(PROJECT, dispatched.jobId()).cancelReason());
        service.finish(NODE, dispatched.jobId(), "succeeded", 0, "completed before cancellation");
        assertEquals("succeeded", service.read(PROJECT, dispatched.jobId()).status());
    }

    @Test
    void cancellationBeforeDispatchAndExpiredQueueNeverStartAProcess() {
        String id = enqueue();
        assertEquals("cancelled", committed(() -> service.cancel(PROJECT, id)).status());
        // 用户取消的作业不带服务端的取消原因。
        assertNull(service.read(PROJECT, id).cancelReason());
        assertTrue(committed(() -> service.next(NODE)).isEmpty());
        var next = new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null);
        String expired = committed(() -> service.create(PROJECT, USER, next)).jobId();
        backdate(expired, LocalDateTime.now(clock).minusMinutes(31));
        assertTrue(committed(() -> service.next(NODE)).isEmpty());
        assertEquals("cancelled", service.read(PROJECT, expired).status());
        // 节点来取作业时发现过了截止时间：与超时扫描同一个原因。
        assertEquals("deadline_exceeded", service.read(PROJECT, expired).cancelReason());
    }

    /** 后端审计 #18 场景一：节点一直不来取作业，超时扫描在截止时间后直接取消排队作业并记录原因。 */
    @Test
    void staleQueuedRunsAreCancelledByTheSweepWithoutTheNodeComingBack() {
        String expired = enqueue();
        // 卡片是把时钟拨快 3 小时；这里用固定时钟，改为把创建时间拨回 3 小时。
        backdate(expired, LocalDateTime.now(clock).minusHours(3));
        String fresh = enqueueOther();

        service.expireStaleRuns();

        var run = service.read(PROJECT, expired);
        assertEquals("cancelled", run.status());
        assertEquals("deadline_exceeded", run.cancelReason());
        // 队首取消之后，排在后面的作业照常派发，不会跟着卡 30 分钟。
        assertEquals("job.execute", committed(() -> service.next(NODE)).orElseThrow().type());
        assertEquals(fresh, service.read(PROJECT, fresh).jobId());
        assertEquals("dispatched", service.read(PROJECT, fresh).status());
        assertNull(service.read(PROJECT, fresh).cancelReason());
    }

    /** 还没到截止时间的排队作业不会被扫描动到，留给节点来取。 */
    @Test
    void queuedRunsBeforeTheDeadlineAreLeftAloneByTheSweep() {
        String id = enqueue();
        backdate(id, LocalDateTime.now(clock).minusMinutes(29));

        service.expireStaleRuns();

        assertEquals("queued", service.read(PROJECT, id).status());
        assertNull(service.read(PROJECT, id).cancelReason());
    }

    /** 已在取消中的作业保留原来的原因：用户发起的取消不会在截止后被改写成服务端原因。 */
    @Test
    void cancellingJobKeepsItsReasonWhenTheDeadlinePassesLater() {
        String id = enqueue();
        committed(() -> service.next(NODE));
        assertEquals("cancelling", committed(() -> service.cancel(PROJECT, id)).status());
        backdate(id, LocalDateTime.now(clock).minusMinutes(31));

        assertEquals("job.cancel", committed(() -> service.next(NODE)).orElseThrow().type());

        var run = service.read(PROJECT, id);
        assertEquals("cancelling", run.status());
        assertNull(run.cancelReason());
    }

    /** 后端审计 #12：不是发起人的开发者取消作业时必须通过项目负责人校验，校验不过返回 403，作业不变。 */
    @Test
    void cancellingSomeoneElsesJobRequiresProjectOwner() {
        String id = enqueue();
        login(5L);
        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(access).requireOwner(PROJECT);

        assertEquals(ErrorCode.FORBIDDEN, assertThrows(BusinessException.class,
                () -> committed(() -> service.cancel(PROJECT, id))).getErrorCode());
        assertEquals("queued", service.read(PROJECT, id).status());
        verify(access).requireOwner(PROJECT);
    }

    /** 后端审计 #12：发起人取消自己的作业不触发负责人校验，其它成员取消时才走这项校验。 */
    @Test
    void creatorCancelsWithoutOwnerCheckAndOthersGoThroughIt() {
        String id = enqueue();
        assertEquals("cancelled", committed(() -> service.cancel(PROJECT, id)).status());
        verify(access, never()).requireOwner(anyLong());

        String other = enqueueOther();
        login(5L);
        assertEquals("cancelled", committed(() -> service.cancel(PROJECT, other)).status());
        verify(access).requireOwner(PROJECT);
    }

    private String enqueueOther() {
        login(USER);
        var second = new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null);
        return committed(() -> service.create(PROJECT, USER, second)).jobId();
    }

    @Test
    void staleActiveRunsFallBackToUncertainAndNodeReceiptReconciles() {
        String id = enqueue();
        committed(() -> service.next(NODE));
        service.accepted(NODE, id);
        // 创建时间回拨越过 35 分钟宽限（30 分钟 deadline + 5 分钟）：活跃作业落 uncertain 终态，
        // 节点永久离线时这是唯一收敛路径（next() 依赖活会话）。
        backdate(id, LocalDateTime.now(clock).minusMinutes(36));
        service.expireStaleRuns();
        assertEquals("uncertain", service.read(PROJECT, id).status());
        // uncertain 是终态：不再阻塞节点的串行队列。
        assertTrue(committed(() -> service.next(NODE)).isEmpty());
        // 节点回归后的真实回执覆盖核实。
        service.finish(NODE, id, "succeeded", 0, "late but true");
        assertEquals("succeeded", service.read(PROJECT, id).status());
        assertEquals("late but true", service.read(PROJECT, id).output());
        assertEquals(List.of("queued", "dispatched", "running", "uncertain", "succeeded"), kinds(id));
    }

    @Test
    void freshActiveRunsAreNotSwept() {
        String id = enqueue();
        committed(() -> service.next(NODE));
        service.expireStaleRuns();
        assertEquals("dispatched", service.read(PROJECT, id).status());
    }

    @Test
    void lostAckCanReplayThroughANewAuthenticatedConnection() throws IOException {
        String id = enqueue();
        var json = new ObjectMapper();
        var connections = new AgentConnectionRegistry();
        var channel = new AgentJobChannel(service, connections, json, clock);
        var socket = mock(WebSocketSession.class);
        when(socket.isOpen()).thenReturn(true);
        when(socket.getId()).thenReturn("first");
        var first = new AgentWebSocketSession(socket, clock);
        first.authenticate(NODE, LocalDateTime.now(clock));
        connections.replace(first);
        var ready = new AgentMessage("job.ready", null, null, json.createObjectNode().put("protocol_version", 1));
        channel.handle(first, ready);
        var result = new AgentMessage("job.result", null, null, json.createObjectNode().put("job_id", id)
                .put("status", "succeeded").put("exit_code", 0).put("output", "done"));
        doThrow(new IOException("closed after commit")).when(socket).sendMessage(any());
        assertThrows(IOException.class, () -> channel.handle(first, result));
        var nextSocket = mock(WebSocketSession.class);
        when(nextSocket.isOpen()).thenReturn(true);
        when(nextSocket.getId()).thenReturn("next");
        var reconnected = new AgentWebSocketSession(nextSocket, clock);
        reconnected.authenticate(NODE, LocalDateTime.now(clock));
        connections.replace(reconnected);
        assertThrows(BusinessException.class, () -> channel.handle(first, result));
        channel.handle(reconnected, ready);
        channel.handle(reconnected, result);
        verify(nextSocket).sendMessage(argThat(frame -> frame.getPayload().toString().contains("job.result.ack")));
        assertEquals("done", service.read(PROJECT, id).output());
    }

    @Test
    void stepsKeepTheFirstFactAndCloseAfterATerminalResult() {
        String id = enqueue();
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> service.step(NODE, id, "run", "started", "")).getErrorCode());
        assertTrue(service.steps(PROJECT, id).isEmpty());
        committed(() -> service.next(NODE));
        service.step(NODE, id, "run", "started", "");
        service.step(NODE, id, "run", "started", "");
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> service.step(NODE, id, "run", "effect", "")).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> service.step(NODE, id, "run", "started", "secret-value")).getErrorCode());
        service.step(NODE, id, "test", "effect", "output");
        var steps = service.steps(PROJECT, id);
        assertEquals(2, steps.size());
        assertEquals("run", steps.get(0).stepKey());
        assertEquals("started", steps.get(0).phase());
        assertEquals("", steps.get(0).detail());
        assertEquals("test", steps.get(1).stepKey());
        var second = new RunRequest(NODE, "orders", "b".repeat(40), UUID.randomUUID(), null);
        String queued = committed(() -> service.create(PROJECT, USER, second)).jobId();
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> service.step(NODE, queued, "run", "started", "")).getErrorCode());
        assertTrue(service.steps(PROJECT, queued).isEmpty());
        tx.executeWithoutResult(ignored -> service.finish(NODE, id, "succeeded", 0, "1 passed"));
        service.step(NODE, id, "run", "started", "");
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> service.step(NODE, id, "cleanup", "effect", "done")).getErrorCode());
        assertEquals(2, service.steps(PROJECT, id).size());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> service.step(100L, id, "run", "started", "")).getErrorCode());
    }

    @Test
    void stepListStopsAtThirtyTwoEvenAfterTheRunBecomesUncertain() {
        String id = enqueue();
        committed(() -> service.next(NODE));
        for (int n = 1; n <= 31; n++) {
            service.step(NODE, id, "s" + n, "effect", "done");
        }
        jdbc.update("UPDATE project_runs SET status = 'uncertain' WHERE job_id = ?", id);
        service.step(NODE, id, "s32", "effect", "done");
        assertEquals(32, service.steps(PROJECT, id).size());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> service.step(NODE, id, "s33", "effect", "done")).getErrorCode());
        assertEquals(32, jdbc.queryForObject("SELECT COUNT(*) FROM project_run_steps WHERE job_id = ?", Integer.class, id));
    }

    @Test
    void statusEventCommitsWithTheRunAndAReplayDoesNotAddAnother() {
        String rolled = tx.execute(status -> {
            String id = service.create(PROJECT, USER, request).jobId();
            status.setRollbackOnly();
            return id;
        });
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs WHERE job_id = ?", Integer.class, rolled));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_run_events WHERE job_id = ?", Integer.class, rolled));

        String id = enqueue();
        assertEquals(List.of("queued"), kinds(id));
        committed(() -> service.create(PROJECT, USER, request));
        assertEquals(List.of("queued"), kinds(id));
        committed(() -> service.next(NODE));
        service.accepted(NODE, id);
        service.finish(NODE, id, "succeeded", 0, "ok");
        service.finish(NODE, id, "succeeded", 0, "ok");
        assertEquals(List.of("queued", "dispatched", "running", "succeeded"), kinds(id));
        assertEquals("", service.events(PROJECT, id).get(3).detail());

        String swept = enqueueOther();
        backdate(swept, LocalDateTime.now(clock).minusHours(3));
        tx.executeWithoutResult(status -> {
            service.expireStaleRuns();
            status.setRollbackOnly();
        });
        assertEquals("queued", service.read(PROJECT, swept).status());
        assertEquals(List.of("queued"), kinds(swept));
        service.expireStaleRuns();
        service.expireStaleRuns();
        assertEquals(List.of("queued", "cancelled"), kinds(swept));
        assertEquals("deadline_exceeded", service.events(PROJECT, swept).get(1).detail());
    }

    @Test
    void createFreezesTheActionVersionDigestAndDeadline() {
        ProjectRun created = committed(() -> service.create(PROJECT, USER, request));
        assertEquals(1, created.actionVersion());
        assertEquals(ProjectRun.digest(request), created.parameterDigest());
        assertEquals(64, created.parameterDigest().length());
        assertEquals(created.createdAt().plusMinutes(30), created.deadlineAt());
        assertEquals("test", created.environment());
        var sameParameters = new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null);
        assertEquals(created.parameterDigest(), ProjectRun.digest(sameParameters));
        ProjectRun replay = committed(() -> service.create(PROJECT, USER, request));
        assertEquals(created.parameterDigest(), replay.parameterDigest());
        assertEquals(created.deadlineAt(), replay.deadlineAt());
        assertEquals("test", replay.environment());

        jdbc.update("UPDATE project_runs SET created_at = ? WHERE job_id = ?",
                LocalDateTime.now(clock).minusHours(3), created.jobId());
        service.expireStaleRuns();
        assertEquals("queued", service.read(PROJECT, created.jobId()).status());

        jdbc.update("UPDATE project_runs SET deadline_at = ? WHERE job_id = ?",
                LocalDateTime.now(clock).minusMinutes(1), created.jobId());
        service.expireStaleRuns();
        assertEquals("cancelled", service.read(PROJECT, created.jobId()).status());
        assertEquals("deadline_exceeded", service.read(PROJECT, created.jobId()).cancelReason());
        assertEquals("deadline_exceeded", service.events(PROJECT, created.jobId()).get(1).detail());
    }

    @Test
    void anotherInstanceWaitsUntilTheDispatchLeaseExpires() {
        var moving = new MutableClock(Instant.parse("2026-11-12T10:00:00Z"));
        ProjectRunService first = serviceWith(moving);
        ProjectRunService second = serviceWith(moving);
        String id = tx.execute(status -> first.create(PROJECT, USER, request).jobId());
        assertEquals("job.execute", tx.execute(status -> first.next(NODE)).orElseThrow().type());
        assertTrue(tx.execute(status -> second.next(NODE)).isEmpty());
        assertEquals("dispatched", service.read(PROJECT, id).status());
        moving.set(moving.instant().plusSeconds(31));
        assertEquals(id, tx.execute(status -> second.next(NODE)).orElseThrow().payload().get("job_id"));
        assertEquals(List.of("queued", "dispatched"), kinds(id));
    }

    @Test
    void sameEnvironmentRunsOneJobAtATimeAndOtherEnvironmentsDoNotWait() {
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id, request_id, project_id, created_by, server_id, repository, commit_sha, status, created_at)
                VALUES (?, ?, ?, ?, 9, 'orders', ?, 'dispatched', ?)
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), PROJECT, USER,
                "d".repeat(40), LocalDateTime.now(clock));
        String first = enqueue();
        var executing = committed(() -> service.next(NODE)).orElseThrow();
        assertEquals(first, executing.payload().get("job_id"));
        assertFalse(executing.payload().containsKey("environment"));

        long same = 5L;
        long otherEnvironment = 6L;
        jdbc.update("INSERT INTO project_nodes VALUES (?,?, 'test'), (?,?, 'dev')",
                same, PROJECT, otherEnvironment, PROJECT);
        when(access.canRun(USER, PROJECT, same)).thenReturn(true);
        when(access.canRun(USER, PROJECT, otherEnvironment)).thenReturn(true);
        String second = committed(() -> service.create(PROJECT, USER,
                new RunRequest(same, "orders", "b".repeat(40), UUID.randomUUID(), null))).jobId();
        assertEquals("test", service.read(PROJECT, second).environment());
        assertTrue(committed(() -> service.next(same)).isEmpty());
        String third = committed(() -> service.create(PROJECT, USER,
                new RunRequest(otherEnvironment, "orders", "c".repeat(40), UUID.randomUUID(), null))).jobId();
        assertEquals("dev", service.read(PROJECT, third).environment());
        assertEquals(third, committed(() -> service.next(otherEnvironment)).orElseThrow().payload().get("job_id"));
        tx.executeWithoutResult(status -> service.finish(NODE, first, "succeeded", 0, "ok"));
        assertEquals(second, committed(() -> service.next(same)).orElseThrow().payload().get("job_id"));
    }

    @Test
    void defaultQuotaCapsOpenRunsAndReplayStillReturnsTheExistingJob() {
        JobQuota initial = service.quota(PROJECT, "test");
        assertEquals(ProjectRun.OPEN_QUOTA, initial.maxOpen());
        assertEquals(0, initial.open());
        assertEquals("default", initial.source());
        assertNull(initial.updatedBy());
        assertNull(initial.updatedAt());

        String id = enqueue();
        for (int n = 1; n < ProjectRun.OPEN_QUOTA; n++) {
            String queued = committed(() -> service.create(PROJECT, USER,
                    new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null))).jobId();
            assertNotNull(queued);
        }
        assertEquals(ProjectRun.OPEN_QUOTA, service.quota(PROJECT, "test").open());
        assertEquals(ErrorCode.JOB_QUOTA_REACHED, assertThrows(BusinessException.class,
                () -> committed(() -> service.create(PROJECT, USER,
                        new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null))))
                .getErrorCode());
        assertEquals(id, committed(() -> service.create(PROJECT, USER, request)).jobId());
        assertEquals(ProjectRun.OPEN_QUOTA, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
    }

    @Test
    void customQuotaPerEnvironmentAppliesImmediatelyAndLoweringKeepsQueuedJobs() {
        long dev = 6L;
        jdbc.update("INSERT INTO project_nodes VALUES (?,?, 'dev')", dev, PROJECT);
        when(access.canRun(USER, PROJECT, dev)).thenReturn(true);
        String first = enqueue();
        String second = committed(() -> service.create(PROJECT, USER,
                new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null))).jobId();

        JobQuota lowered = committed(() -> service.setQuota(PROJECT, 7L, "test", 1));
        assertEquals(1, lowered.maxOpen());
        assertEquals(2, lowered.open());
        assertEquals("custom", lowered.source());
        assertEquals(7L, lowered.updatedBy());
        assertEquals(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).atOffset(ZoneOffset.UTC),
                lowered.updatedAt());
        assertEquals("queued", service.read(PROJECT, first).status());
        assertEquals("queued", service.read(PROJECT, second).status());
        assertEquals(ErrorCode.JOB_QUOTA_REACHED, assertThrows(BusinessException.class,
                () -> committed(() -> service.create(PROJECT, USER,
                        new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null))))
                .getErrorCode());

        JobQuota unchanged = committed(() -> service.setQuota(PROJECT, 8L, "test", 1));
        assertEquals(7L, unchanged.updatedBy());
        assertEquals(lowered.updatedAt(), unchanged.updatedAt());

        // 另一个环境不计入这个环境的配额。
        String otherEnvironment = committed(() -> service.create(PROJECT, USER,
                new RunRequest(dev, "orders", request.commitSha(), UUID.randomUUID(), null))).jobId();
        assertNotNull(otherEnvironment);
        assertEquals(1, service.quota(PROJECT, "dev").open());
        assertEquals(ProjectRun.OPEN_QUOTA, service.quota(PROJECT, "dev").maxOpen());

        committed(() -> service.cancel(PROJECT, first));
        committed(() -> service.cancel(PROJECT, second));
        String next = committed(() -> service.create(PROJECT, USER,
                new RunRequest(NODE, "orders", request.commitSha(), UUID.randomUUID(), null))).jobId();
        assertNotNull(next);
        assertEquals(1, service.quota(PROJECT, "test").open());
    }

    @Test
    void quotaRequiresAKnownEnvironmentAndValidLimit() {
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> service.quota(PROJECT, "staging")).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> committed(() -> service.setQuota(PROJECT, USER, "test", 0))).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> committed(() -> service.setQuota(PROJECT, USER, "test", ProjectRun.MAX_QUOTA + 1)))
                .getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> committed(() -> service.setQuota(PROJECT, USER, "staging", 2))).getErrorCode());
    }

    @Test void drainingNodeCancelsAQueuedJobAndKeepsRedispatchingOneAlreadyStarted() {
        String waiting = enqueue();
        drain(NODE);
        assertTrue(committed(() -> service.next(NODE)).isEmpty());
        assertEquals("cancelled", service.read(PROJECT, waiting).status());
        assertEquals("node_draining", service.read(PROJECT, waiting).cancelReason());
        jdbc.update("DELETE FROM server_drains WHERE server_id=?", NODE);
        String started = committed(() -> service.create(PROJECT, USER,
                new RunRequest(NODE, "orders", "1".repeat(40), UUID.randomUUID(), null)).jobId());
        assertEquals("job.execute", committed(() -> service.next(NODE)).orElseThrow().type());
        drain(NODE);
        var again = committed(() -> service.next(NODE)).orElseThrow();
        assertEquals("job.execute", again.type());
        assertEquals(started, again.payload().get("job_id"));
        assertEquals("dispatched", service.read(PROJECT, started).status());
    }

    private void drain(long server) {
        jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (?,?,?)",
                server, USER, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    private ProjectRunService serviceWith(Clock clock) {
        return new ProjectRunService(new ProjectRunStore(jdbc), access,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), clock,
                new DefaultListableBeanFactory().getBeanProvider(RunWakeupEvents.class));
    }

    private void backdate(String jobId, LocalDateTime createdAt) {
        jdbc.update("UPDATE project_runs SET created_at = ?, deadline_at = ? WHERE job_id = ?",
                createdAt, createdAt.plusMinutes(30), jobId);
    }

    private List<String> kinds(String jobId) {
        return service.events(PROJECT, jobId).stream().map(ProjectRunStore.RunEvent::kind).toList();
    }

    private static final class MutableClock extends Clock {
        private volatile Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
