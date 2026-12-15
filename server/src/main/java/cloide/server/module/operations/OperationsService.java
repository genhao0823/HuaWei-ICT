package cloide.server.module.operations;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.alert.service.AlertTriggeredEvent;
import cloide.server.module.coding.CodingController;
import cloide.server.module.coding.CodingService;
import cloide.server.module.metrics.service.MetricsService;
import cloide.server.module.metrics.vo.DiskSampleVo;
import cloide.server.module.metrics.vo.ServerResourcesSnapshotVo;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.release.ReleaseService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OperationsService {
    public record ServiceNode(String environment, long serverId, String nodeName, String agentStatus, String service,
            String desiredRelease, String desiredSha, String desiredStatus, String healthyRelease, String healthySha,
            LocalDateTime lastHealthyAt, String role, Long instanceId, String instancePath, String productImage,
            Long directoryFreeBytes, LocalDateTime directorySampledAt, String delivery) {}
    public record MiddlewarePlacement(long instanceId, String name, String kind, String instancePath,
            String productImage, Long directoryFreeBytes, LocalDateTime directorySampledAt) {}
    public record Alert(long id, long serverId, String environment, String metric, String level, String status,
            BigDecimal currentValue, BigDecimal thresholdValue, LocalDateTime triggeredAt, LocalDateTime resolvedAt) {}
    public record Change(String id, String service, String status, String sha256, String repository, String commitSha,
            String previousHealthyId, LocalDateTime claimedAt, LocalDateTime reportedAt, LocalDateTime matchedAt,
            String delivery) {}
    public record Action(String id, long alertId, long actorId, String action, String releaseId, Long buildNode,
            String rationale, String resultId, String resultStatus, LocalDateTime createdAt) {}
    public record Recovery(String operationId, long actorId, long serverId, String action, String status,
            String outcome, String lastError, LocalDateTime finishedAt) {}
    public record Detail(Alert alert, List<Change> nearby, List<Change> healthyAtAlert, List<Action> actions,
            List<Recovery> recoveries, List<MiddlewarePlacement> middleware) {}
    public record ServiceDependency(long id, String environment, String service, long instanceId, String instanceName,
            String kind, long serverId, String instancePath, LocalDateTime recordedAt) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final CodingService coding;
    private final ReleaseService releases;
    private final Clock clock;
    private final MetricsService metrics;

    private static final String ALERT = """
            SELECT s.alert_id AS id,s.server_id,s.environment,s.metric,s.level,COALESCE(a.status,'archived') AS status,
                   s.current_value,s.threshold_value,s.triggered_at,a.resolved_at
            FROM project_alert_scopes s LEFT JOIN alert_records a ON a.id=s.alert_id AND a.server_id=s.server_id
            WHERE s.project_id=?
            """;
    private static final String CHANGE = """
            SELECT r.id,r.service,r.status,a.sha256,a.repository,a.commit_sha,r.previous_healthy_id,r.claimed_at,r.reported_at,
                   CASE WHEN r.reported_at < ? THEN r.reported_at ELSE r.claimed_at END AS matched_at,r.delivery
            FROM project_releases r JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
            WHERE r.project_id=? AND r.server_id=? AND r.environment=?
            """;
    private static final String ACTION = """
            SELECT h.id,h.alert_id,h.actor_id,h.action,h.release_id,h.build_node,h.rationale,h.result_id,h.created_at,
                   COALESCE(r.status,t.status) AS result_status
            FROM project_alert_actions h
            LEFT JOIN project_releases r ON h.action='rollback' AND r.id=h.result_id AND r.project_id=h.project_id
            LEFT JOIN project_coding_tasks t ON h.action='repair' AND t.task_id=h.result_id AND t.project_id=h.project_id
            WHERE h.project_id=?
            """;
    private static final String HEALTHY_AT_TIME = """
             AND r.status='healthy' AND r.reported_at < ? AND NOT EXISTS (
               SELECT 1 FROM project_releases later WHERE later.project_id=r.project_id AND later.environment=r.environment
               AND later.server_id=r.server_id AND later.service=r.service AND later.delivery=r.delivery
               AND later.generation>r.generation AND later.status='healthy' AND later.reported_at < ?)
            """;

    // This synchronous event is published within alert evaluation's database transaction.
    // Old alerts without a captured owner stay in the admin-only global history after upgrade.
    @EventListener
    public void capture(AlertTriggeredEvent event) {
        jdbc.update("""
                INSERT INTO project_alert_scopes(alert_id,project_id,server_id,environment,metric,level,
                    current_value,threshold_value,triggered_at)
                SELECT a.id,n.project_id,n.server_id,n.environment,a.metric,a.level,a.current_value,a.threshold_value,a.triggered_at
                FROM project_nodes n JOIN servers s ON s.id=n.server_id AND s.deleted=0
                JOIN alert_records a ON a.server_id=n.server_id AND a.id=? WHERE n.server_id=?
                """,event.record().getId(),event.serverId());
    }

    @Scheduled(initialDelay=300000, fixedDelay=300000)
    public void pruneExpiredUnworkedAlerts() {
        jdbc.update("""
                DELETE FROM project_alert_scopes WHERE NOT EXISTS (
                    SELECT 1 FROM alert_records a WHERE a.id=project_alert_scopes.alert_id)
                AND NOT EXISTS (SELECT 1 FROM project_alert_actions h
                    WHERE h.project_id=project_alert_scopes.project_id AND h.alert_id=project_alert_scopes.alert_id)
                LIMIT 1000
                """);
    }

    public List<ServiceNode> topology(long project) {
        access.requireRead(project);
        var releases = jdbc.query("""
                SELECT n.environment,n.server_id,s.name AS node_name,s.agent_status,d.service,d.id AS desired_release,
                       da.sha256 AS desired_sha,d.status AS desired_status,h.id AS healthy_release,
                       ha.sha256 AS healthy_sha,h.reported_at AS last_healthy_at,
                       'release' AS role,NULL AS instance_id,NULL AS instance_path,NULL AS product_image,
                       NULL AS directory_free_bytes,NULL AS directory_sampled_at,d.delivery AS delivery
                FROM project_nodes n JOIN servers s ON s.id=n.server_id AND s.deleted=0
                LEFT JOIN project_releases d ON d.project_id=n.project_id AND d.server_id=n.server_id AND d.environment=n.environment
                  AND NOT EXISTS (SELECT 1 FROM project_releases later WHERE later.project_id=d.project_id
                    AND later.server_id=d.server_id AND later.environment=d.environment AND later.service=d.service
                    AND later.delivery=d.delivery AND later.generation>d.generation)
                LEFT JOIN project_artifacts da ON da.id=d.artifact_id AND da.project_id=n.project_id
                LEFT JOIN project_releases h ON h.project_id=n.project_id AND h.server_id=n.server_id AND h.environment=n.environment
                  AND h.service=d.service AND h.delivery=d.delivery AND h.status='healthy' AND NOT EXISTS (
                    SELECT 1 FROM project_releases later WHERE later.project_id=h.project_id AND later.server_id=h.server_id
                    AND later.environment=h.environment AND later.service=h.service AND later.delivery=h.delivery
                    AND later.status='healthy' AND later.generation>h.generation)
                LEFT JOIN project_artifacts ha ON ha.id=h.artifact_id AND ha.project_id=n.project_id
                WHERE n.project_id=? ORDER BY n.environment,n.server_id,d.service,d.delivery
                """,new DataClassRowMapper<>(ServiceNode.class),project);
        var samples = new HashMap<Long, Optional<ServerResourcesSnapshotVo>>();
        var middleware = jdbc.query("""
                SELECT n.environment,n.server_id,s.name AS node_name,s.agent_status,i.kind AS service,
                       i.name AS desired_release,i.id AS instance_id,i.instance_path,b.evidence_json
                FROM project_middleware_instances i
                JOIN project_nodes n ON n.project_id=i.project_id AND n.server_id=i.server_id
                JOIN servers s ON s.id=i.server_id AND s.deleted=0
                LEFT JOIN project_middleware_operations b ON b.id=(
                    SELECT MAX(o.id) FROM project_middleware_operations o
                    WHERE o.project_id=i.project_id AND o.instance_id=i.id AND o.action='backup' AND o.status='succeeded')
                WHERE i.project_id=? ORDER BY n.environment,n.server_id,i.kind,i.name
                """, (rs, row) -> {
                    String path = rs.getString("instance_path");
                    DirectorySpace space = directorySpace(rs.getLong("server_id"), path, samples);
                    return new ServiceNode(rs.getString("environment"), rs.getLong("server_id"),
                            rs.getString("node_name"), rs.getString("agent_status"), rs.getString("service"),
                            rs.getString("desired_release"), null, "registered", null, null, null, "middleware",
                            rs.getLong("instance_id"), path, productImage(rs.getString("evidence_json")),
                            space.freeBytes(), space.sampledAt(), null);
                }, project);
        var all = new ArrayList<ServiceNode>(releases.size() + middleware.size());
        all.addAll(releases);
        all.addAll(middleware);
        return all;
    }

    public List<Alert> alerts(long project, long before, int limit) {
        access.requireRead(project);
        if (before < 0 || limit < 1 || limit > 100) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        return jdbc.query(ALERT+" AND (?=0 OR s.alert_id<?) ORDER BY s.alert_id DESC LIMIT ?",
                new DataClassRowMapper<>(Alert.class),project,before,before,limit);
    }

    private Alert alert(long project, long id) {
        return jdbc.query(ALERT+" AND s.alert_id=?",new DataClassRowMapper<>(Alert.class),project,id)
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    public Detail detail(long project, long id) {
        access.requireRead(project);
        Alert a = alert(project,id);
        // Alert timestamps have second precision. Include events in that same recorded second.
        LocalDateTime end = a.triggeredAt.plusSeconds(1);
        var nearby = jdbc.query(CHANGE+"""
                 AND ((r.claimed_at>=? AND r.claimed_at<?) OR (r.reported_at>=? AND r.reported_at<?))
                 ORDER BY matched_at DESC,r.generation DESC LIMIT 50
                """,new DataClassRowMapper<>(Change.class),end,project,a.serverId,a.environment,
                a.triggeredAt.minusMinutes(30),end,a.triggeredAt.minusMinutes(30),end);
        var healthy = jdbc.query(CHANGE+HEALTHY_AT_TIME+" ORDER BY r.service",
                new DataClassRowMapper<>(Change.class),end,project,a.serverId,a.environment,end,end);
        var actions = jdbc.query(ACTION+" AND h.alert_id=? ORDER BY h.created_at DESC,h.id DESC",
                new DataClassRowMapper<>(Action.class),project,id);
        var recoveries = jdbc.query("""
                SELECT operation_id,actor_id,server_id,action,status,last_error,finished_at
                FROM project_middleware_operations WHERE project_id=? AND alert_id=?
                ORDER BY created_at DESC,operation_id DESC LIMIT 50
                """, (rs, row) -> new Recovery(rs.getString("operation_id"), rs.getLong("actor_id"),
                rs.getLong("server_id"), rs.getString("action"), rs.getString("status"),
                "succeeded".equals(rs.getString("status")) && "restore".equals(rs.getString("action"))
                        ? "restored_verified" : null,
                rs.getString("last_error"), rs.getObject("finished_at", LocalDateTime.class)), project, id);
        // 容量只认节点磁盘告警。CPU、内存等不把中间件算进去。
        var placed = "disk".equals(a.metric()) ? placements(project, a.serverId()) : List.<MiddlewarePlacement>of();
        return new Detail(a, nearby, healthy, actions, recoveries, placed);
    }

    private List<MiddlewarePlacement> placements(long project, long serverId) {
        var samples = new HashMap<Long, Optional<ServerResourcesSnapshotVo>>();
        return jdbc.query("""
                SELECT i.id,i.name,i.kind,i.instance_path,b.evidence_json
                FROM project_middleware_instances i
                LEFT JOIN project_middleware_operations b ON b.id=(
                    SELECT MAX(o.id) FROM project_middleware_operations o
                    WHERE o.project_id=i.project_id AND o.instance_id=i.id AND o.action='backup' AND o.status='succeeded')
                WHERE i.project_id=? AND i.server_id=? ORDER BY i.kind,i.name
                """, (rs, row) -> {
                    String path = rs.getString("instance_path");
                    DirectorySpace space = directorySpace(serverId, path, samples);
                    return new MiddlewarePlacement(rs.getLong("id"), rs.getString("name"), rs.getString("kind"),
                            path, productImage(rs.getString("evidence_json")), space.freeBytes(), space.sampledAt());
                }, project, serverId);
    }

    private DirectorySpace directorySpace(long serverId, String instancePath,
            HashMap<Long, Optional<ServerResourcesSnapshotVo>> samples) {
        Optional<ServerResourcesSnapshotVo> snap = samples.computeIfAbsent(serverId, id -> {
            Optional<ServerResourcesSnapshotVo> found = metrics.latestResources(id);
            return found == null ? Optional.empty() : found;
        });
        if (snap.isEmpty() || snap.get().disks() == null) {
            return DirectorySpace.NONE;
        }
        String path = trimMount(instancePath);
        DiskSampleVo best = null;
        String bestMount = null;
        for (DiskSampleVo disk : snap.get().disks()) {
            if (disk == null || disk.free() == null || disk.free() < 0 || disk.mountPoint() == null) {
                continue;
            }
            String mount = trimMount(disk.mountPoint());
            if (!covers(mount, path) || (bestMount != null && mount.length() <= bestMount.length())) {
                continue;
            }
            best = disk;
            bestMount = mount;
        }
        if (best == null) {
            return DirectorySpace.NONE;
        }
        LocalDateTime sampled = snap.get().collectedAt() == null ? null
                : LocalDateTime.ofInstant(snap.get().collectedAt().toInstant(), ZoneOffset.UTC);
        return new DirectorySpace(best.free(), sampled);
    }

    /** 挂载点必须是目录本身或它的上级，/srv 不能算进 /srv2。 */
    private static boolean covers(String mount, String path) {
        if (mount == null || path == null || mount.isEmpty() || path.isEmpty()) {
            return false;
        }
        if (mount.equals(path)) {
            return true;
        }
        String prefix = "/".equals(mount) ? "/" : mount + "/";
        return path.startsWith(prefix);
    }

    private static String trimMount(String path) {
        if (path == null) {
            return null;
        }
        String trimmed = path.strip();
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private record DirectorySpace(Long freeBytes, LocalDateTime sampledAt) {
        private static final DirectorySpace NONE = new DirectorySpace(null, null);
    }

    private static String productImage(String evidence) {
        if (evidence == null || evidence.isBlank()) {
            return null;
        }
        try {
            JsonNode value = JSON.readTree(evidence).get("productImage");
            if (value == null || !value.isTextual()) {
                return null;
            }
            String text = value.textValue();
            if (text.isBlank() || text.length() > 200 || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
                return null;
            }
            return text;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Action act(long project, long alertId, OperationsController.Request req) {
        access.requireDeveloper(project);
        if (!"repair".equals(req.action())) access.requireOwner(project);
        boolean repair = "repair".equals(req.action());
        if (repair != (req.buildNode()!=null)) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        if (jdbc.queryForList("SELECT alert_id FROM project_alert_scopes WHERE project_id=? AND alert_id=? FOR UPDATE",
                Long.class,project,alertId).isEmpty()) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        long actor = access.principal().id();
        String request = req.requestId().toString();
        String source = req.releaseId().toString();
        String reason = req.rationale().strip();
        var previous = jdbc.query(ACTION+" AND h.actor_id=? AND h.request_id=?",new DataClassRowMapper<>(Action.class),
                project,actor,request);
        if (!previous.isEmpty()) {
            Action row = previous.getFirst();
            if (row.alertId != alertId || !row.action.equals(req.action()) || !row.releaseId.equals(source)
                    || !Objects.equals(row.buildNode,req.buildNode()) || !row.rationale.equals(reason)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return row;
        }
        Detail detail = detail(project,alertId);
        Change change = detail.healthyAtAlert.stream().filter(c -> c.id.equals(source)).findFirst().orElse(null);
        if (change == null && "confirm_cause".equals(req.action())) {
            change = detail.nearby.stream().filter(c -> c.id.equals(source)).findFirst().orElse(null);
        }
        if (change == null) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        // Separate our idempotency namespace from requests made directly to the coding/release API.
        UUID childRequest = UUID.nameUUIDFromBytes(("cloide-alert-action/" + project + "/" + actor + "/" + request)
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        String result = switch (req.action()) {
            case "repair" -> {
                // 编码任务只看见这段提示。发布编号不说明是站点还是消费者，链接从记下的投递方式抄，空的旧行按 http。
                String link = change.delivery() == null || change.delivery().isBlank() ? "http" : change.delivery();
                String prompt = "调查告警 " + alertId + "（" + detail.alert.metric + "），核实与发布 " + source
                        + "（投递方式 " + link + "）的关系，为确认的缺陷添加回归测试并提出修复。操作者说明：" + reason;
                yield coding.create(project,new CodingController.Create(childRequest,req.buildNode(),change.repository,
                        change.commitSha,prompt,"build",false,null)).taskId();
            }
            case "rollback" -> releases.rollback(project,detail.alert.environment,source,new ReleaseService.Retry(childRequest)).id();
            case "confirm_cause" -> null;
            default -> throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        };
        String actionId = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                INSERT INTO project_alert_actions(id,alert_id,project_id,actor_id,request_id,action,release_id,
                        build_node,rationale,result_id,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """,actionId,alertId,project,actor,request,req.action(),source,req.buildNode(),reason,result,
                LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        } catch (DuplicateKeyException clash) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return jdbc.queryForObject(ACTION+" AND h.id=?",new DataClassRowMapper<>(Action.class),project,actionId);
    }

    private static final String DEPENDENCY = """
            SELECT d.id,d.environment,d.service,d.instance_id,i.name AS instance_name,i.kind,i.server_id,
                   i.instance_path,d.recorded_at
            FROM project_service_dependencies d
            JOIN project_middleware_instances i ON i.id=d.instance_id AND i.project_id=d.project_id
            """;

    public List<ServiceDependency> dependencies(long project) {
        access.requireRead(project);
        return jdbc.query(DEPENDENCY + " WHERE d.project_id=? ORDER BY d.environment,d.service,i.kind,i.name",
                new DataClassRowMapper<>(ServiceDependency.class), project);
    }

    @Transactional
    public ServiceDependency recordDependency(long project, String environment, String service, long instanceId) {
        access.requireDeveloper(project);
        if (environment == null || !java.util.Set.of("dev", "test", "prod").contains(environment)
                || service == null || service.isBlank() || service.length() > 64 || service.chars().anyMatch(c -> c < 0x20)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Integer targets = jdbc.queryForObject("""
                SELECT COUNT(*) FROM release_targets WHERE project_id=? AND environment=? AND service=?
                """, Integer.class, project, environment, service);
        if (targets == null || targets == 0) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        String nodeEnvironment = jdbc.query("""
                SELECT n.environment FROM project_middleware_instances i
                JOIN servers s ON s.id=i.server_id AND s.deleted=0
                JOIN project_nodes n ON n.server_id=i.server_id AND n.project_id=i.project_id
                WHERE i.project_id=? AND i.id=?
                """, (rs, row) -> rs.getString("environment"), project, instanceId).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        // 一条依赖只留在同一个环境里。测试上的服务不能指向只分配给生产的库。
        if (!environment.equals(nodeEnvironment)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        LocalDateTime recorded = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.update("""
                    INSERT INTO project_service_dependencies
                        (project_id,environment,service,instance_id,actor_id,recorded_at)
                    VALUES (?,?,?,?,?,?)
                    """, project, environment, service, instanceId, access.principal().id(), recorded);
        } catch (DuplicateKeyException existing) {
            // 同一条边再记一次，返回原来的记录。
        }
        return jdbc.queryForObject(DEPENDENCY + " WHERE d.project_id=? AND d.environment=? AND d.service=? AND d.instance_id=?",
                new DataClassRowMapper<>(ServiceDependency.class), project, environment, service, instanceId);
    }

    @Transactional
    public ServiceDependency removeDependency(long project, long dependencyId) {
        access.requireDeveloper(project);
        if (dependencyId < 1) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        List<ServiceDependency> rows = jdbc.query(DEPENDENCY + " WHERE d.project_id=? AND d.id=?",
                new DataClassRowMapper<>(ServiceDependency.class), project, dependencyId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        jdbc.update("DELETE FROM project_service_dependencies WHERE project_id=? AND id=?", project, dependencyId);
        return rows.getFirst();
    }
}
