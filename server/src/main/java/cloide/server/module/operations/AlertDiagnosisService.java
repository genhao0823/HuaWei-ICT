package cloide.server.module.operations;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 从告警详情里已经记下的健康版本和近 30 分钟发布写出草案。
 * Note: 告警诊断草案见 .agents/notes/implemented/architecture/2026-12-15-alert-diagnosis-review.md
 */
@Service
public class AlertDiagnosisService {
    public record Diagnosis(String diagnosisId, long alertId, long actorId, String releaseId, String service,
            String commitSha, String suggestedAction, String summary, String rationale, String logExcerpt,
            String metricExcerpt, String recoveryExcerpt, String runtimeExcerpt, String source, String status,
            String actionId, LocalDateTime createdAt, LocalDateTime decidedAt) {}

    private record Stored(String diagnosisId, long alertId, long actorId, String releaseId, String service,
            String commitSha, String suggestedAction, String summary, String rationale, String logExcerpt,
            String metricExcerpt, String recoveryExcerpt, String runtimeExcerpt, String source, String status,
            String actionId, String decisionRequestId,
            Long decidedBy,
            LocalDateTime createdAt, LocalDateTime decidedAt) {}

    private record Proposal(String releaseId, String service, String commitSha, String action, String summary,
            String rationale, String source) {}

    private static final Logger log = LoggerFactory.getLogger(AlertDiagnosisService.class);
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern SHA_TEXT = Pattern.compile("\\b[0-9a-fA-F]{40}\\b");

    private static final String SELECT = """
            SELECT diagnosis_id,alert_id,actor_id,release_id,service,commit_sha,suggested_action,summary,rationale,
                   log_excerpt,metric_excerpt,recovery_excerpt,runtime_excerpt,source,status,action_id,
                   decision_request_id,decided_by,created_at,decided_at
            FROM project_alert_diagnoses
            """;

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final OperationsService operations;
    private final Clock clock;
    private final ObjectProvider<AlertDiagnosisAdvisor> advisors;
    private final TransactionTemplate transactions;

    public AlertDiagnosisService(JdbcTemplate jdbc, ProjectAccess access, OperationsService operations, Clock clock,
            ObjectProvider<AlertDiagnosisAdvisor> advisors, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.access = access;
        this.operations = operations;
        this.clock = clock;
        this.advisors = advisors;
        this.transactions = new TransactionTemplate(transactions);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public List<Diagnosis> list(long project, long alertId) {
        access.requireRead(project);
        if (alertId < 1 || missing(project, alertId)) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return jdbc.query(SELECT + " WHERE project_id=? AND alert_id=? ORDER BY id DESC LIMIT 50",
                (rs, row) -> publicOf(read(rs)), project, alertId);
    }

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
        // 模型调用放在写事务外面。发布名单、日志、指标和已记下的核验先读出来，模型不能改这组编号。
        OperationsService.Detail detail = operations.detail(project, alertId);
        String excerpt = DiagnosisLogExcerpt.load(jdbc, project, detail.alert());
        String metrics = DiagnosisMetricExcerpt.load(jdbc, detail.alert());
        String recovery = DiagnosisRecoveryExcerpt.load(jdbc, project, detail.alert());
        String runtime = DiagnosisRuntimeExcerpt.load(jdbc, project, detail.alert());
        Proposal proposal = choose(actor, detail, excerpt, metrics, recovery, runtime);
        Diagnosis stored = transactions.execute(status ->
                insert(project, alertId, requestId, actor, proposal, excerpt, metrics, recovery, runtime));
        if (stored == null) {
            throw new BusinessException(ErrorCode.DATABASE_ERROR);
        }
        return stored;
    }

    private Diagnosis insert(long project, long alertId, UUID requestId, long actor, Proposal proposal,
            String logExcerpt, String metricExcerpt, String recoveryExcerpt, String runtimeExcerpt) {
        Stored existing = find(project, actor, requestId.toString());
        if (existing != null) {
            if (existing.alertId != alertId) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return publicOf(existing);
        }
        if (!"rules".equals(proposal.source()) && !"model".equals(proposal.source())) {
            throw new IllegalStateException("diagnosis source");
        }
        String diagnosisId = UUID.randomUUID().toString();
        LocalDateTime created = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.update("""
                    INSERT INTO project_alert_diagnoses
                      (diagnosis_id,project_id,alert_id,request_id,actor_id,release_id,service,commit_sha,
                       suggested_action,summary,rationale,log_excerpt,metric_excerpt,recovery_excerpt,
                       runtime_excerpt,source,status,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, 'drafted',?)
                    """, diagnosisId, project, alertId, requestId.toString(), actor, proposal.releaseId(),
                    proposal.service(), proposal.commitSha(), proposal.action(), proposal.summary(),
                    proposal.rationale(), logExcerpt, metricExcerpt, recoveryExcerpt, runtimeExcerpt,
                    proposal.source(), created);
        } catch (DuplicateKeyException clash) {
            Stored again = find(project, actor, requestId.toString());
            if (again != null && again.alertId == alertId) {
                return publicOf(again);
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return publicOf(find(project, actor, requestId.toString()));
    }

    /** 模型的发布编号、提交和动作都必须落在已经记下的名单里，否则仍用规则草案。 */
    private Proposal choose(long actor, OperationsService.Detail detail, String logExcerpt, String metricExcerpt,
            String recoveryExcerpt, String runtimeExcerpt) {
        Proposal rules = propose(detail);
        AlertDiagnosisAdvisor advisor = advisors.getIfAvailable();
        if (advisor == null) {
            return rules;
        }
        try {
            Optional<AlertDiagnosisAdvisor.Choice> choice = advisor.advise(actor, detail, logExcerpt, metricExcerpt,
                    recoveryExcerpt, runtimeExcerpt);
            if (choice.isEmpty()) {
                return rules;
            }
            Proposal checked = checked(detail, choice.get());
            if (checked == null) {
                log.info("alert diagnosis model choice was not used, alertId={}", detail.alert().id());
                return rules;
            }
            return checked;
        } catch (RuntimeException ex) {
            log.info("alert diagnosis model choice was not used, alertId={}, reason={}",
                    detail.alert().id(), ex.getClass().getSimpleName());
            return rules;
        }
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
        // 和处置接口锁同一行告警，避免两份草案同时接受。同一告警只执行一次。
        if (jdbc.queryForList(
                "SELECT alert_id FROM project_alert_scopes WHERE project_id=? AND alert_id=? FOR UPDATE",
                Long.class, project, alertId).isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        Integer accepted = jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_alert_diagnoses
                WHERE project_id=? AND alert_id=? AND status='accepted'
                """, Integer.class, project, alertId);
        if (accepted != null && accepted > 0) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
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
                    .filter(change -> change.service().equals(recent.service())
                            && linkOf(change).equals(linkOf(recent)))
                    .findFirst().orElse(null);
            if (serving == null) {
                serving = healthy.stream()
                        .filter(change -> change.service().equals(recent.service())).findFirst().orElse(null);
            }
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
        if (healthy.stream().map(OperationsService.Change::service).distinct().count() == 1) {
            return observe(detail.alert(), null,
                    "同一服务的站点链接和消费者链接当时都在运行。近 30 分钟没有发布活动。不建立修复任务，也不回滚。");
        }
        return observe(detail.alert(), null, "多个服务当时在运行，近 30 分钟没有发布活动。不建立修复任务，也不回滚。");
    }

    /** 未记下投递方式的旧发布走站点链接。 */
    private static String linkOf(OperationsService.Change change) {
        return change.delivery() == null || change.delivery().isBlank() ? "http" : change.delivery();
    }

    private static Proposal repair(OperationsService.Alert alert, OperationsService.Change serving,
            List<OperationsService.Change> stray) {
        String summary = "告警 " + alert.id() + "（" + metric(alert) + "）当时正在服务的是发布 " + serving.id()
                + "，服务 " + serving.service() + "，投递方式 " + linkOf(serving)
                + "。近 30 分钟内还有未成为该健康版本的发布 " + names(stray) + "。";
        String rationale = "建议从该健康提交建立修复任务，并补上能复现这次告警的回归测试。草案只使用已经记下的发布，没有调用模型。";
        return bound(serving, "repair", summary, rationale, "rules");
    }

    private static Proposal rollback(OperationsService.Alert alert, OperationsService.Change serving) {
        String summary = "告警 " + alert.id() + "（" + metric(alert) + "）前 30 分钟内，发布 " + serving.id()
                + " 成为服务 " + serving.service() + " 的 " + linkOf(serving) + " 健康版本。窗口内没有别的未健康发布。";
        String rationale = "建议把该发布回滚到上一健康版本。草案只使用已经记下的发布，没有调用模型。";
        return bound(serving, "rollback", summary, rationale, "rules");
    }

    private static Proposal observe(OperationsService.Alert alert, OperationsService.Change release, String rationale) {
        String summary = release == null
                ? "告警 " + alert.id() + "（" + metric(alert) + "）当时没有可执行的发布。"
                : "告警 " + alert.id() + "（" + metric(alert) + "）当时的健康发布是 " + release.id()
                        + "，服务 " + release.service() + "，投递方式 " + linkOf(release) + "。";
        return bound(release, "observe", summary, rationale, "rules");
    }

    private static Proposal checked(OperationsService.Detail detail, AlertDiagnosisAdvisor.Choice choice) {
        if (choice == null || !Set.of("repair", "rollback", "observe").contains(choice.action())) {
            return null;
        }
        String summary = clean(choice.summary(), 500);
        String rationale = clean(choice.rationale(), 1200);
        if (summary == null || rationale == null || mentionsForeignId(summary + " " + rationale, detail)) {
            return null;
        }
        if ("observe".equals(choice.action())) {
            if (choice.releaseId() == null || choice.releaseId().isBlank()) {
                return new Proposal(null, null, null, "observe", summary, rationale, "model");
            }
            OperationsService.Change release = findRelease(detail, choice.releaseId(), false);
            if (release == null) {
                return null;
            }
            return bound(release, "observe", summary, rationale, "model");
        }
        OperationsService.Change release = findRelease(detail, choice.releaseId(), true);
        if (release == null) {
            return null;
        }
        if ("rollback".equals(choice.action())
                && (release.previousHealthyId() == null || release.previousHealthyId().isBlank())) {
            return null;
        }
        return bound(release, choice.action(), summary, rationale, "model");
    }

    private static OperationsService.Change findRelease(OperationsService.Detail detail, String releaseId, boolean healthyOnly) {
        if (releaseId == null) {
            return null;
        }
        for (OperationsService.Change change : detail.healthyAtAlert()) {
            if (change.id() != null && releaseId.equalsIgnoreCase(change.id())) {
                return change;
            }
        }
        if (healthyOnly) {
            return null;
        }
        for (OperationsService.Change change : detail.nearby()) {
            if (change.id() != null && releaseId.equalsIgnoreCase(change.id())) {
                return change;
            }
        }
        return null;
    }

    private static boolean mentionsForeignId(String text, OperationsService.Detail detail) {
        Set<String> releases = new HashSet<>();
        Set<String> commits = new HashSet<>();
        for (OperationsService.Change change : detail.healthyAtAlert()) {
            remember(releases, commits, change);
        }
        for (OperationsService.Change change : detail.nearby()) {
            remember(releases, commits, change);
        }
        Matcher uuids = UUID_TEXT.matcher(text);
        while (uuids.find()) {
            if (!releases.contains(uuids.group().toLowerCase())) {
                return true;
            }
        }
        Matcher shas = SHA_TEXT.matcher(text);
        while (shas.find()) {
            if (!commits.contains(shas.group().toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    private static void remember(Set<String> releases, Set<String> commits, OperationsService.Change change) {
        if (change.id() != null) {
            releases.add(change.id().toLowerCase());
        }
        if (change.previousHealthyId() != null) {
            releases.add(change.previousHealthyId().toLowerCase());
        }
        if (change.commitSha() != null) {
            commits.add(change.commitSha().toLowerCase());
        }
    }

    private static String clean(String value, int max) {
        if (value == null) {
            return null;
        }
        String cleaned = value.replaceAll("\\p{Cntrl}+", " ").strip().replaceAll(" {2,}", " ");
        if (cleaned.isBlank() || cleaned.length() > max) {
            return null;
        }
        return cleaned;
    }

    private static Proposal bound(OperationsService.Change release, String action, String summary, String rationale,
            String source) {
        if (summary.length() > 500 || rationale.isBlank() || rationale.length() > 1200) {
            throw new IllegalStateException("diagnosis text exceeds its column");
        }
        if (release == null) {
            return new Proposal(null, null, null, action, summary, rationale, source);
        }
        return new Proposal(release.id(), release.service(), release.commitSha(), action, summary, rationale, source);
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
                row.suggestedAction, row.summary, row.rationale, row.logExcerpt, row.metricExcerpt,
                row.recoveryExcerpt, row.runtimeExcerpt, row.source, row.status, row.actionId, row.createdAt,
                row.decidedAt);
    }

    private static Stored read(ResultSet rs) throws SQLException {
        long decidedBy = rs.getLong("decided_by");
        return new Stored(rs.getString("diagnosis_id"), rs.getLong("alert_id"), rs.getLong("actor_id"),
                rs.getString("release_id"), rs.getString("service"), rs.getString("commit_sha"),
                rs.getString("suggested_action"), rs.getString("summary"), rs.getString("rationale"),
                rs.getString("log_excerpt"), rs.getString("metric_excerpt"), rs.getString("recovery_excerpt"),
                rs.getString("runtime_excerpt"), rs.getString("source"),
                rs.getString("status"), rs.getString("action_id"),
                rs.getString("decision_request_id"), rs.wasNull() ? null : decidedBy,
                rs.getObject("created_at", LocalDateTime.class), rs.getObject("decided_at", LocalDateTime.class));
    }
}
