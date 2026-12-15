package cloide.server.module.operations;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 从告警详情里已经记下的健康版本和近 30 分钟发布写出草案。
 * Note: 告警诊断草案见 .agents/notes/implemented/architecture/2026-12-15-alert-diagnosis-review.md
 */
@Service
public class AlertDiagnosisService {
    public record Diagnosis(String diagnosisId, long alertId, long actorId, String releaseId, String service,
            String commitSha, String suggestedAction, String summary, String rationale, String source, String status,
            String actionId, LocalDateTime createdAt, LocalDateTime decidedAt) {}

    private record Stored(String diagnosisId, long alertId, long actorId, String releaseId, String service,
            String commitSha, String suggestedAction, String summary, String rationale, String source, String status,
            String actionId, String decisionRequestId, Long decidedBy, LocalDateTime createdAt,
            LocalDateTime decidedAt) {}

    private record Proposal(String releaseId, String service, String commitSha, String action, String summary,
            String rationale) {}

    private static final String SELECT = """
            SELECT diagnosis_id,alert_id,actor_id,release_id,service,commit_sha,suggested_action,summary,rationale,
                   source,status,action_id,decision_request_id,decided_by,created_at,decided_at
            FROM project_alert_diagnoses
            """;

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final OperationsService operations;
    private final Clock clock;

    public AlertDiagnosisService(JdbcTemplate jdbc, ProjectAccess access, OperationsService operations, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.operations = operations;
        this.clock = clock;
    }

    public List<Diagnosis> list(long project, long alertId) {
        access.requireRead(project);
        if (alertId < 1 || missing(project, alertId)) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return jdbc.query(SELECT + " WHERE project_id=? AND alert_id=? ORDER BY id DESC LIMIT 50",
                (rs, row) -> publicOf(read(rs)), project, alertId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Diagnosis draft(long project, long alertId, UUID requestId) {
        access.requireDeveloper(project);
        if (requestId == null || alertId < 1) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        long actor = access.principal().id();
        Stored existing = find(project, actor, requestId.toString());
        if (existing != null) {
            if (existing.alertId != alertId) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return publicOf(existing);
        }
        // detail 会在告警不属于本项目时拒绝。发布名单在这一刻冻结，之后的新发布不改这份草案。
        OperationsService.Detail detail = operations.detail(project, alertId);
        Proposal proposal = propose(detail);
        String diagnosisId = UUID.randomUUID().toString();
        LocalDateTime created = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.update("""
                    INSERT INTO project_alert_diagnoses
                      (diagnosis_id,project_id,alert_id,request_id,actor_id,release_id,service,commit_sha,
                       suggested_action,summary,rationale,source,status,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,'rules','drafted',?)
                    """, diagnosisId, project, alertId, requestId.toString(), actor, proposal.releaseId(),
                    proposal.service(), proposal.commitSha(), proposal.action(), proposal.summary(),
                    proposal.rationale(), created);
        } catch (DuplicateKeyException clash) {
            Stored again = find(project, actor, requestId.toString());
            if (again != null && again.alertId == alertId) {
                return publicOf(again);
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return publicOf(find(project, actor, requestId.toString()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Diagnosis accept(long project, long alertId, String diagnosisId, UUID requestId, Long buildNode) {
        access.requireDeveloper(project);
        if (requestId == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Stored row = lock(project, alertId, diagnosisId);
        long actor = access.principal().id();
        String request = requestId.toString();
        if (!"drafted".equals(row.status)) {
            return sameDecision(row, "accepted", actor, request);
        }
        if (!"repair".equals(row.suggestedAction) && !"rollback".equals(row.suggestedAction)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        if ("repair".equals(row.suggestedAction) != (buildNode != null)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        UUID release;
        try {
            release = UUID.fromString(row.releaseId);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        // 处置仍走原来的修复和回滚。发布编号和说明都用草案里冻结的，不改用调用方这次提交的。
        OperationsService.Action action = operations.act(project, alertId, new OperationsController.Request(
                requestId, row.suggestedAction, release, buildNode, row.rationale));
        return decide(project, row, "accepted", action.id(), actor, request);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Diagnosis reject(long project, long alertId, String diagnosisId, UUID requestId) {
        access.requireDeveloper(project);
        if (requestId == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Stored row = lock(project, alertId, diagnosisId);
        long actor = access.principal().id();
        String request = requestId.toString();
        if (!"drafted".equals(row.status)) {
            return sameDecision(row, "rejected", actor, request);
        }
        return decide(project, row, "rejected", null, actor, request);
    }

    private Diagnosis sameDecision(Stored row, String status, long actor, String request) {
        if (status.equals(row.status) && row.decisionRequestId != null && row.decisionRequestId.equals(request)
                && row.decidedBy != null && row.decidedBy == actor) {
            return publicOf(row);
        }
        throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
    }

    private Diagnosis decide(long project, Stored row, String status, String actionId, long actor, String request) {
        LocalDateTime decided = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int updated = jdbc.update("""
                UPDATE project_alert_diagnoses
                SET status=?,action_id=?,decision_request_id=?,decided_by=?,decided_at=?
                WHERE diagnosis_id=? AND status='drafted'
                """, status, actionId, request, actor, decided, row.diagnosisId);
        if (updated != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return publicOf(lock(project, row.alertId, row.diagnosisId));
    }

    private Stored lock(long project, long alertId, String diagnosisId) {
        List<Stored> rows = jdbc.query(SELECT + """
                 WHERE project_id=? AND alert_id=? AND diagnosis_id=? FOR UPDATE
                """, (rs, index) -> read(rs), project, alertId, diagnosisId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return rows.getFirst();
    }

    /** 未成为当时健康版本的发布优先建议修复；窗口内新成为健康版本的发布建议回滚。 */
    private static Proposal propose(OperationsService.Detail detail) {
        var healthy = detail.healthyAtAlert();
        var nearby = detail.nearby();
        var healthyIds = healthy.stream().map(OperationsService.Change::id).collect(Collectors.toSet());
        var stray = nearby.stream().filter(change -> !healthyIds.contains(change.id())).toList();
        if (!stray.isEmpty()) {
            OperationsService.Change recent = stray.getFirst();
            OperationsService.Change serving = healthy.stream()
                    .filter(change -> change.service().equals(recent.service())).findFirst().orElse(null);
            if (serving != null) {
                return repair(detail.alert(), serving, stray);
            }
            return observe(detail.alert(), null,
                    "近 30 分钟有发布，但告警时没有同服务的健康版本。不建立修复任务，也不回滚。");
        }
        var moved = nearby.stream().filter(change -> healthyIds.contains(change.id())).toList();
        if (!moved.isEmpty()) {
            OperationsService.Change recent = moved.getFirst();
            if (recent.previousHealthyId() != null && !recent.previousHealthyId().isBlank()) {
                return rollback(detail.alert(), recent);
            }
            return observe(detail.alert(), recent, "窗口内的健康发布没有上一健康版本。不建立修复任务，也不回滚。");
        }
        if (healthy.isEmpty()) {
            return observe(detail.alert(), null, "告警时没有健康发布。不建立修复任务，也不回滚。");
        }
        if (healthy.size() == 1) {
            return observe(detail.alert(), healthy.getFirst(), "近 30 分钟没有发布活动。不建立修复任务，也不回滚。");
        }
        return observe(detail.alert(), null, "多个服务当时在运行，近 30 分钟没有发布活动。不建立修复任务，也不回滚。");
    }

    private static Proposal repair(OperationsService.Alert alert, OperationsService.Change serving,
            List<OperationsService.Change> stray) {
        String summary = "告警 " + alert.id() + "（" + metric(alert) + "）当时正在服务的是发布 " + serving.id()
                + "，服务 " + serving.service() + "。近 30 分钟内还有未成为该健康版本的发布 " + names(stray) + "。";
        String rationale = "建议从该健康提交建立修复任务，并补上能复现这次告警的回归测试。草案只使用已经记下的发布，没有调用模型。";
        return bound(serving, "repair", summary, rationale);
    }

    private static Proposal rollback(OperationsService.Alert alert, OperationsService.Change serving) {
        String summary = "告警 " + alert.id() + "（" + metric(alert) + "）前 30 分钟内，发布 " + serving.id()
                + " 成为服务 " + serving.service() + " 的健康版本。窗口内没有别的未健康发布。";
        String rationale = "建议把该发布回滚到上一健康版本。草案只使用已经记下的发布，没有调用模型。";
        return bound(serving, "rollback", summary, rationale);
    }

    private static Proposal observe(OperationsService.Alert alert, OperationsService.Change release, String rationale) {
        String summary = release == null
                ? "告警 " + alert.id() + "（" + metric(alert) + "）当时没有可执行的发布。"
                : "告警 " + alert.id() + "（" + metric(alert) + "）当时的健康发布是 " + release.id()
                        + "，服务 " + release.service() + "。";
        return bound(release, "observe", summary, rationale);
    }

    private static Proposal bound(OperationsService.Change release, String action, String summary, String rationale) {
        if (summary.length() > 500 || rationale.isBlank() || rationale.length() > 1200) {
            throw new IllegalStateException("diagnosis text exceeds its column");
        }
        if (release == null) {
            return new Proposal(null, null, null, action, summary, rationale);
        }
        return new Proposal(release.id(), release.service(), release.commitSha(), action, summary, rationale);
    }

    private static String metric(OperationsService.Alert alert) {
        String value = alert.metric() == null ? "" : alert.metric();
        return value.length() > 32 ? value.substring(0, 32) : value;
    }

    private static String names(List<OperationsService.Change> changes) {
        String joined = changes.stream().limit(3).map(OperationsService.Change::id).collect(Collectors.joining("、"));
        if (changes.size() > 3) {
            return joined + " 等 " + changes.size() + " 个";
        }
        return joined;
    }

    private boolean missing(long project, long alertId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_alert_scopes WHERE project_id=? AND alert_id=?",
                Integer.class, project, alertId);
        return count == null || count == 0;
    }

    private Stored find(long project, long actor, String requestId) {
        List<Stored> rows = jdbc.query(SELECT + " WHERE project_id=? AND actor_id=? AND request_id=?",
                (rs, index) -> read(rs), project, actor, requestId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static Diagnosis publicOf(Stored row) {
        return new Diagnosis(row.diagnosisId, row.alertId, row.actorId, row.releaseId, row.service, row.commitSha,
                row.suggestedAction, row.summary, row.rationale, row.source, row.status, row.actionId,
                row.createdAt, row.decidedAt);
    }

    private static Stored read(ResultSet rs) throws SQLException {
        long decidedBy = rs.getLong("decided_by");
        return new Stored(rs.getString("diagnosis_id"), rs.getLong("alert_id"), rs.getLong("actor_id"),
                rs.getString("release_id"), rs.getString("service"), rs.getString("commit_sha"),
                rs.getString("suggested_action"), rs.getString("summary"), rs.getString("rationale"),
                rs.getString("source"), rs.getString("status"), rs.getString("action_id"),
                rs.getString("decision_request_id"), rs.wasNull() ? null : decidedBy,
                rs.getObject("created_at", LocalDateTime.class), rs.getObject("decided_at", LocalDateTime.class));
    }
}
