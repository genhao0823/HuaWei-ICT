package cloide.server.module.stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cloide.server.common.GlobalExceptionHandler;
import cloide.server.common.sse.ProjectEventStreamManager;
import cloide.server.common.sse.SseCursor;
import cloide.server.config.AppProperties;
import cloide.server.module.auth.entity.UserEntity;
import cloide.server.module.auth.mapper.UserMapper;
import cloide.server.module.coding.CodingController;
import cloide.server.module.coding.CodingService;
import cloide.server.module.job.ProjectRunController;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.release.ArtifactService;
import cloide.server.module.release.ReleaseController;
import cloide.server.module.release.ReleaseService;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.security.AuthenticatedUser;
import cloide.server.security.JwtTokenService;
import cloide.server.security.SecurityConfig;
import cloide.server.security.SecurityErrorHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.AsyncEvent;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 三类项目事件的实际 Servlet 异步分派、完整安全链和 H2 共享事实源回归。
 *
 * <p>测试不使用测试事务：调度线程必须用独立连接读到已经提交的状态与事件。
 * 普通流由测试主动结束；只有 maxDurationCompletionAllowsCursorReconnect 等待真实的
 * 两秒总时限，避免其它用例因主机短暂停顿意外重连。
 */
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = ProjectEventStreamTests.TestApplication.class, properties = {
        "spring.flyway.enabled=false",
        "cloide.sse.max-concurrent=2",
        "cloide.sse.max-per-user=1",
        "cloide.sse.poll-interval-ms=25",
        "cloide.sse.heartbeat-interval-seconds=1",
        "cloide.sse.max-duration-seconds=2"
})
@Timeout(20)
class ProjectEventStreamTests {
    private static final long PROJECT = 50L;
    private static final long DEVELOPER = 1L;
    private static final long OTHER_MEMBER = 2L;
    private static final long OWNER = 6L;
    private static final long OUTSIDER = 7L;
    private static final long PENDING = 8L;
    private static final long NODE = 4L;
    private static final String AUTHORIZATION = "Authorization";
    private static final String LAST_EVENT_ID = "Last-Event-ID";
    private static final LocalDateTime T0 = LocalDateTime.parse("2026-12-01T10:00:00");
    private static final String SHA = "a".repeat(40);

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate tx;
    @Autowired private ProjectRunService runService;
    @Autowired private ObjectMapper json;
    @MockitoBean private JwtTokenService jwt;
    @MockitoBean private UserMapper users;
    @MockitoBean private SourceBaselineService baselines;
    @MockitoBean private ArtifactService artifacts;
    @MockitoSpyBean private ProjectRunController runController;
    @MockitoSpyBean private CodingController codingController;
    @MockitoSpyBean private ReleaseController releaseController;

    private final List<ActiveStream> active = new ArrayList<>();
    private final ThreadLocal<SseEmitter> openedEmitter = new ThreadLocal<>();

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableTransactionManagement
    @EnableConfigurationProperties(AppProperties.class)
    @ComponentScan(basePackages = "cloide.server.module.job", useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "cloide\\.server\\.module\\.job\\.ProjectRun(Controller|Service|Store)"))
    @Import({ProjectAccess.class, ProjectEventStreamManager.class,
            CodingController.class, CodingService.class,
            ReleaseController.class, ReleaseService.class,
            SecurityConfig.class, SecurityErrorHandler.class, GlobalExceptionHandler.class})
    static class TestApplication {
        @Bean(destroyMethod = "shutdown")
        EmbeddedDatabase dataSource() {
            EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
                    .generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
            new JdbcTemplate(database).execute("SET MODE MySQL");
            return database;
        }

        @Bean
        JdbcTemplate jdbcTemplate(EmbeddedDatabase database) {
            return new JdbcTemplate(database);
        }

        @Bean
        DataSourceTransactionManager transactionManager(EmbeddedDatabase database) {
            return new DataSourceTransactionManager(database);
        }

        @Bean
        TransactionTemplate transactionTemplate(DataSourceTransactionManager transactionManager) {
            return new TransactionTemplate(transactionManager);
        }

        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
        }
    }

    @BeforeEach
    void resetDatabaseAndAuthentication() {
        openedEmitter.remove();
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY, username VARCHAR(64), role VARCHAR(20), "
                + "review_status VARCHAR(20))");
        jdbc.execute("CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT)");
        new ResourceDatabasePopulator(
                script("V38__project_members_environments_and_nodes.sql"),
                script("V39__create_project_runs.sql"),
                script("V42__project_artifacts_and_releases.sql"),
                script("V43__project_coding_tasks.sql"),
                script("V52__project_runs_sweep_index.sql"),
                script("V54__snapshot_baselines.sql"),
                script("V55__coding_snapshot_baselines.sql"),
                script("V64__project_runs_cancel_reason.sql"),
                script("V70__release_migration_phase.sql"),
                script("V71__service_config_versions.sql"),
                script("V72__project_run_steps.sql"),
                script("V73__project_run_events.sql"),
                script("V74__project_run_frozen_request.sql"),
                script("V75__node_dispatch_leases.sql"),
                script("V76__project_run_environment.sql"),
                script("V84__release_delivery.sql"),
                script("V87__server_drains.sql"),
                script("V88__project_job_quotas.sql"),
                script("V94__coding_approval_expiry.sql"),
                script("V111__coding_task_parent.sql")).execute(jdbc.getDataSource());
        jdbc.update("INSERT INTO users VALUES (?,?, 'user', ?), (?,?, 'user', ?), (?,?, 'user', ?), (?,?, 'user', ?)",
                DEVELOPER, "developer", "approved", OTHER_MEMBER, "other-member", "approved",
                OUTSIDER, "outsider", "approved", PENDING, "pending", "pending");
        jdbc.update("INSERT INTO users VALUES (?, 'owner', 'user', 'approved')", OWNER);
        jdbc.update("INSERT INTO servers VALUES (?,0)", NODE);
        jdbc.update("INSERT INTO projects(id,name) VALUES (?,'stream-project')", PROJECT);
        jdbc.update("INSERT INTO project_members VALUES (?,?,'developer'), (?,?,'developer'), (?,?,'owner')",
                PROJECT, DEVELOPER, PROJECT, OTHER_MEMBER, PROJECT, OWNER);
        jdbc.update("INSERT INTO project_nodes(server_id,project_id,environment) VALUES (?,?,'test')", NODE, PROJECT);

        Map<String, Long> tokens = Map.of("1", DEVELOPER, "2", OTHER_MEMBER,
                "6", OWNER, "7", OUTSIDER, "8", PENDING);
        when(jwt.parseToken(org.mockito.ArgumentMatchers.anyString())).thenAnswer(invocation -> {
            String token = invocation.getArgument(0);
            Long id = tokens.get(token.substring("token-".length()));
            if (id == null) {
                throw new io.jsonwebtoken.JwtException("unknown test token");
            }
            return new JwtTokenService.ParsedToken(id, "user-" + id, "jwt-" + id,
                    Instant.parse("2030-01-01T00:00:00Z"));
        });
        when(users.selectAuthenticationUserById(anyLong())).thenAnswer(invocation -> {
            long id = invocation.getArgument(0);
            UserEntity user = new UserEntity();
            user.setId(id);
            user.setUsername("user-" + id);
            user.setRole("user");
            user.setReviewStatus(id == PENDING ? "pending" : "approved");
            return user;
        });
        // stub 必须越过 @Validated 代理，避免参数 matcher 的 0L 被执行器当成实际项目 ID。
        ProjectRunController plainRun = org.springframework.test.util.AopTestUtils.getTargetObject(runController);
        CodingController plainCoding = org.springframework.test.util.AopTestUtils.getTargetObject(codingController);
        ReleaseController plainRelease = org.springframework.test.util.AopTestUtils.getTargetObject(releaseController);
        org.mockito.Mockito.doAnswer(invocation -> captureReturnValue(invocation.callRealMethod()))
                .when(plainRun).stream(anyLong(), org.mockito.ArgumentMatchers.any(),
                        anyLong(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doAnswer(invocation -> captureReturnValue(invocation.callRealMethod()))
                .when(plainCoding).stream(anyLong(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doAnswer(invocation -> captureReturnValue(invocation.callRealMethod()))
                .when(plainRelease).stream(anyLong(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), anyLong(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    /** 先正常关闭所有异步响应再清库，避免调度线程继续访问已经重建的表。 */
    @AfterEach
    void closeStreams() throws Exception {
        Throwable cleanupFailure = null;
        try {
            for (ActiveStream activeStream : active) {
                try {
                    if (!activeStream.dispatched) {
                        close(activeStream);
                    }
                } catch (Throwable failure) {
                    if (cleanupFailure == null) {
                        cleanupFailure = failure;
                    } else {
                        cleanupFailure.addSuppressed(failure);
                    }
                }
            }
        } finally {
            active.clear();
            openedEmitter.remove();
            SecurityContextHolder.clearContext();
        }
        if (cleanupFailure != null) {
            throw new AssertionError("关闭本次测试的 SSE 资源失败", cleanupFailure);
        }
    }

    @Test
    void runReplaysHistoryPublishesNewEventAndResumesExactEventLogCursor() throws Exception {
        UUID job = UUID.randomUUID();
        seedRun(job, "running");
        runEvent(job, 1, "running", T0);
        runLog(job, 1, "first-line");

        ActiveStream first = open(authenticated(get(runPath(job)), DEVELOPER));
        assertContentHeaders(first.result);
        List<Frame> initial = frames(body(first));
        assertEquals(List.of("run.event", "run.log"), names(initial));
        assertEquals(List.of("e:1,l:0", "e:1,l:1"), ids(initial));

        // 先挂完成回调，再提交可见的增量和终态，杜绝“后台已结束才 await”的竞态。
        String completed = complete(first, () -> {
            runEvent(job, 2, "succeeded", T0.plusSeconds(1));
            runLog(job, 2, "second-line");
            jdbc.update("UPDATE project_runs SET status='succeeded',exit_code=0,output='done' WHERE job_id=?",
                    job.toString());
        });
        List<Frame> all = frames(completed);
        assertEquals(List.of("run.event", "run.log", "run.event", "run.log", "run.terminal"), names(all));
        assertEquals(List.of("e:1,l:0", "e:1,l:1", "e:2,l:1", "e:2,l:2", "e:2,l:2"), ids(all));
        assertEquals(2, all.get(2).data().path("seq").asInt());
        assertEquals("second-line", all.get(3).data().path("text").asText());
        assertEquals("succeeded", all.get(4).data().path("status").asText());
        assertTrue(all.get(4).data().isObject());
        assertFalse(all.get(4).data().has("code"), "SSE data is the event/run object, not ApiResponse");

        String resumed = dispatchImmediate(open(authenticated(get(runPath(job)), DEVELOPER)
                .header(LAST_EVENT_ID, "e:1,l:1")));
        List<Frame> replay = frames(resumed);
        assertEquals(List.of("run.event", "run.log", "run.terminal"), names(replay));
        assertEquals(1, replay.stream().filter(frame -> "run.event".equals(frame.name())).count());
        assertEquals("e:2,l:2", replay.getLast().id());
        assertTrue(replay.stream().noneMatch(frame -> "first-line".equals(frame.data().path("text").asText())));
    }

    @Test
    void codingReplaysApprovalPublishesChangeAndFinishedAndUsesMaximumNumericCursor() throws Exception {
        UUID task = UUID.randomUUID();
        seedCoding(task, "awaiting_approval", 2);
        codingEvent(task, 1, "{\"type\":\"started\"}");
        codingEvent(task, 2, "{\"type\":\"approval\",\"approvalId\":\"approval-1\",\"path\":\"src/App.java\"}");

        ActiveStream first = open(authenticated(get(codingPath(task)), DEVELOPER)
                .header(LAST_EVENT_ID, "1"));
        List<Frame> replay = frames(body(first));
        assertEquals(List.of("coding.event"), names(replay));
        assertEquals("2", replay.getFirst().id());
        assertEquals("approval", replay.getFirst().data().path("event").path("type").asText());

        String completed = complete(first, () -> {
            codingEvent(task, 3, "{\"type\":\"change\",\"path\":\"src/App.java\",\"afterHash\":\"new-hash\"}");
            codingEvent(task, 4, "{\"type\":\"finished\",\"status\":\"ready_for_review\"}");
            jdbc.update("UPDATE project_coding_tasks SET status='ready_for_review',last_seq=4,"
                    + "approval_id=NULL,approval_decision=NULL WHERE task_id=?", task.toString());
        });
        List<Frame> all = frames(completed);
        assertEquals(List.of("coding.event", "coding.event", "coding.event", "coding.terminal"), names(all));
        assertEquals(List.of("2", "3", "4", "4"), ids(all));
        assertEquals("change", all.get(1).data().path("event").path("type").asText());
        assertEquals("src/App.java", all.get(1).data().path("event").path("path").asText());
        assertEquals("finished", all.get(2).data().path("event").path("type").asText());
        assertEquals("ready_for_review", all.get(3).data().path("status").asText());
        assertTrue(all.get(3).data().isObject());

        String cursorMax = dispatchImmediate(open(authenticated(get(codingPath(task)), DEVELOPER)
                .param("after", "4").header(LAST_EVENT_ID, "2")));
        List<Frame> terminalOnly = frames(cursorMax);
        assertEquals(List.of("coding.terminal"), names(terminalOnly));
        assertEquals("4", terminalOnly.getFirst().id());
    }

    @Test
    void releaseReplaysLiveTerminalAndResumesUsingItsGlobalEventSequence() throws Exception {
        UUID release = UUID.randomUUID();
        seedRelease(release, "applying");
        releaseEvent(release, "applying", "claimed");
        long initialSequence = jdbc.queryForObject(
                "SELECT seq FROM release_events WHERE release_id=?", Long.class, release.toString());

        ActiveStream first = open(authenticated(get(releasePath(release)), DEVELOPER));
        List<Frame> initial = frames(body(first));
        assertEquals(List.of("release.event"), names(initial));
        assertEquals("applying", initial.getFirst().data().path("status").asText());

        String completed = complete(first, () -> {
            releaseEvent(release, "healthy", "probe-ok");
            jdbc.update("UPDATE project_releases SET status='healthy',evidence='probe-ok',reported_at=? WHERE id=?",
                    T0.plusSeconds(1), release.toString());
        });
        long terminalSequence = jdbc.queryForObject("SELECT MAX(seq) FROM release_events WHERE release_id=?",
                Long.class, release.toString());
        List<Frame> all = frames(completed);
        assertEquals(List.of("release.event", "release.event", "release.terminal"), names(all));
        assertEquals(terminalSequence, all.get(1).data().path("seq").asLong());
        assertEquals("healthy", all.get(1).data().path("status").asText());
        assertEquals("healthy", all.get(2).data().path("status").asText());

        String resumed = dispatchImmediate(open(authenticated(get(releasePath(release)), DEVELOPER)
                .header(LAST_EVENT_ID, Long.toString(initialSequence))));
        List<Frame> replay = frames(resumed);
        assertEquals(List.of("release.event", "release.terminal"), names(replay));
        assertEquals("healthy", replay.getFirst().data().path("status").asText());
        assertEquals(Long.toString(terminalSequence), replay.getLast().id());

        String cursorMax = dispatchImmediate(open(authenticated(get(releasePath(release)), DEVELOPER)
                .param("after", Long.toString(terminalSequence))
                .header(LAST_EVENT_ID, Long.toString(initialSequence))));
        assertEquals(List.of("release.terminal"), names(frames(cursorMax)));
    }

    @Test
    void securityErrorsStrictCursorsAndPendingPrincipalSnapshotRemainDistinct() throws Exception {
        UUID job = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        UUID release = UUID.randomUUID();
        seedRun(job, "running");
        seedCoding(task, "running", 0);
        seedRelease(release, "applying");

        mvc.perform(get(runPath(job)))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(40100))
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
        mvc.perform(authenticated(get(runPath(job)), PENDING))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(40100));
        mvc.perform(authenticated(get(runPath(job)), OUTSIDER))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(40400));
        mvc.perform(authenticated(get(runPath(UUID.randomUUID())), DEVELOPER))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(40400));

        // Last-Event-ID 分别在三个 Controller 解析；无对应生产 filter 被移除或绕过。
        mvc.perform(authenticated(get(runPath(job)), DEVELOPER).header(LAST_EVENT_ID, "e:one,l:0"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(40002));
        mvc.perform(authenticated(get(codingPath(task)), DEVELOPER).header(LAST_EVENT_ID, "e:1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(40002));
        mvc.perform(authenticated(get(releasePath(release)), DEVELOPER).header(LAST_EVENT_ID, "-1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(40002));
        mvc.perform(authenticated(get("/api/projects/50/environments/production/releases/" + release
                + "/stream"), DEVELOPER))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(40002));

        // 浏览器中 pending 已被 JWT 过滤器转成401；业务层主体快照则必须 fail closed 为403。
        AuthenticatedUser pending = new AuthenticatedUser(PENDING, "pending", "user", "pending", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(pending, null, List.of()));
        var exception = assertThrows(cloide.server.common.BusinessException.class,
                () -> runService.stream(PROJECT, job.toString(), new SseCursor.RunCursor(0, 0)));
        assertEquals(cloide.server.common.ErrorCode.FORBIDDEN, exception.getErrorCode());

        // 前面的同步错误未占用每用户唯一槽位。
        close(open(authenticated(get(runPath(job)), DEVELOPER)));
    }

    @Test
    void memberRemovalAndReviewRevocationCloseActiveStreamWithRevokedFrame() throws Exception {
        assertRevoked("DELETE FROM project_members WHERE project_id=50 AND user_id=1");
        mvc.perform(authenticated(get(runPath(UUID.randomUUID())), DEVELOPER))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(40400));

        jdbc.update("INSERT INTO project_members VALUES (50,1,'developer')");
        assertRevoked("UPDATE users SET review_status='revoked' WHERE id=1");
    }

    @Test
    void perUserAndGlobalLimitsReturn42910AndClosedStreamsReturnCapacity() throws Exception {
        UUID run = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        UUID release = UUID.randomUUID();
        seedRun(run, "running");
        seedCoding(task, "running", 0);
        seedRelease(release, "applying");

        ActiveStream first = open(authenticated(get(runPath(run)), DEVELOPER));
        expectLimit(authenticated(get(codingPath(task)), DEVELOPER));
        ActiveStream second = open(authenticated(get(codingPath(task)), OTHER_MEMBER));
        expectLimit(authenticated(get(releasePath(release)), OWNER));

        close(first);
        ActiveStream owner = open(authenticated(get(releasePath(release)), OWNER));
        close(owner);
        ActiveStream reopened = open(authenticated(get(runPath(run)), DEVELOPER));
        close(second);
        close(reopened);
    }

    @Test
    void maxDurationCompletionAllowsCursorReconnectWithoutSleep() throws Exception {
        UUID job = UUID.randomUUID();
        seedRun(job, "running");

        ActiveStream expired = open(authenticated(get(runPath(job)), DEVELOPER));
        expectLimit(authenticated(get(runPath(job)), DEVELOPER));
        awaitCompletion(expired);
        String expiredBody = dispatch(expired);
        List<Frame> expiredFrames = frames(expiredBody);
        assertEquals(List.of("reconnect"), names(expiredFrames));
        assertEquals("e:0,l:0", expiredFrames.getFirst().id());
        assertEquals("e:0,l:0", expiredFrames.getFirst().data().path("cursor").asText());
        assertTrue(expiredBody.lines().anyMatch(line -> line.startsWith(":")
                && line.contains("heartbeat")), () -> "空闲流应产生 SSE 注释心跳：\n" + expiredBody);

        // 第一轮已经正常完成并释放两维配额；离线期间新增的一帧必须在重连后补发。
        runEvent(job, 1, "running", T0);
        runLog(job, 1, "missed-between-connections");
        ActiveStream reconnect = open(authenticated(get(runPath(job)), DEVELOPER)
                .header(LAST_EVENT_ID, "e:0,l:0"));
        List<Frame> resumed = frames(body(reconnect));
        assertEquals(List.of("run.event", "run.log"), names(resumed));
        assertEquals("missed-between-connections", resumed.get(1).data().path("text").asText());
        close(reconnect);
    }

    @Test
    void servletTimeoutAsyncDispatchDoesNotFailSecurityAndReturnsUserSlot() throws Exception {
        UUID job = UUID.randomUUID();
        seedRun(job, "running");
        ActiveStream timedOut = open(authenticated(get(runPath(job)), DEVELOPER));
        MockAsyncContext context = assertInstanceOf(MockAsyncContext.class,
                timedOut.result.getRequest().getAsyncContext());
        CountDownLatch timeoutCallback = new CountDownLatch(1);
        context.addListener(new jakarta.servlet.AsyncListener() {
            @Override
            public void onComplete(AsyncEvent ignored) { }

            @Override
            public void onTimeout(AsyncEvent ignored) {
                timeoutCallback.countDown();
            }

            @Override
            public void onError(AsyncEvent ignored) { }

            @Override
            public void onStartAsync(AsyncEvent ignored) { }
        });

        AsyncEvent event = new AsyncEvent(context, timedOut.result.getRequest(), timedOut.result.getResponse());
        for (jakarta.servlet.AsyncListener listener : List.copyOf(context.getListeners())) {
            listener.onTimeout(event);
        }
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                assertTrue(timeoutCallback.await(5, TimeUnit.SECONDS), "SseEmitter onTimeout was not called"));
        // 先等待 TestDispatcherServlet 的 dispatch latch；否则 asyncDispatch 可能默认不等待。
        assertInstanceOf(org.springframework.web.context.request.async.AsyncRequestTimeoutException.class,
                timedOut.result.getAsyncResult(5_000));
        // 真正的 timeout 走 ASYNC 错误分派，不是正常 SSE 完成；不能伪装成 200，更不能安全拒绝。
        MvcResult dispatched = mvc.perform(asyncDispatch(timedOut.result)).andReturn();
        assertNotEquals(401, dispatched.getResponse().getStatus());
        assertNotEquals(403, dispatched.getResponse().getStatus());
        timedOut.dispatched = true;
        timedOut.finalBody = dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8);

        close(open(authenticated(get(runPath(job)), DEVELOPER)));
    }

    private void assertRevoked(String change) throws Exception {
        UUID job = UUID.randomUUID();
        seedRun(job, "running");
        ActiveStream revoked = open(authenticated(get(runPath(job)), DEVELOPER));
        tx.executeWithoutResult(status -> jdbc.update(change));
        awaitCompletion(revoked);
        List<Frame> frames = frames(dispatch(revoked));
        assertEquals(List.of("revoked"), names(frames));
        assertNull(frames.getFirst().id(), "撤权不推进浏览器游标");
        assertEquals("access_revoked", frames.getFirst().data().path("reason").asText());
        assertEquals(1, frames.getFirst().data().size(), "撤权不泄露项目、账号或数据库细节");
    }

    private void expectLimit(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request)
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(42910))
                .andExpect(request().asyncNotStarted());
    }

    private void assertContentHeaders(MvcResult result) {
        assertEquals("no", result.getResponse().getHeader("X-Accel-Buffering"));
        assertEquals("no-cache, no-transform",
                result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL));
        assertTrue(MediaType.TEXT_EVENT_STREAM.isCompatibleWith(
                MediaType.parseMediaType(result.getResponse().getContentType())));
    }

    private MockHttpServletRequestBuilder authenticated(MockHttpServletRequestBuilder request, long userId) {
        return request.header(AUTHORIZATION, "Bearer token-" + userId);
    }

    /** spy 只观测真实 Controller 返回值，不替换控制器、鉴权或流生命周期。 */
    private SseEmitter captureReturnValue(Object value) {
        if (value instanceof SseEmitter emitter) {
            openedEmitter.set(emitter);
        }
        return (SseEmitter) value;
    }

    private ActiveStream open(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();
        SseEmitter emitter = openedEmitter.get();
        openedEmitter.remove();
        assertNotNull(emitter, "真实 Controller 未返回 SseEmitter");
        ActiveStream stream = new ActiveStream(result, emitter);
        active.add(stream);
        return stream;
    }

    private String complete(ActiveStream stream, Runnable committedChange) throws Exception {
        tx.executeWithoutResult(status -> committedChange.run());
        awaitCompletion(stream);
        return dispatch(stream);
    }

    private String close(ActiveStream stream) throws Exception {
        if (stream.dispatched) {
            return stream.finalBody;
        }
        stream.emitter.complete();
        awaitCompletion(stream);
        return dispatch(stream);
    }

    private String dispatchImmediate(ActiveStream stream) throws Exception {
        // 仅用于数据库已经终态时 open() 的同步首轮关闭，不对活跃流无等待 dispatch。
        return dispatch(stream);
    }

    private String dispatch(ActiveStream stream) throws Exception {
        if (!stream.dispatched) {
            MvcResult result = mvc.perform(asyncDispatch(stream.result))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn();
            stream.finalBody = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            stream.dispatched = true;
        }
        return stream.finalBody;
    }

    private void awaitCompletion(ActiveStream stream) {
        assertTimeoutPreemptively(Duration.ofSeconds(8), () -> {
            // Spring 用 DeferredResult.RESULT_NONE 表示原生 SSE 正常完成，MvcResult 的值为 null。
            assertNull(stream.result.getAsyncResult(6_000),
                    () -> "SSE did not complete with its normal empty result; body=" + body(stream));
        });
    }

    private String body(ActiveStream stream) {
        try {
            return stream.dispatched ? stream.finalBody
                    : stream.result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private List<Frame> frames(String body) throws Exception {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        List<Frame> frames = new ArrayList<>();
        for (String block : body.replace("\r\n", "\n").split("\n\n")) {
            if (block.isBlank()) {
                continue;
            }
            String id = null;
            String name = null;
            String prefix = null;
            List<String> dataLines = new ArrayList<>();
            for (String line : block.split("\n")) {
                if (line.startsWith(":")) {
                    continue;
                }
                if (line.startsWith("id:")) {
                    id = line.substring(3).trim();
                } else if (line.startsWith("event:")) {
                    name = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    dataLines.add(line.substring(5).trim());
                } else {
                    prefix = (prefix == null ? "" : prefix + "\n") + line;
                }
            }
            assertNull(prefix, () -> "Unrecognised SSE line in " + block);
            if (dataLines.isEmpty()) {
                continue;
            }
            JsonNode data = json.readTree(String.join("\n", dataLines));
            assertNotNull(name, () -> "Missing event name in " + block);
            frames.add(new Frame(id, name, data));
        }
        return Collections.unmodifiableList(frames);
    }

    private static List<String> names(List<Frame> frames) {
        return frames.stream().map(Frame::name).toList();
    }

    private static List<String> ids(List<Frame> frames) {
        return frames.stream().map(Frame::id).toList();
    }

    private static String runPath(UUID job) {
        return "/api/projects/50/runs/" + job + "/stream";
    }

    private static String codingPath(UUID task) {
        return "/api/projects/50/coding-tasks/" + task + "/stream";
    }

    private static String releasePath(UUID release) {
        return "/api/projects/50/environments/test/releases/" + release + "/stream";
    }

    private void seedRun(UUID job, String status) {
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id,request_id,project_id,created_by,server_id,repository,commit_sha,
                   status,created_at,environment)
                VALUES (?,?,50,1,?,'orders',?,?,?,'test')
                """, job.toString(), UUID.randomUUID().toString(), NODE, SHA, status, T0);
    }

    private void runEvent(UUID job, int seq, String kind, LocalDateTime recordedAt) {
        jdbc.update("INSERT INTO project_run_events(job_id,seq,kind,detail,recorded_at) VALUES(?,?,?,'',?)",
                job.toString(), seq, kind, recordedAt);
    }

    private void runLog(UUID job, int seq, String text) {
        jdbc.update("INSERT INTO project_run_logs(job_id,seq,log_text) VALUES(?,?,?)", job.toString(), seq, text);
    }

    private void seedCoding(UUID task, String status, int lastSequence) {
        jdbc.update("""
                INSERT INTO project_coding_tasks
                  (task_id,project_id,server_id,created_by,request_id,repository,base_sha,prompt,
                   permission_mode,plan_only,status,last_seq)
                VALUES (?,50,?,1,?,'orders',?,'implement change','guarded',FALSE,?,?)
                """, task.toString(), NODE, UUID.randomUUID().toString(), SHA, status, lastSequence);
    }

    private void codingEvent(UUID task, int seq, String eventJson) {
        jdbc.update("INSERT INTO project_coding_events(task_id,seq,event_json) VALUES(?,?,?)",
                task.toString(), seq, eventJson);
    }

    private void seedRelease(UUID release, String status) {
        UUID run = UUID.randomUUID();
        UUID artifact = UUID.randomUUID();
        seedRun(run, "succeeded");
        jdbc.update("""
                INSERT INTO project_artifacts
                  (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at)
                VALUES (?,50,?,'orders',?,'java-jar',?,1,1,?)
                """, artifact.toString(), run.toString(), SHA, "c".repeat(64), T0);
        jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,
                   status,requested_by,created_at,migration_phase,delivery)
                VALUES (?,?,50,'test','orders',?,1,'deploy',?,?,1,?,'none','http')
                """, release.toString(), UUID.randomUUID().toString(), NODE,
                artifact.toString(), status, T0);
    }

    private void releaseEvent(UUID release, String status, String detail) {
        jdbc.update("INSERT INTO release_events(release_id,status,actor_type,actor_id,detail,created_at) "
                + "VALUES(?,?,'node',4,?,?)", release.toString(), status, detail, T0);
    }

    private static ClassPathResource script(String name) {
        return new ClassPathResource("db/migration/" + name);
    }

    private record Frame(String id, String name, JsonNode data) { }

    private static final class ActiveStream {
        private final MvcResult result;
        private final SseEmitter emitter;
        private boolean dispatched;
        private String finalBody;

        private ActiveStream(MvcResult result, SseEmitter emitter) {
            this.result = result;
            this.emitter = emitter;
        }
    }
}
