package cloide.server.module.release;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ArtifactService {
    public record Artifact(String id, long projectId, String runId, String repository, String commitSha,
            String kind, String sha256, long byteCount, long uploadedBy, LocalDateTime createdAt, Long sourceNodeId,
            String sourceArch, @JsonRawValue String sourceToolchains) { }
    /** 这次提交不能再出包。reason 为 baseline_superseded、head_superseded 或 ambiguous_merge_sha。 */
    public record MergeGate(String commitSha, String mergeSha, long pullNumber, String reason) { }
    private static final DataClassRowMapper<Artifact> ROW = new DataClassRowMapper<>(Artifact.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern ARCHITECTURE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}");
    private static final Pattern TOOLCHAIN = ARCHITECTURE;
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ProjectRunService runs;
    private final ArtifactFiles files;
    private final Clock clock;

    public Artifact upload(long project, String runId, String kind, String sha, InputStream contents) throws IOException {
        access.requireDeveloper(project);
        if (!Set.of("java-jar", "static-tar").contains(kind)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        var run = runs.read(project, runId);
        if (!"succeeded".equals(run.status())) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        requireCurrentMerge(project, run.jobId(), run.commitSha());
        return ArtifactBlobLocks.call(jdbc, clock, sha, () -> {
            long bytes = files.put(sha, contents);
            access.requireDeveloper(project);
            jdbc.update("""
                    INSERT INTO project_artifacts
                    (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE id=id
                    """, UUID.randomUUID().toString(), project, runId, run.repository(), run.commitSha(), kind, sha,
                    bytes, access.principal().id(), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
            return jdbc.queryForObject("""
                    SELECT * FROM project_artifacts WHERE project_id=? AND run_id=? AND kind=? AND sha256=?
                    """, ROW, project, runId, kind, sha);
        });
    }

    /** 节点在可信宿主从本次隔离构建收集输出后登记。上传时再次核对执行人权限和实际提交。 */
    public Artifact uploadFromNode(long node, String runId, long project, String commit, String kind, String sha,
                                   InputStream contents) throws IOException {
        if (!Set.of("java-jar","static-tar").contains(kind)) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        var permitted = jdbc.queryForList("""
                SELECT created_by FROM project_runs WHERE job_id=? AND server_id=? AND project_id=? AND commit_sha=? AND status='succeeded'
                """,Long.class,runId,node,project,commit);
        if (permitted.isEmpty() || !access.canRun(permitted.getFirst(),project,node)) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        requireCurrentMerge(project, runId, commit);
        // 架构和工具链都取登记这一刻的报告。之后节点换镜像不能改写已经入库的制品。
        // 工具链里有坏标签或 JSON 损坏时按未上报，不拦已经构建完的制品。
        String arch = reportedArch(node);
        String toolchains = reportedToolchains(node);
        return ArtifactBlobLocks.call(jdbc, clock, sha, () -> {
            long bytes=files.put(sha,contents);
            jdbc.update("""
                    INSERT INTO project_artifacts(id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at,source_node_id,source_arch,source_toolchains)
                    SELECT ?,r.project_id,r.job_id,r.repository,r.commit_sha,?,?,?,r.created_by,?,r.server_id,?,?
                    FROM project_runs r JOIN users u ON u.id=r.created_by AND u.review_status='approved'
                    JOIN servers s ON s.id=r.server_id AND s.deleted=0 AND s.agent_token_revoked_at IS NULL
                    JOIN project_nodes n ON n.server_id=r.server_id AND n.project_id=r.project_id AND n.environment IN ('dev','test')
                    LEFT JOIN project_members m ON m.user_id=u.id AND m.project_id=r.project_id
                    WHERE r.job_id=? AND r.project_id=? AND r.server_id=? AND r.commit_sha=? AND r.status='succeeded'
                        AND (u.role='admin' OR m.member_role IN ('owner','developer'))
                    ON DUPLICATE KEY UPDATE source_node_id=?
                    """,UUID.randomUUID().toString(),kind,sha,bytes,LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC),
                    arch,toolchains,runId,project,node,commit,node);
            return jdbc.query("""
                    SELECT * FROM project_artifacts WHERE project_id=? AND run_id=? AND kind=? AND sha256=? AND source_node_id=?
                    """,ROW,project,runId,kind,sha,node).stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.FORBIDDEN));
        });
    }

    /**
     * 已确认的合并提交和任务基准或 PR head 不同时，后两者不能再登记制品。
     * 已派发的那次重测作业仍可登记；合并 SHA 互相矛盾时，只有该作业可以，避免再猜一个提交。
     */
    private void requireCurrentMerge(long project, String runId, String commit) {
        var rows = jdbc.query("""
                SELECT r.merge_sha, r.job_id, r.last_error, p.base_sha, p.head_sha, p.pr_number
                FROM project_github_pulls p
                JOIN project_merge_runs r
                  ON r.project_id=p.project_id AND r.remote_id=p.remote_id AND r.pull_number=p.pr_number
                WHERE p.project_id=? AND r.merge_sha IS NOT NULL AND r.status<>'cancelled'
                  AND (p.base_sha=? OR p.head_sha=? OR r.merge_sha=? OR r.job_id=?)
                ORDER BY p.pr_number, r.policy_version
                """, (rs, row) -> new MergeCandidate(rs.getString("merge_sha"), rs.getString("job_id"),
                rs.getString("last_error"), rs.getString("base_sha"), rs.getString("head_sha"),
                rs.getLong("pr_number")), project, commit, commit, commit, runId);
        for (MergeCandidate row : rows) {
            boolean official = runId.equals(row.jobId());
            if ("ambiguous_merge_sha".equals(row.lastError())) {
                if (!official) throw gate(commit, row, "ambiguous_merge_sha");
                continue;
            }
            if (official || commit.equals(row.mergeSha())) continue;
            if (commit.equals(row.baseSha())) throw gate(commit, row, "baseline_superseded");
            if (commit.equals(row.headSha())) throw gate(commit, row, "head_superseded");
        }
    }

    /**
     * 只读登记当时的 arch。能力表缺失、空白或不是标签时按未上报处理，不阻止已经构建完成的制品入库。
     * 损坏的 JSON 同样视为未上报，避免一次坏报告挡住出包。
     */
    private String reportedArch(long node) {
        var rows = jdbc.query("SELECT details_json FROM node_job_capabilities WHERE server_id=?",
                (rs, row) -> rs.getString(1), node);
        if (rows.isEmpty() || rows.getFirst() == null || rows.getFirst().isBlank()) return null;
        try {
            return architectureLabel(rows.getFirst());
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }

    /**
     * 只读登记当时的工具链标签，按上报顺序写成 JSON 数组。没有这份数组、超过 32 个或任一标签不合法时返回 null。
     * 空数组是节点明确上报过，和未上报不同。
     */
    private String reportedToolchains(long node) {
        var rows = jdbc.query("SELECT details_json FROM node_job_capabilities WHERE server_id=?",
                (rs, row) -> rs.getString(1), node);
        if (rows.isEmpty() || rows.getFirst() == null || rows.getFirst().isBlank()) return null;
        try {
            return toolchainLabels(rows.getFirst());
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }

    /** 能力 JSON 里的 toolchains。缺失、超长或标签不合法时返回 null；JSON 损坏时抛出，由调用方决定是忽略还是拒绝。 */
    static String toolchainLabels(String detailsJson) throws JsonProcessingException {
        var labels = JSON.readTree(detailsJson).path("toolchains");
        if (!labels.isArray() || labels.size() > 32) return null;
        var kept = new ArrayList<String>();
        for (var label : labels) {
            if (!label.isTextual() || !TOOLCHAIN.matcher(label.textValue()).matches()) return null;
            kept.add(label.textValue());
        }
        return JSON.writeValueAsString(kept);
    }

    /** 能力 JSON 里的 arch。缺失或不符合标签时返回 null；JSON 损坏时抛出，由调用方决定是忽略还是拒绝。 */
    static String architectureLabel(String detailsJson) throws JsonProcessingException {
        var arch = JSON.readTree(detailsJson).path("arch");
        if (!arch.isTextual()) return null;
        return ARCHITECTURE.matcher(arch.textValue()).matches() ? arch.textValue() : null;
    }

    private static BusinessException gate(String commit, MergeCandidate row, String reason) {
        return new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                new MergeGate(commit, row.mergeSha(), row.pullNumber(), reason));
    }

    private record MergeCandidate(String mergeSha, String jobId, String lastError, String baseSha, String headSha,
            long pullNumber) { }

    public List<Artifact> list(long project) {
        access.requireRead(project);
        return jdbc.query("SELECT * FROM project_artifacts WHERE project_id=? ORDER BY created_at DESC,id LIMIT 100",
                ROW, project);
    }

    Artifact find(long project, String id) {
        return jdbc.query("SELECT * FROM project_artifacts WHERE project_id=? AND id=?", ROW, project, id).stream()
                .findFirst().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    public ResponseEntity<InputStreamResource> download(long project, String id) throws IOException {
        access.requireRead(project);
        return content(find(project, id));
    }

    ResponseEntity<InputStreamResource> content(Artifact artifact) throws IOException {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Cache-Control", "no-store").eTag('"' + artifact.sha256() + '"')
                .contentLength(artifact.byteCount()).body(files.open(artifact.sha256(), artifact.byteCount()));
    }
}
