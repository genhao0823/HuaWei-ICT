package cloide.server.module.acceptance;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.KeysetCursor;
import cloide.server.module.gateway.ModelUsageLedger;
import cloide.server.module.gateway.ModelUsageLedger.MeasuredUsage;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 企业签收账本。证据只从库内事实汇总，不接受客户端提交；模型、用量与费用是登记人申报值，单列在 declared 中。
 * 签收时在同一事务内持行锁重算证据并冻结，之后读取返回冻结版本。
 */
@Service
public class AcceptanceService {
    /** 阻塞“通过”的缺口：没有确认的合并提交、成功测试或对应制品时，签收无从证明交付的是哪次代码。 */
    static final Set<String> BLOCKING_GAPS = Set.of("merge_sha_unconfirmed", "job_missing", "job_not_succeeded",
            "artifact_missing", "artifact_commit_mismatch");

    /** 与 V60 declared_cost DECIMAL(14,4) 及 Create 的 @Digits(fraction = 4) 一致。 */
    static final int DECLARED_COST_SCALE = 4;

    public record Declared(String model, Long inputTokens, Long outputTokens, BigDecimal cost, String costCurrency,
            String costBasis, String manualInterventions) {}
    public record RepositoryEvidence(long remoteId, String ownerName, String repoName, long bindingGeneration,
            String templateFullName) {}
    public record PullEvidence(long number, String taskId, String headSha, String baseSha, String state,
            long requestedBy) {}
    public record Approval(String approvalId, long actorId, boolean allowed, String decidedAt) {}
    public record TaskEvidence(String taskId, long createdBy, String status, String permissionMode,
            List<Approval> approvals) {}
    public record MergeEvidence(String id, String status, String mergeSha, String snapshotId, String jobId) {}
    /**
     * reportSha256 覆盖退出码、终态报告和按序号排列的日志分段。
     * 新汇总的作业一定带上它。更早冻结的 JSON 没有这个字段，读出来保持 null。
     * 原文留在作业上，不抄进签收 JSON。
     */
    public record JobEvidence(String jobId, String status, Integer exitCode, String commitSha, String reportSha256) {}
    /** 一条已经落下的日志分段。摘要按 seq 排序，不按插入先后。 */
    record ReportSegment(int seq, String text) {}
    public record ArtifactEvidence(String artifactId, String sha256, String commitSha, Long sourceNodeId) {}
    /**
     * delivery 是这次发布冻结的链接。新汇总的行一定是 http 或 consumer。
     * 更早冻结的 JSON 没有这个字段，读出来保持 null，不改写成 http。
     */
    public record ReleaseEvidence(String releaseId, String environment, String service, String status,
            String artifactId, String delivery) {}
    /**
     * measuredUsage 是 B1 网关账本的实测值（V62 之后签收的记录才有；更早冻结的证据读出为 null）。
     * 未走网关的任务 source 为 none，此时只能依赖申报值。
     */
    public record Evidence(String entryMode, RepositoryEvidence repository, PullEvidence pull, TaskEvidence codingTask,
            MergeEvidence mergeRun, JobEvidence job, List<ArtifactEvidence> artifacts, List<ReleaseEvidence> releases,
            MeasuredUsage measuredUsage, List<String> gaps) {}
    public record Summary(String id, long projectId, String mergeRunId, String requirementTitle, String status,
            long createdBy, Long signedBy, String signedAt, String createdAt) {}
    public record Detail(String id, long projectId, String requestId, long createdBy, String mergeRunId,
            String requirementTitle, String requirementDetail, Declared declared, String status, Long signedBy,
            String signedAt, String signComment, boolean evidenceFrozen, String evidenceSha256, Evidence evidence,
            String createdAt) {}

    private record Row(String id, long projectId, String requestId, String requestSha, long createdBy,
            String mergeRunId, String requirementTitle, String requirementDetail, Declared declared, String status,
            Long signedBy, String signedAt, String signComment, String evidenceJson, String evidenceSha256,
            String createdAt) {}

    private static final String FIELDS = """
            id, project_id, request_id, request_sha, created_by, merge_run_id, requirement_title, requirement_detail,
            declared_model, declared_input_tokens, declared_output_tokens, declared_cost, declared_cost_currency,
            declared_cost_basis, manual_interventions, status, signed_by, signed_at, sign_comment, evidence_json,
            evidence_sha256, created_at
            """;

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ObjectMapper json;
    private final Clock clock;
    private final ModelUsageLedger usage;

    public AcceptanceService(JdbcTemplate jdbc, ProjectAccess access, ObjectMapper json, Clock clock,
            ModelUsageLedger usage) {
        this.usage = usage;
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public Detail create(long projectId, AcceptanceController.Create body) {
        access.requireDeveloper(projectId);
        long actor = access.principal().id();
        if ((body.declaredCost() == null) != (body.declaredCostCurrency() == null)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String requestId = body.requestId().toString();
        String requestSha = requestSha(body);
        var prior = byRequest(projectId, actor, requestId, false);
        if (prior != null) {
            return replay(prior, requestSha);
        }
        Integer runs = jdbc.queryForObject("SELECT COUNT(1) FROM project_merge_runs WHERE id=? AND project_id=?",
                Integer.class, body.mergeRunId().toString(), projectId);
        if (runs == null || runs == 0) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        String id = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO project_acceptance_records
                      (id, project_id, request_id, request_sha, created_by, merge_run_id, requirement_title,
                       requirement_detail, declared_model, declared_input_tokens, declared_output_tokens, declared_cost,
                       declared_cost_currency, declared_cost_basis, manual_interventions, status, created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'open',?)
                    """, id, projectId, requestId, requestSha, actor, body.mergeRunId().toString(),
                    body.requirementTitle().strip(), body.requirementDetail(), body.declaredModel(),
                    body.declaredInputTokens(), body.declaredOutputTokens(), body.declaredCost(),
                    body.declaredCostCurrency(), body.declaredCostBasis(), body.manualInterventions(),
                    LocalDateTime.now(clock));
        } catch (DuplicateKeyException e) {
            // 并发同键重放收敛到赢家；同一合并运行已被其他登记占用则冲突。
            // 用加锁读取：MySQL 可重复读下普通 SELECT 沿用本事务早先的快照，看不到刚提交的赢家行。
            var winner = byRequest(projectId, actor, requestId, true);
            if (winner == null) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT, e);
            }
            return replay(winner, requestSha);
        }
        return detail(Objects.requireNonNull(find(projectId, id, false)));
    }

    /** 列表分页：每页默认 20、最多 100 条。 */
    public static final int DEFAULT_PAGE = 20;
    public static final int MAX_PAGE = 100;

    public record SummaryPage(List<Summary> items, String nextCursor) {}

    /**
     * 按登记时间倒序（同一时刻按 id 倒序）的键集分页。nextCursor 为空表示没有下一页；
     * 翻页期间新登记的记录只会出现在第一页之前，不会让后续页重复或漏行。
     * 两列同为倒序，MySQL 可反向扫描 (project_id, created_at) 索引（二级索引隐含主键 id）免排序；
     * 冗余的 {@code created_at <= ?} 让游标条件成为索引范围。
     */
    public SummaryPage list(long projectId, Integer limit, String cursor) {
        access.requireRead(projectId);
        int size = limit == null ? DEFAULT_PAGE : limit;
        if (size < 1 || size > MAX_PAGE) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        KeysetCursor after = KeysetCursor.decode(cursor);
        var args = new ArrayList<Object>();
        args.add(projectId);
        String page = "";
        if (after != null) {
            page = " AND created_at <= ? AND (created_at < ? OR id < ?)";
            args.add(after.at());
            args.add(after.at());
            args.add(after.id());
        }
        args.add(size + 1);
        var keys = new ArrayList<KeysetCursor>();
        var rows = jdbc.query("""
                SELECT id, project_id, merge_run_id, requirement_title, status, created_by, signed_by, signed_at, created_at
                FROM project_acceptance_records WHERE project_id=?""" + page + """
                 ORDER BY created_at DESC, id DESC LIMIT ?
                """, (rs, i) -> {
                    keys.add(new KeysetCursor(rs.getObject("created_at", LocalDateTime.class), rs.getString("id")));
                    return new Summary(rs.getString("id"), rs.getLong("project_id"), rs.getString("merge_run_id"),
                            rs.getString("requirement_title"), rs.getString("status"), rs.getLong("created_by"),
                            rs.getObject("signed_by") == null ? null : rs.getLong("signed_by"), time(rs, "signed_at"),
                            time(rs, "created_at"));
                }, args.toArray());
        if (rows.size() <= size) {
            return new SummaryPage(rows, null);
        }
        return new SummaryPage(rows.subList(0, size), keys.get(size - 1).encode());
    }

    public Detail read(long projectId, String recordId) {
        access.requireRead(projectId);
        Row row = find(projectId, recordId, false);
        if (row == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return detail(row);
    }

    @Transactional
    public Detail signOff(long projectId, String recordId, AcceptanceController.SignOff body) {
        access.requireOwner(projectId);
        long actor = access.principal().id();
        Row row = find(projectId, recordId, true);
        if (row == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (!"open".equals(row.status())) {
            // 已签收记录不可改；同一签收人以相同结论重放（如响应丢失）返回原结果。
            if (Objects.equals(row.signedBy(), actor) && row.status().equals(body.decision())) {
                return detail(row);
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        if (row.createdBy() == actor) {
            throw new BusinessException(ErrorCode.ACCEPTANCE_SELF_SIGN_OFF);
        }
        Evidence evidence = collect(projectId, row.mergeRunId(), row.declared());
        if ("accepted".equals(body.decision()) && evidence.gaps().stream().anyMatch(BLOCKING_GAPS::contains)) {
            throw new BusinessException(ErrorCode.ACCEPTANCE_EVIDENCE_INCOMPLETE);
        }
        String frozen = write(evidence);
        jdbc.update("""
                UPDATE project_acceptance_records
                SET status=?, signed_by=?, signed_at=?, sign_comment=?, evidence_json=?, evidence_sha256=?
                WHERE id=? AND project_id=? AND status='open'
                """, body.decision(), actor, LocalDateTime.now(clock), body.comment(), frozen,
                sha256(frozen), recordId, projectId);
        return detail(Objects.requireNonNull(find(projectId, recordId, false)));
    }

    private Detail replay(Row prior, String requestSha) {
        if (!prior.requestSha().equals(requestSha)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return detail(prior);
    }

    private Detail detail(Row row) {
        boolean frozen = row.evidenceJson() != null;
        Evidence evidence = frozen ? read(row.evidenceJson()) : collect(row.projectId(), row.mergeRunId(), row.declared());
        return new Detail(row.id(), row.projectId(), row.requestId(), row.createdBy(), row.mergeRunId(),
                row.requirementTitle(), row.requirementDetail(), row.declared(), row.status(), row.signedBy(),
                row.signedAt(), row.signComment(), frozen, row.evidenceSha256(), evidence, row.createdAt());
    }

    /** 按合并运行汇总证据；任一环节缺失只记缺口，不抛错，便于签收人看到完整现状。 */
    Evidence collect(long projectId, String mergeRunId, Declared declared) {
        List<String> gaps = new ArrayList<>();
        var merges = jdbc.query("""
                SELECT id, remote_id, binding_generation, pull_number, merge_sha, status, job_id, snapshot_id
                FROM project_merge_runs WHERE id=? AND project_id=?
                """, (rs, i) -> Map.<String, Object>of(
                        "remoteId", rs.getLong("remote_id"),
                        "generation", rs.getLong("binding_generation"),
                        "pull", rs.getLong("pull_number"),
                        "merge", new MergeEvidence(rs.getString("id"), rs.getString("status"),
                                rs.getString("merge_sha"), rs.getString("snapshot_id"), rs.getString("job_id"))),
                mergeRunId, projectId);
        if (merges.isEmpty()) {
            // 合并运行与签收记录同项目创建且不删除；缺失说明数据被外部改动，按全部阻塞缺口如实呈现。
            gaps.addAll(List.of("merge_sha_unconfirmed", "job_missing", "artifact_missing"));
            return new Evidence("unknown", null, null, null, null, null, List.of(), List.of(), ModelUsageLedger.NONE,
                    gaps);
        }
        long remoteId = (Long) merges.getFirst().get("remoteId");
        long generation = (Long) merges.getFirst().get("generation");
        long pullNumber = (Long) merges.getFirst().get("pull");
        MergeEvidence merge = (MergeEvidence) merges.getFirst().get("merge");

        String entryMode = "unknown";
        RepositoryEvidence repository = null;
        var bindings = jdbc.query("""
                SELECT owner_name, repo_name, entry_mode, template_full_name
                FROM project_repository_bindings WHERE remote_id=? AND generation=? AND project_id=?
                """, (rs, i) -> new Object[] {rs.getString("entry_mode"), new RepositoryEvidence(remoteId,
                        rs.getString("owner_name"), rs.getString("repo_name"), generation,
                        rs.getString("template_full_name"))}, remoteId, generation, projectId);
        if (!bindings.isEmpty()) {
            entryMode = bindings.getFirst()[0] == null ? "unknown" : (String) bindings.getFirst()[0];
            repository = (RepositoryEvidence) bindings.getFirst()[1];
        }

        PullEvidence pull = jdbc.query("""
                SELECT task_id, pr_number, head_sha, base_sha, pr_state, requested_by
                FROM project_github_pulls WHERE project_id=? AND remote_id=? AND pr_number=?
                """, (rs, i) -> new PullEvidence(rs.getLong("pr_number"), rs.getString("task_id"),
                        rs.getString("head_sha"), rs.getString("base_sha"), rs.getString("pr_state"),
                        rs.getLong("requested_by")), projectId, remoteId, pullNumber)
                .stream().findFirst().orElse(null);
        TaskEvidence task = pull == null ? null : task(projectId, pull.taskId());
        if (task == null) {
            gaps.add("coding_task_missing");
        } else if (task.approvals().stream().noneMatch(Approval::allowed)) {
            gaps.add("approval_missing");
        }

        if (merge.mergeSha() == null) {
            gaps.add("merge_sha_unconfirmed");
        }
        JobEvidence job = merge.jobId() == null ? null : jobEvidence(projectId, merge.jobId());
        List<ArtifactEvidence> artifacts = List.of();
        List<ReleaseEvidence> releases = List.of();
        if (job == null) {
            gaps.add("job_missing");
        } else {
            if (!"succeeded".equals(job.status())) {
                gaps.add("job_not_succeeded");
            }
            artifacts = jdbc.query("""
                    SELECT id, sha256, commit_sha, source_node_id FROM project_artifacts
                    WHERE project_id=? AND run_id=? ORDER BY created_at, id
                    """, (rs, i) -> new ArtifactEvidence(rs.getString("id"), rs.getString("sha256"),
                            rs.getString("commit_sha"),
                            rs.getObject("source_node_id") == null ? null : rs.getLong("source_node_id")),
                    projectId, job.jobId());
            releases = jdbc.query("""
                    SELECT r.id, r.environment, r.service, r.status, r.artifact_id, r.delivery
                    FROM project_releases r
                    JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
                    WHERE r.project_id=? AND a.run_id=? ORDER BY r.created_at, r.id
                    """, (rs, i) -> new ReleaseEvidence(rs.getString("id"), rs.getString("environment"),
                            rs.getString("service"), rs.getString("status"), rs.getString("artifact_id"),
                            linkOf(rs.getString("delivery"))),
                    projectId, job.jobId());
        }
        if (job != null && artifacts.isEmpty()) {
            gaps.add("artifact_missing");
        }
        if (merge.mergeSha() != null && artifacts.stream().anyMatch(a -> !merge.mergeSha().equals(a.commitSha()))) {
            gaps.add("artifact_commit_mismatch");
        }
        // 站点缺口只看非消费者链接。健康的消费者不能代替仍未健康的站点。
        // 消费者缺口只在这一环境已经有消费者发布、且其中没有健康发布时出现，没有尝试过就不列。
        if (!healthyOn(releases, "test", false)) {
            gaps.add("test_release_missing");
        }
        if (consumerOpen(releases, "test")) {
            gaps.add("test_consumer_release_missing");
        }
        if (!healthyOn(releases, "prod", false)) {
            gaps.add("prod_release_missing");
        }
        if (consumerOpen(releases, "prod")) {
            gaps.add("prod_consumer_release_missing");
        }
        // 没有编码任务时无从定位网关调用，与“未走网关”同样记为 source=none；null 只留给 V62 前冻结的证据。
        MeasuredUsage measured = task == null ? ModelUsageLedger.NONE : usage.measure(projectId, task.taskId());
        // 只要经网关发生过调用就算“有实测”：即使全部失败（token 为 0），实际模型也已知。
        boolean metered = measured.calls() > 0;
        boolean priced = metered && "priced".equals(measured.cost().status());
        // 网关实测能覆盖的申报项不再记缺口；实测与申报不一致、或实测 token 无单价时如实列出，均不阻塞签收。
        if (declared.model() == null && !metered) {
            gaps.add("declared_model_missing");
        }
        if (declared.cost() == null && !priced) {
            gaps.add("declared_cost_missing");
        }
        if (metered && !"priced".equals(measured.cost().status()) && !"none".equals(measured.cost().status())) {
            gaps.add("measured_cost_unpriced");
        }
        if (metered && declaredDiffers(declared, measured)) {
            gaps.add("declared_usage_mismatch");
        }
        return new Evidence(entryMode, repository, pull, task, merge, job, artifacts, releases, measured,
                List.copyOf(gaps));
    }

    /**
     * 申报值只与已提供的项比较。费用在币种一致时，把签收人看到的 6 位小数实测金额 HALF_UP 到申报列精度
     * （DECIMAL(14,4)）后比较；以展示值为准，而不是以未舍入的精确和为准，便于签收人复核。
     */
    static boolean declaredDiffers(Declared declared, MeasuredUsage measured) {
        if (declared.model() != null && !measured.models().contains(declared.model())) {
            return true;
        }
        if (declared.inputTokens() != null && declared.inputTokens() != measured.inputTokens()) {
            return true;
        }
        if (declared.outputTokens() != null && declared.outputTokens() != measured.outputTokens()) {
            return true;
        }
        var cost = measured.cost();
        if (declared.cost() != null && "priced".equals(cost.status())) {
            if (!cost.currency().equals(declared.costCurrency())) {
                return true;
            }
            return cost.amount().setScale(DECLARED_COST_SCALE, RoundingMode.HALF_UP).compareTo(declared.cost()) != 0;
        }
        return false;
    }

    private TaskEvidence task(long projectId, String taskId) {
        var tasks = jdbc.query("""
                SELECT task_id, created_by, status, permission_mode FROM project_coding_tasks
                WHERE project_id=? AND task_id=?
                """, (rs, i) -> new String[] {rs.getString("task_id"), String.valueOf(rs.getLong("created_by")),
                        rs.getString("status"), rs.getString("permission_mode")}, projectId, taskId);
        if (tasks.isEmpty()) {
            return null;
        }
        var approvals = jdbc.query("""
                SELECT approval_id, actor_id, allowed, decided_at FROM project_coding_decisions
                WHERE task_id=? ORDER BY decided_at, approval_id
                """, (rs, i) -> new Approval(rs.getString("approval_id"), rs.getLong("actor_id"),
                        rs.getBoolean("allowed"), time(rs, "decided_at")), taskId);
        String[] t = tasks.getFirst();
        return new TaskEvidence(t[0], Long.parseLong(t[1]), t[2], t[3], approvals);
    }

    private Row byRequest(long projectId, long actor, String requestId, boolean lock) {
        return jdbc.query("SELECT " + FIELDS
                        + " FROM project_acceptance_records WHERE project_id=? AND created_by=? AND request_id=?"
                        + (lock ? " FOR UPDATE" : ""), (rs, i) -> row(rs), projectId, actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private Row find(long projectId, String id, boolean lock) {
        return jdbc.query("SELECT " + FIELDS + " FROM project_acceptance_records WHERE id=? AND project_id=?"
                        + (lock ? " FOR UPDATE" : ""), (rs, i) -> row(rs), id, projectId)
                .stream().findFirst().orElse(null);
    }

    private static Row row(ResultSet rs) throws SQLException {
        var declared = new Declared(rs.getString("declared_model"),
                rs.getObject("declared_input_tokens") == null ? null : rs.getLong("declared_input_tokens"),
                rs.getObject("declared_output_tokens") == null ? null : rs.getLong("declared_output_tokens"),
                rs.getBigDecimal("declared_cost"), rs.getString("declared_cost_currency"),
                rs.getString("declared_cost_basis"), rs.getString("manual_interventions"));
        return new Row(rs.getString("id"), rs.getLong("project_id"), rs.getString("request_id"),
                rs.getString("request_sha"), rs.getLong("created_by"), rs.getString("merge_run_id"),
                rs.getString("requirement_title"), rs.getString("requirement_detail"), declared, rs.getString("status"),
                rs.getObject("signed_by") == null ? null : rs.getLong("signed_by"), time(rs, "signed_at"),
                rs.getString("sign_comment"), rs.getString("evidence_json"), rs.getString("evidence_sha256"),
                time(rs, "created_at"));
    }

    private static String time(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toString();
    }

    /** 规范化后的登记参数摘要：费用按数值比较（1.50 与 1.5 相同），标题去首尾空白。 */
    private String requestSha(AcceptanceController.Create body) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("mergeRunId", body.mergeRunId().toString());
        canonical.put("requirementTitle", body.requirementTitle().strip());
        canonical.put("requirementDetail", body.requirementDetail());
        canonical.put("declaredModel", body.declaredModel());
        canonical.put("declaredInputTokens", body.declaredInputTokens());
        canonical.put("declaredOutputTokens", body.declaredOutputTokens());
        canonical.put("declaredCost", body.declaredCost() == null ? null
                : body.declaredCost().stripTrailingZeros().toPlainString());
        canonical.put("declaredCostCurrency", body.declaredCostCurrency());
        canonical.put("declaredCostBasis", body.declaredCostBasis());
        canonical.put("manualInterventions", body.manualInterventions());
        return sha256(write(canonical));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("acceptance evidence is not serializable", e);
        }
    }

    /** 缺省按站点。只用于新汇总；旧冻结 JSON 的 null 不经过这里。 */
    private static String linkOf(String delivery) {
        return delivery == null || delivery.isBlank() ? "http" : delivery;
    }

    private static boolean healthyOn(List<ReleaseEvidence> releases, String environment, boolean consumer) {
        return releases.stream().anyMatch(release -> environment.equals(release.environment())
                && "healthy".equals(release.status())
                && consumer == "consumer".equals(release.delivery()));
    }

    private static boolean consumerOpen(List<ReleaseEvidence> releases, String environment) {
        boolean attempted = releases.stream().anyMatch(release -> environment.equals(release.environment())
                && "consumer".equals(release.delivery()));
        return attempted && !healthyOn(releases, environment, true);
    }

    private Evidence read(String value) {
        try {
            return json.readValue(value, Evidence.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("frozen acceptance evidence is unreadable", e);
        }
    }

    /**
     * 签收要钉住的是当时的报告字节，不是把可能含口令的输出再抄一份。
     * 分段正文里可以有换行和空字节，所以每段先标是否为空，再写长度。
     * 空字符串和没有这段不是同一段；只哈希终态 output 会漏掉后面的日志分段。
     */
    static String reportSha256(Integer exitCode, String output, List<ReportSegment> logs) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            field(digest, exitCode == null ? null : Integer.toString(exitCode));
            field(digest, output);
            for (ReportSegment log : logs) {
                field(digest, Integer.toString(log.seq()));
                field(digest, log.text());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private JobEvidence jobEvidence(long projectId, String jobId) {
        var rows = jdbc.query("""
                SELECT status, exit_code, commit_sha, output FROM project_runs
                WHERE project_id=? AND job_id=?
                """, (rs, i) -> new Object[] {rs.getString("status"),
                        rs.getObject("exit_code") == null ? null : rs.getInt("exit_code"),
                        rs.getString("commit_sha"), rs.getString("output")}, projectId, jobId);
        if (rows.isEmpty()) {
            return null;
        }
        var row = rows.getFirst();
        Integer exitCode = (Integer) row[1];
        String output = (String) row[3];
        // job_id 在作业表上唯一。这里的编号来自本项目的合并运行，别的作业的分段不会进来。
        var logs = jdbc.query("""
                SELECT seq, log_text FROM project_run_logs WHERE job_id=? ORDER BY seq
                """, (rs, i) -> new ReportSegment(rs.getInt("seq"), rs.getString("log_text")), jobId);
        return new JobEvidence(jobId, (String) row[0], exitCode, (String) row[2],
                reportSha256(exitCode, output, logs));
    }

    private static void field(MessageDigest digest, String value) {
        if (value == null) {
            digest.update((byte) 0);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) 1);
        digest.update(new byte[] {
                (byte) (bytes.length >>> 24),
                (byte) (bytes.length >>> 16),
                (byte) (bytes.length >>> 8),
                (byte) bytes.length});
        digest.update(bytes);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
