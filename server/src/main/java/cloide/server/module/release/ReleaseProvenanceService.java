package cloide.server.module.release;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.GitHubApp;
import cloide.server.module.repository.MergeBuildService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ReleaseProvenanceService {
    public record NodeReceipt(long serverId, String status, String evidence) {}
    public record Provenance(String releaseId, String environment, String service, List<NodeReceipt> nodeReceipts,
            String artifactId, String artifactSha256, String producerJobId, Long sourceNodeId, String checkoutSha,
            String snapshotId, Long repositoryId, Long pullNumber, String mergeSha, String taskId, String testStatus,
            String source, String signatureEvidence, String probeEvidence, String delivery) {}
    /** 某个提交在本项目的发布落点。不含探针正文。delivery 标明这条落点冻结的链接。 */
    public record Deployment(String releaseId, String environment, String service, long serverId, long generation,
            String status, String artifactId, String action, String delivery) {}
    public record Deployments(String commitSha, List<Deployment> deployments, boolean deploymentsTruncated) {}
    /** 相对上一健康发布的路径变化。不含补丁正文。 */
    public record ReleasePath(String path, String previousPath, String status) {}
    public record ReleaseChanges(String releaseId, String baseCommitSha, String headCommitSha, String previousReleaseId,
            List<ReleasePath> paths, boolean pathsTruncated, String reason, String delivery, String previousDelivery) {}

    private static final int PAGE = 32;
    private static final Set<String> PATH_STATUS = Set.of(
            "added", "removed", "modified", "renamed", "copied", "changed", "unchanged");
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ObjectProvider<MergeBuildService> merges;
    private final GitHubApp github;

    public ReleaseProvenanceService(JdbcTemplate jdbc, ProjectAccess access,
            ObjectProvider<MergeBuildService> merges, GitHubApp github) {
        this.jdbc = jdbc;
        this.access = access;
        this.merges = merges;
        this.github = github;
    }

    public Provenance read(long projectId, String releaseId) {
        access.requireRead(projectId);
        var releases = jdbc.query("""
                SELECT r.id, r.environment, r.service, r.artifact_id, r.status, r.evidence, r.delivery,
                       a.run_id, a.sha256, a.source_node_id, a.commit_sha, a.uploaded_by
                FROM project_releases r
                JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
                WHERE r.project_id=? AND r.id=?
                """, (rs, i) -> Map.ofEntries(
                        Map.entry("id", rs.getString("id")),
                        Map.entry("environment", rs.getString("environment")),
                        Map.entry("service", rs.getString("service")),
                        Map.entry("artifactId", rs.getString("artifact_id")),
                        Map.entry("releaseStatus", rs.getString("status")),
                        Map.entry("evidence", rs.getString("evidence") == null ? "" : rs.getString("evidence")),
                        Map.entry("runId", rs.getString("run_id") == null ? "" : rs.getString("run_id")),
                        Map.entry("sha256", rs.getString("sha256")),
                        Map.entry("sourceNodeId", rs.getObject("source_node_id") == null ? "" : String.valueOf(rs.getLong("source_node_id"))),
                        Map.entry("commitSha", rs.getString("commit_sha") == null ? "" : rs.getString("commit_sha")),
                        Map.entry("delivery", linkOf(rs.getString("delivery")))
                ), projectId, releaseId);
        if (releases.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        var row = releases.getFirst();
        List<NodeReceipt> receipts = new ArrayList<>();
        jdbc.query("""
                SELECT e.actor_id, e.status, e.detail
                FROM release_events e
                WHERE e.release_id=? AND e.actor_type='node'
                ORDER BY e.seq
                """, rs -> {
            Long actor = rs.getObject("actor_id", Long.class);
            receipts.add(new NodeReceipt(actor == null ? 0L : actor, rs.getString("status"), rs.getString("detail")));
        }, releaseId);
        String jobId = emptyToNull(row.get("runId"));
        String snapshotId = null, testStatus = null, taskId = null, mergeSha = null;
        Long repositoryId = null, pullNumber = null;
        Long sourceNodeId = row.get("sourceNodeId").isBlank() ? null : Long.parseLong(row.get("sourceNodeId"));
        if (jobId != null) {
            var jobs = jdbc.query("""
                    SELECT status, snapshot_id FROM project_runs WHERE project_id=? AND job_id=?
                    """, (rs, i) -> Map.of(
                            "status", rs.getString("status"),
                            "snapshotId", rs.getString("snapshot_id") == null ? "" : rs.getString("snapshot_id")
                    ), projectId, jobId);
            if (!jobs.isEmpty()) {
                testStatus = jobs.getFirst().get("status");
                snapshotId = emptyToNull(jobs.getFirst().get("snapshotId"));
            }
            var merge = merges.getIfAvailable();
            if (merge != null) {
                var run = merge.findByJob(projectId, jobId);
                if (run.isPresent()) {
                    mergeSha = run.get().mergeSha();
                    repositoryId = run.get().remoteId();
                    pullNumber = run.get().pullNumber();
                    if (snapshotId == null) {
                        snapshotId = run.get().snapshotId();
                    }
                    // A5：经合并运行的 PR 反查平台编码任务（即需求来源）；PR 不是平台任务发起的则保持为空。
                    taskId = jdbc.query("""
                            SELECT task_id FROM project_github_pulls WHERE project_id=? AND remote_id=? AND pr_number=?
                            """, (rs, i) -> rs.getString("task_id"), projectId, repositoryId, pullNumber)
                            .stream().findFirst().orElse(null);
                }
            }
        }
        String source = sourceNodeId == null
                ? "manual_upload_missing_node_origin"
                : (mergeSha == null ? "node_build_without_merge_run" : "merge_build");
        return new Provenance(row.get("id"), row.get("environment"), row.get("service"), receipts,
                row.get("artifactId"), row.get("sha256"), jobId, sourceNodeId,
                emptyToNull(row.get("commitSha")), snapshotId, repositoryId, pullNumber, mergeSha, taskId, testStatus,
                source, emptyToNull(row.get("evidence")), firstProbe(receipts), row.get("delivery"));
    }

    private static String firstProbe(List<NodeReceipt> receipts) {
        for (var receipt : receipts) {
            if (receipt.evidence() != null && !receipt.evidence().isBlank()) {
                return receipt.evidence();
            }
        }
        return null;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** 按制品提交反查本项目的发布。其他项目的同名提交不会出现。 */
    public Deployments deployments(long projectId, String commitSha) {
        access.requireRead(projectId);
        if (commitSha == null || !commitSha.matches("[0-9a-f]{40}")) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        var rows = jdbc.query("""
                SELECT r.id, r.environment, r.service, r.server_id, r.generation, r.status, r.artifact_id, r.action,
                       r.delivery
                FROM project_releases r
                JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
                WHERE r.project_id=? AND a.commit_sha=?
                ORDER BY r.created_at DESC, r.id
                LIMIT ?
                """, (rs, row) -> new Deployment(rs.getString("id"), rs.getString("environment"), rs.getString("service"),
                rs.getLong("server_id"), rs.getLong("generation"), rs.getString("status"), rs.getString("artifact_id"),
                rs.getString("action"), linkOf(rs.getString("delivery"))), projectId, commitSha, PAGE + 1);
        boolean truncated = rows.size() > PAGE;
        if (truncated) rows = rows.subList(0, PAGE);
        return new Deployments(commitSha, List.copyOf(rows), truncated);
    }

    /**
     * 这次发布相对同一节点上一次健康发布的路径变化。
     * 仓库未绑定、绑定不唯一或两次提交相同，都不去问远端。补丁正文留在 GitHub。
     */
    public ReleaseChanges changes(long projectId, String releaseId) {
        access.requireRead(projectId);
        ReleaseCommit head = releaseCommit(projectId, releaseId);
        if (head == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        if (head.previousId() == null) {
            return changed(head, null, List.of(), false, "no_previous_healthy");
        }
        ReleaseCommit base = releaseCommit(projectId, head.previousId());
        if (base == null) {
            return changed(head, null, List.of(), false, "previous_missing");
        }
        if (base.commitSha().equals(head.commitSha())) {
            return changed(head, base, List.of(), false, "same_commit");
        }
        var bindings = jdbc.query("""
                SELECT remote_id, owner_name, repo_name FROM project_repository_bindings
                WHERE project_id=? AND active=1 AND (repo_name=? OR CAST(remote_id AS CHAR)=?)
                ORDER BY remote_id
                """, (rs, row) -> new Binding(rs.getLong("remote_id"), rs.getString("owner_name"), rs.getString("repo_name")),
                projectId, head.repository(), head.repository());
        if (bindings.isEmpty()) {
            return changed(head, base, List.of(), false, "binding_inactive");
        }
        if (bindings.size() > 1) {
            return changed(head, base, List.of(), false, "ambiguous_repository");
        }
        Binding binding = bindings.getFirst();
        GitHubApp.ComparePaths compared = github.changedPaths(binding.remoteId(), binding.owner(), binding.repo(),
                base.commitSha(), head.commitSha());
        var paths = new ArrayList<ReleasePath>();
        boolean truncated = compared.truncated();
        for (GitHubApp.ChangedPath file : compared.paths()) {
            if (!safeRelative(file.path())) {
                truncated = true;
                continue;
            }
            String previous = file.previousPath();
            if (previous != null && !safeRelative(previous)) {
                previous = null;
                truncated = true;
            }
            String status = PATH_STATUS.contains(file.status()) ? file.status() : "changed";
            paths.add(new ReleasePath(file.path(), previous, status));
        }
        return changed(head, base, List.copyOf(paths), truncated, compared.oversized() ? "diff_too_large" : null);
    }

    /** 未记下投递方式的旧发布按站点链接。上一健康发布缺失时不编造它的链接。 */
    private static ReleaseChanges changed(ReleaseCommit head, ReleaseCommit base, List<ReleasePath> paths,
            boolean truncated, String reason) {
        return new ReleaseChanges(head.releaseId(), base == null ? null : base.commitSha(), head.commitSha(),
                base == null ? head.previousId() : base.releaseId(), paths, truncated, reason, linkOf(head.delivery()),
                base == null ? null : linkOf(base.delivery()));
    }

    private static String linkOf(String delivery) {
        return delivery == null || delivery.isBlank() ? "http" : delivery;
    }

    private ReleaseCommit releaseCommit(long projectId, String releaseId) {
        var rows = jdbc.query("""
                SELECT r.id, r.previous_healthy_id, a.commit_sha, a.repository, r.delivery
                FROM project_releases r
                JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
                WHERE r.project_id=? AND r.id=?
                """, (rs, row) -> new ReleaseCommit(rs.getString("id"), rs.getString("previous_healthy_id"),
                rs.getString("commit_sha"), rs.getString("repository"), rs.getString("delivery")), projectId, releaseId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 与工作区未跟踪路径相同的相对路径规则，避免把远端返回的越界路径写进发布响应。 */
    private static boolean safeRelative(String path) {
        if (path == null || path.isBlank() || path.length() > 256 || path.startsWith("/") || path.startsWith("~")
                || path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0) {
            return false;
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        }
        return true;
    }

    private record ReleaseCommit(String releaseId, String previousId, String commitSha, String repository,
            String delivery) {}
    private record Binding(long remoteId, String owner, String repo) {}
}
