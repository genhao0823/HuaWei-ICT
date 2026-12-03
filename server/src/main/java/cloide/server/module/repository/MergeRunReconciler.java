package cloide.server.module.repository;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.NodeCapabilities;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A4 合并运行的中控对账（V63）。
 * <ul>
 *   <li>awaiting_confirmation：按指数退避向 GitHub 查询 PR 的合并 SHA，查到后与 webhook 补确认同一路径派发；
 *       超过尝试上限暂停为 merge_sha_confirm_exhausted，不无限重试。</li>
 *   <li>syncing：目标节点没有该提交的 ready 快照时，钉住合并提交为 A1 快照并登记 A2 同步；同步 ready 后派发
 *       带快照的作业，同步失败或无法登记时回退为仓库名 + 合并 SHA 派发（A4 原行为）并在 last_error 留痕。</li>
 *   <li>queued 但没有作业：作业服务当时不可用等情况下补派发，作业幂等键保证只有一份作业。</li>
 * </ul>
 * GitHub 与快照解析都在事务外执行；状态推进在 MergeBuildService 的行锁事务里复核。
 * Note: 决策见 .agents/notes/implemented/architecture/2026-12-03-merge-run-reconciler.md
 */
@Service
public class MergeRunReconciler {
    private static final Logger log = LoggerFactory.getLogger(MergeRunReconciler.class);
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");
    static final int BATCH = 20;
    static final int MAX_ATTEMPTS = 10;
    static final Duration BASE_BACKOFF = Duration.ofSeconds(30);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(30);
    /** queued 无作业超过该时长才补派发，避开正在提交的 webhook 事务。 */
    static final Duration STALE_QUEUED = Duration.ofMinutes(2);
    /** GitHub 读路径有最终一致性：PR 404 或 merged=false 先按退避重查几次，仍如此才暂停。 */
    static final int STATE_RETRIES = 3;
    private static final java.util.Set<String> SYNC_FAILED = java.util.Set.of("cancelled", "failed", "uncertain");

    private final JdbcTemplate jdbc;
    private final MergeBuildService merges;
    private final GitHubApp app;
    private final NodeCapabilities capabilities;
    private final SourceIdentityService identity;
    private final RepositoryService repositories;
    private final SourceSyncStore syncStore;
    private final ObjectProvider<SourceSyncService> syncs;
    private final TransactionTemplate tx;
    private final Clock clock;
    /** 恢复模式（C1）：企业对账确认前不访问 GitHub、不准备同步、不补派发，与各节点通道的暂停派发一致。 */
    @org.springframework.beans.factory.annotation.Value("${cloide.engineering.recovery:false}")
    boolean recovering;

    public MergeRunReconciler(JdbcTemplate jdbc, MergeBuildService merges, GitHubApp app,
            NodeCapabilities capabilities, SourceIdentityService identity, RepositoryService repositories,
            SourceSyncStore syncStore, ObjectProvider<SourceSyncService> syncs, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.merges = merges;
        this.app = app;
        this.capabilities = capabilities;
        this.identity = identity;
        this.repositories = repositories;
        this.syncStore = syncStore;
        this.syncs = syncs;
        this.tx = tx;
        this.clock = clock;
    }

    private record Pending(String id, long projectId, long remoteId, long generation, long pullNumber,
            String mergeSha, String targetRef, long serverId, long executorId, int attempts, String syncId) {}

    /** 节点声明 source.sync.v1 且目标 ref 在仓库允许清单内时才自动同步；否则沿用仓库名派发。 */
    boolean wantsSync(long projectId, long serverId, long remoteId, String targetRef) {
        try {
            return capabilities.nodeSupports(projectId, serverId, "source.sync.v1")
                    && identity.currentPolicy(projectId, remoteId).allowedRefs().contains(targetRef);
        } catch (BusinessException e) {
            return false;
        }
    }

    @Scheduled(fixedDelayString = "${cloide.merge-build.reconcile-delay-ms:30000}",
            initialDelayString = "${cloide.merge-build.reconcile-delay-ms:30000}")
    public void reconcile() {
        if (recovering) {
            return;
        }
        // 各阶段互不依赖：某阶段的数据库异常只跳过该阶段，其余照常推进，下一轮再试。
        phase("confirm", this::confirmPending);
        phase("prepare-sync", this::prepareSyncs);
        phase("finish-sync", this::finishSyncs);
        phase("redispatch", this::redispatchStale);
    }

    private static void phase(String name, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            log.warn("merge reconcile phase {} failed: {}", name, describe(e));
        }
    }

    /** 只记异常类型与业务错误码，不打印令牌、请求或响应正文。 */
    private static String describe(RuntimeException e) {
        return e instanceof BusinessException business
                ? "BusinessException/" + business.getErrorCode().name()
                : e.getClass().getSimpleName();
    }

    void confirmPending() {
        for (var run : due("awaiting_confirmation", "")) {
            try {
                confirm(run);
            } catch (RuntimeException e) {
                // 单行失败只退避本行，不阻断同批其他运行；异常类型足以排障，不打印令牌或响应正文。
                log.warn("merge run {} confirmation failed: {}", run.id(), describe(e));
                backoff(run, "awaiting_confirmation", "merge_sha_confirm_exhausted");
            }
        }
    }

    private void confirm(Pending run) {
        var binding = binding(run);
        if (binding == null) {
            merges.pause(run.id(), "binding_inactive");
            return;
        }
        var token = app.token(Map.of("pull_requests", "read"), run.remoteId(), null);
        var pull = app.call("GET", "/repos/" + binding.ownerName() + "/" + binding.repoName() + "/pulls/"
                + run.pullNumber(), token, null, 200, 404);
        if (pull.isNull()) {
            unstable(run, "pull_not_found");
            return;
        }
        if (!pull.path("merged").asBoolean(false)) {
            // webhook 只在 merged=true 时登记运行；GitHub 反复说没合并，说明投递与远端不一致，交给人处理。
            unstable(run, "pull_not_merged");
            return;
        }
        String sha = pull.path("merge_commit_sha").asText("");
        if (!COMMIT.matcher(sha).matches()) {
            // GitHub 合并后可能稍晚才给出最终提交：按退避再查。
            backoff(run, "awaiting_confirmation", "merge_sha_confirm_exhausted");
            return;
        }
        merges.confirmFromGitHub(run.id(), sha);
    }

    private void unstable(Pending run, String reason) {
        if (run.attempts() + 1 >= STATE_RETRIES) {
            merges.pause(run.id(), reason);
        } else {
            backoff(run, "awaiting_confirmation", reason);
        }
    }

    void prepareSyncs() {
        for (var run : due("syncing", " AND sync_id IS NULL")) {
            try {
                prepare(run);
            } catch (RuntimeException e) {
                log.warn("merge run {} source sync preparation failed: {}", run.id(), describe(e));
                if (!backoff(run, "syncing", null)) {
                    merges.dispatchPending(run.id(), false, "source_sync_unavailable");
                }
            }
        }
    }

    private void prepare(Pending run) {
        var binding = binding(run);
        if (binding == null) {
            merges.pause(run.id(), "binding_inactive");
            return;
        }
        String snapshotId = existingSnapshot(run);
        String treeSha = null;
        if (snapshotId == null) {
            var token = app.token(Map.of("contents", "read"), run.remoteId(), null);
            treeSha = app.treeOf(binding.ownerName(), binding.repoName(), run.mergeSha(), token);
        }
        String tree = treeSha;
        String sync = tx.execute(status -> register(run, snapshotId, tree));
        if (sync != null) {
            syncs.ifAvailable(service -> service.wake(run.serverId()));
        }
    }

    /** 行锁内复核仍在 syncing 且未登记同步，再写快照与同步；绑定代次被解绑时放弃并回退派发。 */
    private String register(Pending run, String snapshotId, String treeSha) {
        // 先锁绑定代次再锁运行行，与解绑、快照写入的加锁顺序一致，避免交叉等待；
        // 同一绑定上的登记因此串行，复用查询与插入之间不会并发双登记。
        repositories.lockActiveGeneration(run.projectId(), run.remoteId(), run.generation());
        var locked = jdbc.query("""
                SELECT sync_id FROM project_merge_runs WHERE id=? AND status='syncing' AND job_id IS NULL FOR UPDATE
                """, (rs, i) -> rs.getString("sync_id") == null ? "" : rs.getString("sync_id"), run.id());
        if (locked.isEmpty() || !locked.getFirst().isEmpty()) {
            return null;
        }
        LocalDateTime now = now();
        String snapshot = snapshotId;
        if (snapshot == null) {
            snapshot = UUID.randomUUID().toString();
            long policyVersion = identity.currentPolicy(run.projectId(), run.remoteId()).policyVersion();
            // 合并提交本身就是不可变事实：直接钉住 merge SHA，不重新解析可能已前移的目标分支。
            jdbc.update("""
                    INSERT INTO source_snapshots(snapshot_id,project_id,remote_id,ref,commit_sha,tree_sha,
                      binding_generation,policy_version,resolved_at,created_by)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                    """, snapshot, run.projectId(), run.remoteId(), run.targetRef(), run.mergeSha(), treeSha,
                    run.generation(), policyVersion, now, run.executorId());
        }
        String reuse = jdbc.query("""
                SELECT sync_id FROM source_syncs
                WHERE project_id=? AND snapshot_id=? AND server_id=? AND status NOT IN ('cancelled','failed','uncertain')
                ORDER BY created_at DESC LIMIT 1
                """, (rs, i) -> rs.getString("sync_id"), run.projectId(), snapshot, run.serverId())
                .stream().findFirst().orElse(null);
        String syncId = reuse;
        if (syncId == null) {
            var commit = jdbc.queryForMap("SELECT commit_sha, tree_sha FROM source_snapshots WHERE snapshot_id=?",
                    snapshot);
            syncId = UUID.randomUUID().toString();
            syncStore.insert(new SourceSync(syncId, run.projectId(), run.remoteId(), snapshot, run.serverId(),
                    run.executorId(), run.generation(), (String) commit.get("commit_sha"),
                    (String) commit.get("tree_sha"), "queued", null, null, 0, null,
                    now.plus(SourceSyncService.DEADLINE), now, now));
        }
        jdbc.update("""
                UPDATE project_merge_runs SET sync_id=?, next_attempt_at=NULL, updated_at=? WHERE id=?
                """, syncId, now, run.id());
        // 复用已有同步时也唤醒节点：唤醒是幂等的，避免上一次唤醒丢失后空等到截止时间。
        return syncId;
    }

    void finishSyncs() {
        for (var run : due("syncing", " AND sync_id IS NOT NULL")) {
            try {
                String state = jdbc.query("SELECT status FROM source_syncs WHERE sync_id=?",
                        (rs, i) -> rs.getString("status"), run.syncId()).stream().findFirst().orElse(null);
                if ("ready".equals(state)) {
                    merges.dispatchPending(run.id(), false, null);
                } else if (state == null || SYNC_FAILED.contains(state)) {
                    merges.dispatchPending(run.id(), false, "source_sync_" + (state == null ? "missing" : state));
                }
                // 其余状态由 A2 自己的状态机与截止时间推进，这里只等待。
            } catch (RuntimeException e) {
                log.warn("merge run {} sync follow-up failed: {}", run.id(), describe(e));
            }
        }
    }

    void redispatchStale() {
        LocalDateTime before = now().minus(STALE_QUEUED);
        var stale = jdbc.queryForList("""
                SELECT id FROM project_merge_runs
                WHERE status='queued' AND merge_sha IS NOT NULL AND job_id IS NULL AND updated_at<?
                ORDER BY updated_at, id LIMIT ?
                """, String.class, before, BATCH);
        for (String id : stale) {
            try {
                // 补派发只是补上漏掉的作业，不重新规划同步，避免已回退的运行反复进出 syncing。
                merges.dispatchPending(id, false, null);
            } catch (RuntimeException e) {
                log.warn("merge run {} redispatch failed: {}", id, describe(e));
            }
        }
    }

    private List<Pending> due(String status, String extra) {
        return jdbc.query("""
                SELECT id, project_id, remote_id, binding_generation, pull_number, merge_sha, target_ref, server_id,
                       executor_id, confirm_attempts, sync_id
                FROM project_merge_runs
                WHERE status=? AND (next_attempt_at IS NULL OR next_attempt_at<=?)""" + extra + """
                 ORDER BY updated_at, id LIMIT ?
                """, (rs, i) -> new Pending(rs.getString("id"), rs.getLong("project_id"), rs.getLong("remote_id"),
                        rs.getLong("binding_generation"), rs.getLong("pull_number"), rs.getString("merge_sha"),
                        rs.getString("target_ref"), rs.getLong("server_id"), rs.getLong("executor_id"),
                        rs.getInt("confirm_attempts"), rs.getString("sync_id")), status, now(), BATCH);
    }

    /**
     * 记一次失败并按 30s·2^(n-1)（上限 30 分钟）退避。达到上限时：给了 exhaustedReason 则暂停并返回 true，
     * 否则返回 false 交给调用方回退。尝试次数按读到的值做条件更新，并发的两轮只记一次。
     */
    private boolean backoff(Pending run, String status, String exhaustedReason) {
        int attempts = run.attempts() + 1;
        if (attempts >= MAX_ATTEMPTS) {
            if (exhaustedReason != null) {
                // 以读到的尝试次数为条件：并发的另一轮已记过本次失败时不重复计数。
                if (jdbc.update("UPDATE project_merge_runs SET confirm_attempts=? WHERE id=? AND status=? AND confirm_attempts=?",
                        attempts, run.id(), status, run.attempts()) == 1) {
                    merges.pause(run.id(), exhaustedReason);
                }
                return true;
            }
            return false;
        }
        Duration delay = BASE_BACKOFF.multipliedBy(1L << Math.min(attempts - 1, 16));
        if (delay.compareTo(MAX_BACKOFF) > 0) {
            delay = MAX_BACKOFF;
        }
        jdbc.update("""
                UPDATE project_merge_runs SET confirm_attempts=?, next_attempt_at=?, updated_at=?
                WHERE id=? AND status=? AND confirm_attempts=?
                """, attempts, now().plus(delay), now(), run.id(), status, run.attempts());
        return true;
    }

    private RepositoryService.ActiveBinding binding(Pending run) {
        try {
            var binding = repositories.activeBinding(run.projectId(), run.remoteId());
            return binding.generation() == run.generation() ? binding : null;
        } catch (BusinessException e) {
            if (e.getErrorCode() == ErrorCode.RESOURCE_NOT_FOUND) {
                return null;
            }
            throw e;
        }
    }

    private String existingSnapshot(Pending run) {
        return jdbc.query("""
                SELECT snapshot_id FROM source_snapshots
                WHERE project_id=? AND remote_id=? AND commit_sha=? AND binding_generation=?
                ORDER BY resolved_at DESC LIMIT 1
                """, (rs, i) -> rs.getString("snapshot_id"), run.projectId(), run.remoteId(), run.mergeSha(),
                run.generation()).stream().findFirst().orElse(null);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
