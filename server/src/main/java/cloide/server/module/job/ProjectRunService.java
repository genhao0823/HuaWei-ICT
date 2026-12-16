package cloide.server.module.job;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.sse.ProjectEventStreamManager;
import cloide.server.common.sse.ProjectEventStreamManager.Poll;
import cloide.server.common.sse.ProjectEventStreamManager.StreamEvent;
import cloide.server.common.sse.SseCursor;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.MergeBuildService;
import cloide.server.module.system.ClusterInstanceIdentity;
import cloide.server.module.repository.SourceBaselineService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProjectRunService {
    private static final Pattern STEP_KEY = Pattern.compile("[a-z][a-z0-9-]{0,62}");
    private static final Pattern SECRET_MATERIAL = Pattern.compile("(?i).*(password|secret|token|credential|private-key).*");
    private static final Set<String> STEP_PHASES = Set.of("started", "effect");
    private static final Set<String> OPEN_FOR_STEPS = Set.of("dispatched", "running", "cancelling", "uncertain");
    private static final Set<String> ENVIRONMENTS = Set.of("dev", "test", "prod");
    private static final int STEP_LIMIT = 32;
    private final ProjectRunStore store;
    private final ProjectAccess access;
    private final SourceBaselineService baselines;
    private final Clock clock;
    private final ObjectProvider<RunWakeupEvents> wakeups;
    private String dispatchHolder = UUID.randomUUID().toString();
    private ObjectProvider<MergeBuildService> mergeBuilds;

    @Autowired
    public void attachMergeBuilds(ObjectProvider<MergeBuildService> mergeBuilds) {
        this.mergeBuilds = mergeBuilds;
    }

    /** Spring 装配时与连接归属共用中控实例标识；手工单测仍各自使用独立随机值。 */
    @Autowired(required = false)
    void attachClusterIdentity(ClusterInstanceIdentity identity) {
        if (identity != null) this.dispatchHolder = identity.id();
    }

    @Transactional
    public ProjectRun create(long projectId, long userId, RunRequest request) {
        access.requireRun(projectId, request.serverId());
        var baseline = baselines.resolve(projectId, request.serverId(), request.snapshotId(),
                request.repository(), request.commitSha());
        RunRequest materialized = new RunRequest(request.serverId(), baseline.repository(),
                baseline.commitSha(), request.requestId(), baseline.snapshotId());
        String newId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        String digest = ProjectRun.digest(materialized);
        ProjectRun run = store.insertOrRead(newId, projectId, userId, materialized, now,
                ProjectRun.ACTION_VERSION, digest, now.plus(ProjectRun.DEADLINE));
        if (run.serverId() != materialized.serverId() || !run.repository().equals(materialized.repository())
                || !run.commitSha().equals(materialized.commitSha())
                || !Objects.equals(run.snapshotId(), materialized.snapshotId())
                || (!run.parameterDigest().isEmpty() && !run.parameterDigest().equals(digest))) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        rememberNew(newId, run);
        return run;
    }

    /**
     * 由已校验的合并调度以执行人身份创建作业，不依赖当前 HTTP 登录会话。
     * 调用方须先确认 canRun，并给出已解析的仓库名、提交和可选快照 ID。
     */
    @Transactional(noRollbackFor = BusinessException.class)
    public ProjectRun createForExecutor(long projectId, long executorId, RunRequest request) {
        if (!access.canRun(executorId, projectId, request.serverId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        if (request.repository() == null || request.commitSha() == null || request.requestId() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String newId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        String digest = ProjectRun.digest(request);
        ProjectRun run = store.insertOrRead(newId, projectId, executorId, request, now,
                ProjectRun.ACTION_VERSION, digest, now.plus(ProjectRun.DEADLINE));
        if (run.serverId() != request.serverId() || !run.repository().equals(request.repository())
                || !run.commitSha().equals(request.commitSha())
                || !Objects.equals(run.snapshotId(), request.snapshotId())
                || (!run.parameterDigest().isEmpty() && !run.parameterDigest().equals(digest))) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        rememberNew(newId, run);
        return run;
    }

    public List<ProjectRun> list(long projectId) {
        access.requireRead(projectId);
        return store.list(projectId);
    }

    public ProjectRun read(long projectId, String jobId) {
        access.requireRead(projectId);
        return store.read(projectId, jobId);
    }

    public List<ProjectRunStore.LogLine> logs(long projectId, String jobId, int after) {
        read(projectId, jobId);
        return store.logs(jobId, after);
    }

    public JobQuota quota(long projectId, String environment) {
        access.requireRead(projectId);
        if (environment == null || !ENVIRONMENTS.contains(environment)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return store.quota(projectId, environment);
    }

    /** 只有项目负责人或平台管理员可以改这个环境的上限；数值没变时保留原来的人和更新时间。 */
    @Transactional
    public JobQuota setQuota(long projectId, long userId, String environment, int maxOpen) {
        access.requireRead(projectId);
        access.requireOwner(projectId);
        if (environment == null || !ENVIRONMENTS.contains(environment)
                || maxOpen < 1 || maxOpen > ProjectRun.MAX_QUOTA) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return store.saveQuota(projectId, environment, maxOpen, userId,
                LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    public List<ProjectRunStore.RunStep> steps(long projectId, String jobId) {
        read(projectId, jobId);
        return store.steps(jobId);
    }

    public List<ProjectRunStore.RunEvent> events(long projectId, String jobId) {
        read(projectId, jobId);
        return store.events(jobId);
    }

    /**
     * 先按当前登录态检查项目与作业归属，再返回不依赖登录态的共享数据库读取器。
     * 每帧的另一半游标只包含此前已经发给浏览器的事件，避免断线后越过未发日志。
     */
    public ProjectEventStreamManager.Source stream(long projectId, String jobId, SseCursor.RunCursor initial) {
        read(projectId, jobId);
        return new ProjectEventStreamManager.Source() {
            private long eventCursor = initial.eventSeq();
            private int logCursor = initial.logSeq();

            @Override
            public Poll poll() {
                ProjectRun run = store.read(projectId, jobId);
                List<ProjectRunStore.RunEvent> events = store.eventsIncremental(jobId, eventCursor);
                List<ProjectRunStore.LogLine> logs = store.logsIncremental(jobId, logCursor);
                List<StreamEvent> frames = new ArrayList<>(events.size() + logs.size());
                int eventLogCursor = logCursor;
                for (ProjectRunStore.RunEvent event : events) {
                    eventCursor = event.seq();
                    frames.add(new StreamEvent("run.event", cursor(eventCursor, eventLogCursor), event));
                }
                for (ProjectRunStore.LogLine log : logs) {
                    logCursor = log.seq();
                    frames.add(new StreamEvent("run.log", cursor(eventCursor, logCursor), log));
                }
                String cursor = cursor(eventCursor, logCursor);
                boolean caughtUp = events.size() < 64 && logs.size() < 64;
                if (ProjectRun.TERMINAL.contains(run.status()) && caughtUp) {
                    return Poll.terminal(cursor, frames, "run.terminal", run);
                }
                return Poll.next(cursor, frames);
            }

            private String cursor(long event, long log) {
                return "e:" + event + ",l:" + log;
            }
        };
    }

    /**
     * 节点上报已经发生的步骤。进度仍走日志，结束仍走终态回执。
     * 同一键再次上报必须与第一次的阶段和说明一致；作业进入 succeeded、failed、cancelled 后不再接收新步骤。
     */
    @Transactional
    public void step(long serverId, String jobId, String stepKey, String phase, String detail) {
        if (stepKey == null || !STEP_KEY.matcher(stepKey).matches() || phase == null || !STEP_PHASES.contains(phase)
                || detail == null || detail.length() > 512 || hasControl(detail)
                || SECRET_MATERIAL.matcher(stepKey).find() || SECRET_MATERIAL.matcher(detail).find()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        ProjectRun run = store.lockForNode(serverId, jobId);
        var existing = store.findStep(jobId, stepKey);
        if (existing.isPresent()) {
            if (!existing.get().phase().equals(phase) || !existing.get().detail().equals(detail)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return;
        }
        if (!OPEN_FOR_STEPS.contains(run.status())) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        if (store.countSteps(jobId) >= STEP_LIMIT) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        store.insertStep(jobId, stepKey, phase, detail, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    private static boolean hasControl(String detail) {
        for (int i = 0; i < detail.length(); i++) {
            if (detail.charAt(i) < 32) {
                return true;
            }
        }
        return false;
    }

    /**
     * 取消作业。与编码任务的 {@code CodingService.manageable()} 同口径：调用者须能在目标节点上运行，
     * 且只有发起人、项目负责人和平台管理员可以取消，其它开发者返回 403（后端审计 #12）。
     */
    @Transactional
    public ProjectRun cancel(long projectId, String jobId) {
        access.requireRead(projectId);
        ProjectRun run = store.lockForProject(projectId, jobId);
        access.requireRun(projectId, run.serverId());
        if (run.createdBy() != access.principal().id()) access.requireOwner(projectId);
        if (Set.of("queued", "dispatched", "running").contains(run.status())) {
            String next = run.status().equals("queued") ? "cancelled" : "cancelling";
            store.status(jobId, next);
            remember(jobId, next, "");
            wakeups.ifAvailable(events -> events.enqueue(run));
        }
        return store.read(projectId, jobId);
    }

    public record Dispatch(String type, Map<String, Object> payload) { }

    @Transactional
    public Optional<Dispatch> next(long serverId) {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (!store.claimDispatchLease(serverId, dispatchHolder, now.plus(ProjectRun.DISPATCH_LEASE), now)) {
            return Optional.empty();
        }
        Optional<ProjectRun> next = store.lockNext(serverId);
        if (next.isEmpty()) {
            return Optional.empty();
        }
        ProjectRun run = next.get();
        if (run.status().equals("cancelling")) {
            return Optional.of(new Dispatch("job.cancel", Map.of("job_id", run.jobId())));
        }
        var deadline = run.deadline().toInstant();
        boolean expired = !deadline.isAfter(clock.instant());
        if (expired || !access.canRun(run.createdBy(), run.projectId(), serverId)) {
            // 从未派发的作业可立即取消；曾派发的只能请求节点核实最终效果。
            String reason = expired ? ProjectRun.CANCEL_DEADLINE_EXCEEDED : ProjectRun.CANCEL_AUTHORIZATION_REVOKED;
            if (run.status().equals("queued")) {
                store.status(run.jobId(), "cancelled", reason);
                remember(run.jobId(), "cancelled", reason);
                return Optional.empty();
            }
            // 已经在取消中的作业保留原有的原因，可能来自用户，不覆盖。
            if (!"cancelling".equals(run.status())) {
                store.status(run.jobId(), "cancelling", reason);
                remember(run.jobId(), "cancelling", reason);
            }
            return Optional.of(new Dispatch("job.cancel", Map.of("job_id", run.jobId())));
        }
        if (run.status().equals("queued") && store.draining(serverId)) {
            store.status(run.jobId(), "cancelled", ProjectRun.CANCEL_NODE_DRAINING);
            remember(run.jobId(), "cancelled", ProjectRun.CANCEL_NODE_DRAINING);
            return Optional.empty();
        }
        if (run.status().equals("queued")) {
            store.status(run.jobId(), "dispatched");
            remember(run.jobId(), "dispatched", "");
        }
        return Optional.of(new Dispatch("job.execute", Map.of(
                "job_id", run.jobId(), "project_id", run.projectId(),
                "repository", run.repository(), "commit_sha", run.commitSha(), "deadline", deadline.toString())));
    }

    @Transactional
    public void accepted(long serverId, String jobId) {
        ProjectRun run = store.lockForNode(serverId, jobId);
        if (run.status().equals("dispatched")) {
            store.status(jobId, "running");
            remember(jobId, "running", "");
        } else if (run.status().equals("queued")) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    @Transactional
    public void log(long serverId, String jobId, int seq, String text) {
        if (seq < 1 || seq > 256 || text == null || text.length() > 4096) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        ProjectRun run = store.lockForNode(serverId, jobId);
        if (Set.of("dispatched", "running", "cancelling").contains(run.status())) {
            store.append(jobId, seq, text);
        }
    }

    /**
     * 超时兜底，每 30 秒一轮。
     *
     * <p>排队作业过了截止时间（创建后 30 分钟）直接取消并记录原因。截止时间此前只在 next() 里判定，
     * 而 next() 依赖节点来取作业，节点离线期间创建的作业会一直排在队列里（后端审计 #18）。</p>
     *
     * <p>deadline 加 5 分钟宽限后仍未收到节点回执的活跃作业落 uncertain。节点永久离线时这是
     * dispatched/running/cancelling 唯一的收敛路径；节点回归后 finish() 仍可按真实回执覆盖核实。</p>
     */
    @Scheduled(fixedDelay=30000)
    public void expireStaleRuns() {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        store.cancelExpiredQueued(now, now.minus(ProjectRun.DEADLINE), now);
        store.expireStale(now.minus(ProjectRun.GRACE), now.minus(ProjectRun.DEADLINE).minus(ProjectRun.GRACE), now);
        notifyMergeBuilds(null, null, null);
    }

    @Transactional
    public void finish(long serverId, String jobId, String status, int exitCode, String output) {
        if (status == null || !ProjectRun.TERMINAL.contains(status) || output == null || output.length() > 8192
                || ("succeeded".equals(status) && exitCode != 0) || ("failed".equals(status) && exitCode == 0)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        ProjectRun run = store.lockForNode(serverId, jobId);
        if (run.status().equals("uncertain")) {
            // 服务端超时兜底标记的 uncertain 允许被节点真实回执覆盖核实（含 uncertain 回执补全明细）。
            store.complete(jobId, status, exitCode, output);
            if (!status.equals(run.status())) {
                remember(jobId, status, "");
            }
            notifyMergeBuilds(run.projectId(), jobId, status);
            return;
        }
        if (ProjectRun.TERMINAL.contains(run.status())) {
            if (!run.status().equals(status) || !Objects.equals(run.exitCode(), exitCode)
                    || !Objects.equals(run.output(), output)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return;
        }
        if (run.status().equals("queued")) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        store.complete(jobId, status, exitCode, output);
        remember(jobId, status, "");
        notifyMergeBuilds(run.projectId(), jobId, status);
    }

    /** 新作业才记下排队。同一请求号再次到达时沿用原作业，不再补一条事件。 */
    private void rememberNew(String newId, ProjectRun run) {
        if (!newId.equals(run.jobId())) {
            return;
        }
        remember(run.jobId(), "queued", "");
        wakeups.ifAvailable(events -> events.enqueue(run));
    }

    private void remember(String jobId, String kind, String detail) {
        store.appendEvent(jobId, kind, detail, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    private void notifyMergeBuilds(Long projectId, String jobId, String status) {
        if (mergeBuilds == null) {
            return;
        }
        MergeBuildService merge = mergeBuilds.getIfAvailable();
        if (merge == null) {
            return;
        }
        if (projectId != null && jobId != null) {
            merge.refreshJobStatus(projectId, jobId, status);
        } else {
            merge.syncTerminalJobs();
        }
    }
}
