package cloide.server.module.coding;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.sse.ProjectEventStreamManager;
import cloide.server.common.sse.ProjectEventStreamManager.Poll;
import cloide.server.common.sse.ProjectEventStreamManager.StreamEvent;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.server.service.ServerDrains;
import cloide.server.module.gateway.ModelGatewayService;
import cloide.server.module.repository.SourceBaselineService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CodingService {
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ObjectMapper json;
    private final Clock clock;
    private final SourceBaselineService baselines;
    // 切片测试可能不装配网关；未装配时编码任务保持原有本地凭据行为。
    private final ObjectProvider<ModelGatewayService> modelGateway;
    private static final String SELECT_TASK = """
            SELECT task_id,project_id,server_id,created_by,repository,base_sha,prompt,permission_mode,
                   plan_only,status,last_seq,approval_id,approval_decision,worker_id,snapshot_id,
                   approval_requested_at,approval_expires_at,parent_task_id
                   FROM project_coding_tasks WHERE
            """;
    private static final Set<String> ACTIVE = Set.of("running","awaiting_approval","cancelling");
    private static final Set<String> OUTCOMES = Set.of("ready_for_review","cancelled","failed","uncertain");
    private static final Set<String> OPEN_PARENT = Set.of("queued","running","awaiting_approval");
    private static final Set<String> CANCELLED_ANCESTOR = Set.of("cancelling","cancelled");
    /** 待决变更审批的固定有效期。过期后不能再批准，节点会收到拒绝结果继续任务。 */
    private static final Duration APPROVAL_TTL = Duration.ofMinutes(30);

    public record Task(String taskId, long projectId, long serverId, long createdBy, String repository, String baseSha,
            String prompt, String mode, boolean plan, String status, int lastSeq, String approvalId, Boolean decision,
            String snapshotId, LocalDateTime approvalRequestedAt, LocalDateTime approvalExpiresAt, String parentTaskId) {
        public Task(String taskId, long projectId, long serverId, long createdBy, String repository, String baseSha,
                String prompt, String mode, boolean plan, String status, int lastSeq, String approvalId,
                Boolean decision, String snapshotId, LocalDateTime approvalRequestedAt,
                LocalDateTime approvalExpiresAt) {
            this(taskId, projectId, serverId, createdBy, repository, baseSha, prompt, mode, plan, status, lastSeq,
                    approvalId, decision, snapshotId, approvalRequestedAt, approvalExpiresAt, null);
        }
    }
    /** 子任务受父任务状态、目标节点、基准与嵌套深度约束时返回的结构化原因。 */
    public record SubtaskGate(String parentTaskId, String parentStatus, String reason) {}
    /** 子任务试图比父任务更宽松时返回的结构化原因。 */
    public record PermissionNarrowing(String parentMode, boolean parentPlan, String effectiveMode,
            boolean effectivePlan, String reason) {}
    public record Event(int seq, JsonNode event) {}
    private record Row(Task task,String worker) {}
    private static Row row(ResultSet rs, int ignored) throws SQLException {
        boolean allow = rs.getBoolean("approval_decision");
        Boolean decision = rs.wasNull() ? null : allow;
        return new Row(new Task(rs.getString("task_id"), rs.getLong("project_id"), rs.getLong("server_id"),
                rs.getLong("created_by"), rs.getString("repository"), rs.getString("base_sha"), rs.getString("prompt"),
                rs.getString("permission_mode"), rs.getBoolean("plan_only"), rs.getString("status"), rs.getInt("last_seq"),
                rs.getString("approval_id"), decision, rs.getString("snapshot_id"),
                rs.getObject("approval_requested_at", LocalDateTime.class),
                rs.getObject("approval_expires_at", LocalDateTime.class), rs.getString("parent_task_id")),
                rs.getString("worker_id"));
    }
    private static BusinessException invalid() { return new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER); }
    private static BusinessException conflict() { return new BusinessException(ErrorCode.RESOURCE_CONFLICT); }
    private static BusinessException missing() { return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND); }
    private static BusinessException subtaskConflict(String parentTaskId, String parentStatus, String reason) {
        return new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                new SubtaskGate(parentTaskId, parentStatus, reason));
    }
    private static int modeRank(String mode) {
        return switch (mode) {
            case "build" -> 1;
            case "guarded" -> 2;
            case "yolo" -> 3;
            default -> throw invalid();
        };
    }
    private List<Row> rows(String where,Object... params) {
        return jdbc.query(SELECT_TASK + where,CodingService::row,params);
    }
    private Row lookup(long projectId, UUID id, boolean lock) {
        return rows("project_id=? AND task_id=?" + (lock ? " FOR UPDATE" : ""),projectId,id.toString())
                .stream().findFirst().orElseThrow(CodingService::missing);
    }
    private Row nodeRow(long node,UUID id) {
        return rows("server_id=? AND task_id=? FOR UPDATE",node,id.toString()).stream().findFirst()
                .orElseThrow(CodingService::missing);
    }

    @Transactional
    public Task create(long projectId,CodingController.Create body) {
        access.requireRun(projectId,body.serverId());
        long user = access.principal().id();
        String expectedParentTaskId = body.parentTaskId() == null ? null : body.parentTaskId().toString();
        String mode;
        boolean plan;
        SourceBaselineService.Resolution baseline;
        if (body.parentTaskId() == null) {
            mode = body.mode() == null ? "build" : body.mode();
            plan = body.plan() != null && body.plan();
            baseline = baselines.resolve(projectId, body.serverId(), body.snapshotId(), body.repository(), body.baseSha());
        } else {
            Task parent = lookup(projectId, body.parentTaskId(), true).task();
            if (parent.createdBy() != user) access.requireOwner(projectId);
            if (!OPEN_PARENT.contains(parent.status())) {
                throw subtaskConflict(expectedParentTaskId, parent.status(), "parent_not_open");
            }
            if (parentDepth(projectId, parent) >= 3) {
                throw subtaskConflict(expectedParentTaskId, parent.status(), "subtask_depth_exceeded");
            }
            if (body.serverId() != parent.serverId()) {
                throw subtaskConflict(expectedParentTaskId, parent.status(), "parent_target_mismatch");
            }
            boolean inheritsBaseline = body.snapshotId() == null && body.repository() == null && body.baseSha() == null;
            if (inheritsBaseline) {
                if (parent.snapshotId() != null) {
                    baseline = baselines.resolve(projectId, parent.serverId(), parent.snapshotId(),
                            parent.repository(), parent.baseSha());
                } else {
                    baseline = new SourceBaselineService.Resolution(null, 0L, parent.repository(), parent.baseSha(),
                            null, 0L, null);
                }
            } else {
                baseline = baselines.resolve(projectId, body.serverId(), body.snapshotId(), body.repository(),
                        body.baseSha());
                boolean mismatch = !baseline.repository().equals(parent.repository())
                        || !baseline.commitSha().equals(parent.baseSha())
                        || (parent.snapshotId() != null
                                && !Objects.equals(baseline.snapshotId(), parent.snapshotId()));
                if (mismatch) {
                    throw subtaskConflict(expectedParentTaskId, parent.status(), "parent_baseline_mismatch");
                }
            }
            mode = body.mode() == null ? parent.mode() : body.mode();
            plan = body.plan() == null ? parent.plan() : body.plan();
            if (modeRank(mode) > modeRank(parent.mode())) {
                throw new BusinessException(ErrorCode.FORBIDDEN,
                        new PermissionNarrowing(parent.mode(), parent.plan(), mode, plan,
                                "mode_wider_than_parent"));
            }
            if (parent.plan() && !plan) {
                throw new BusinessException(ErrorCode.FORBIDDEN,
                        new PermissionNarrowing(parent.mode(), parent.plan(), mode, plan,
                                "plan_only_parent_forbids_write"));
            }
        }
        jdbc.update("""
            INSERT INTO project_coding_tasks
            (task_id,request_id,project_id,server_id,created_by,repository,base_sha,prompt,permission_mode,plan_only,
             status,snapshot_id,parent_task_id)
            VALUES (?,?,?,?,?,?,?,?,?,?,'queued',?,?) ON DUPLICATE KEY UPDATE request_id=request_id
            """,UUID.randomUUID().toString(),body.requestId().toString(),projectId,body.serverId(),user,baseline.repository(),
                baseline.commitSha(),body.prompt(),mode,plan,baseline.snapshotId(),expectedParentTaskId);
        // upsert 之后必须用 FOR UPDATE 读（后端审计 #11）：同一 requestId 并发重放时，输家的 INSERT 等赢家提交后
        // 退化为空操作，而事务开头的 requireRun() 已经建立了 REPEATABLE READ 的读视图，普通 SELECT 看不到赢家刚提交的行。
        Task saved = rows("project_id=? AND created_by=? AND request_id=? FOR UPDATE",projectId,user,body.requestId().toString()).get(0).task();
        if (saved.serverId()!=body.serverId() || !saved.repository().equals(baseline.repository()) ||
                !saved.baseSha().equals(baseline.commitSha()) || !saved.prompt().equals(body.prompt()) ||
                !saved.mode().equals(mode) || saved.plan()!=plan
                || !Objects.equals(saved.snapshotId(), baseline.snapshotId())
                || !Objects.equals(saved.parentTaskId(), expectedParentTaskId)) throw conflict();
        return saved;
    }
    private int parentDepth(long projectId, Task parent) {
        Set<String> seen = new HashSet<>();
        seen.add(parent.taskId());
        int depth = 0;
        String cursor = parent.parentTaskId();
        while (cursor != null) {
            depth++;
            if (depth > 3) return depth;
            if (!seen.add(cursor)) return 3;
            Row ancestor = rows("project_id=? AND task_id=?", projectId, cursor).stream().findFirst().orElse(null);
            if (ancestor == null) return depth;
            cursor = ancestor.task().parentTaskId();
        }
        return depth;
    }
    private boolean cancelledAncestor(Task task) {
        Set<String> seen = new HashSet<>();
        seen.add(task.taskId());
        String cursor = task.parentTaskId();
        while (cursor != null) {
            if (!seen.add(cursor)) return true;
            Row ancestor = rows("project_id=? AND task_id=?", task.projectId(), cursor).stream().findFirst().orElse(null);
            if (ancestor == null) return false;
            if (CANCELLED_ANCESTOR.contains(ancestor.task().status())) return true;
            cursor = ancestor.task().parentTaskId();
        }
        return false;
    }
    public List<Task> list(long projectId) {
        access.requireRead(projectId);
        return rows("project_id=? ORDER BY created_at DESC,task_id DESC LIMIT 50",projectId).stream().map(Row::task).toList();
    }
    public Task get(long projectId,UUID id) {
        access.requireRead(projectId);
        return lookup(projectId,id,false).task();
    }
    public List<Task> subtasks(long projectId,UUID parentTaskId) {
        access.requireRead(projectId);
        lookup(projectId,parentTaskId,false);
        return rows("project_id=? AND parent_task_id=? ORDER BY created_at ASC,task_id ASC LIMIT 50",
                projectId,parentTaskId.toString()).stream().map(Row::task).toList();
    }
    public List<Event> events(long projectId,UUID id,int after) {
        get(projectId,id);
        return jdbc.query("SELECT seq,event_json FROM project_coding_events WHERE task_id=? AND seq>? ORDER BY seq LIMIT 64",
                (rs,i)->new Event(rs.getInt(1),parse(rs.getString(2))),id.toString(),after);
    }

    /** 接口首查完成项目与任务归属；后续每轮仍由流管理器复核显式 userId。 */
    public ProjectEventStreamManager.Source stream(long projectId, UUID id, int after) {
        get(projectId, id);
        return new ProjectEventStreamManager.Source() {
            private int cursor = after;

            @Override
            public Poll poll() {
                Task task = lookup(projectId, id, false).task();
                List<Event> events = jdbc.query(
                        "SELECT seq,event_json FROM project_coding_events WHERE task_id=? AND seq>? ORDER BY seq LIMIT 64",
                        (rs, row) -> new Event(rs.getInt("seq"), parse(rs.getString("event_json"))),
                        id.toString(), cursor);
                List<StreamEvent> frames = new java.util.ArrayList<>(events.size());
                for (Event event : events) {
                    cursor = event.seq();
                    frames.add(new StreamEvent("coding.event", Integer.toString(cursor), event));
                }
                String cursorText = Integer.toString(cursor);
                if (OUTCOMES.contains(task.status()) && events.size() < 64 && cursor >= task.lastSeq()) {
                    return Poll.terminal(cursorText, frames, "coding.terminal", task);
                }
                return Poll.next(cursorText, frames);
            }
        };
    }
    private JsonNode parse(String source) {
        try { return json.readTree(source); } catch (JsonProcessingException invalid) { throw new IllegalStateException(invalid); }
    }
    private Task manageable(long projectId,UUID id) {
        Task task = lookup(projectId,id,true).task();
        access.requireRun(projectId,task.serverId());
        if (task.createdBy()!=access.principal().id()) access.requireOwner(projectId);
        return task;
    }
    @Transactional
    public Task decide(long projectId,UUID id,CodingController.Decision decision) {
        Task t = manageable(projectId,id);
        expireApprovalDue(t.taskId(), clock.instant());
        t = lookup(projectId,id,false).task();
        if (!"awaiting_approval".equals(t.status()) || !decision.approvalId().toString().equals(t.approvalId())) throw conflict();
        if (t.decision()!=null && !decision.allow().equals(t.decision())) throw conflict();
        if (t.decision()==null) {
            jdbc.update("UPDATE project_coding_tasks SET approval_decision=?,decided_by=? WHERE task_id=?",
                    decision.allow(),access.principal().id(),t.taskId());
            jdbc.update("INSERT INTO project_coding_decisions(task_id,approval_id,actor_id,allowed) VALUES(?,?,?,?)",
                    t.taskId(),t.approvalId(),access.principal().id(),decision.allow());
        }
        return lookup(projectId,id,false).task();
    }

    /** 过期未决的审批自动改为拒绝；返回是否真的改动了行。历史任务没有过期时间时不处理。 */
    private boolean expireApprovalDue(String taskId, Instant now) {
        return jdbc.update("""
                UPDATE project_coding_tasks SET approval_decision=FALSE, decided_by=NULL
                WHERE task_id=? AND status='awaiting_approval' AND approval_id IS NOT NULL
                  AND approval_decision IS NULL AND approval_expires_at IS NOT NULL AND approval_expires_at <= ?
                """, taskId, LocalDateTime.ofInstant(now, ZoneOffset.UTC)) > 0;
    }
    @Transactional
    public Task cancel(long projectId,UUID id) {
        Task t=manageable(projectId,id);
        if ("queued".equals(t.status()) || ACTIVE.contains(t.status())) {
            jdbc.update("UPDATE project_coding_tasks SET status=? WHERE task_id=?",
                    "queued".equals(t.status()) ? "cancelled" : "cancelling",t.taskId());
            if (gateway() != null) gateway().revokeTask(t.taskId(), "cancelled");
        }
        cancelDescendants(projectId, t.taskId());
        return lookup(projectId,id,false).task();
    }
    private void cancelDescendants(long projectId, String parentTaskId) {
        Set<String> seen = new HashSet<>();
        seen.add(parentTaskId);
        TreeSet<String> descendants = new TreeSet<>();
        Deque<String> frontier = new ArrayDeque<>();
        frontier.add(parentTaskId);
        while (!frontier.isEmpty()) {
            String current = frontier.removeFirst();
            List<String> children = jdbc.queryForList("""
                    SELECT task_id FROM project_coding_tasks
                    WHERE project_id=? AND parent_task_id=? ORDER BY task_id ASC
                    """, String.class, projectId, current);
            for (String childId : children) {
                if (seen.add(childId)) {
                    descendants.add(childId);
                    frontier.addLast(childId);
                }
            }
        }
        for (String childId : descendants) {
            Row locked = rows("project_id=? AND task_id=? FOR UPDATE", projectId, childId).stream().findFirst()
                    .orElse(null);
            if (locked == null) continue;
            Task child = locked.task();
            String next = "queued".equals(child.status()) ? "cancelled"
                    : ("running".equals(child.status()) || "awaiting_approval".equals(child.status()))
                            ? "cancelling" : null;
            if (next == null) continue;
            jdbc.update("UPDATE project_coding_tasks SET status=? WHERE task_id=?", next, child.taskId());
            if (gateway() != null) gateway().revokeTask(child.taskId(), "parent_cancelled");
        }
    }

    @Scheduled(fixedDelay=30000)
    public void expireLeases() {
        // 缺少节点收尾证据时保留待核实状态，防止把有改动的任务再执行一遍。
        Instant now=clock.instant();
        jdbc.update("""
            UPDATE project_coding_tasks SET approval_decision=FALSE, decided_by=NULL
            WHERE status='awaiting_approval' AND approval_id IS NOT NULL
              AND approval_decision IS NULL AND approval_expires_at IS NOT NULL AND approval_expires_at <= ?
            """, LocalDateTime.ofInstant(now, ZoneOffset.UTC));
        jdbc.update("""
            UPDATE project_coding_tasks SET status='uncertain'
            WHERE status IN ('running','awaiting_approval','cancelling') AND last_seen < ?
            """,Timestamp.from(now.minusSeconds(90)));
        jdbc.update("UPDATE project_coding_tasks SET status='cancelled' WHERE status='queued' AND created_at<?",
                Timestamp.from(now.minus(Duration.ofMinutes(30))));
        if (gateway() != null) gateway().expireStale();
    }
    @Transactional
    public Map<String,Object> poll(long node,CodingNodeController.Poll p) {
        String worker=p.workerId().toString();
        if (p.taskId()!=null) {
            Row row=nodeRow(node,p.taskId());
            Task t=row.task();
            if (!worker.equals(row.worker()) || t.projectId()!=p.projectId() || !t.repository().equals(p.repository())) throw conflict();
            if (!ACTIVE.contains(t.status())) return withGateway(Map.of("action","stop"), t);
            boolean authorised=access.canRun(t.createdBy(),t.projectId(),node);
            jdbc.update("UPDATE project_coding_tasks SET last_seen=? WHERE task_id=?",Timestamp.from(clock.instant()),t.taskId());
            if (!authorised || "cancelling".equals(t.status())) {
                jdbc.update("UPDATE project_coding_tasks SET status='cancelling' WHERE task_id=?",t.taskId());
                return withGateway(Map.of("action","cancel","revoked",!authorised,"lastSeq",t.lastSeq()), t);
            }
            if (cancelledAncestor(t)) {
                jdbc.update("UPDATE project_coding_tasks SET status='cancelling' WHERE task_id=?",t.taskId());
                if (gateway()!=null) gateway().revokeTask(t.taskId(),"parent_cancelled");
                return Map.of("action","cancel","revoked",false,"lastSeq",t.lastSeq());
            }
            if (t.decision()==null && expireApprovalDue(t.taskId(), clock.instant())) {
                t = nodeRow(node, p.taskId()).task();
            }
            if (t.decision()!=null) return withGateway(Map.of("action","decision","approvalId",t.approvalId(),"allow",t.decision()), t);
            return withGateway(Map.of("action","continue"), t);
        }
        // 所有轮询按同一顺序锁住仓库的全部未终态行；后面的语句必须在这份锁定集合上判断，避免越过其它进程的任务。
        var unfinished=rows("server_id=? AND project_id=? AND repository=? AND status IN ('queued','running','awaiting_approval','cancelling') ORDER BY created_at,task_id FOR UPDATE",
                node,p.projectId(),p.repository());
        // 同进程已经认领且还没收到首个事件时，start 响应可能丢失，必须优先于其它任务重复派发。
        Row recovering=unfinished.stream().filter(row->worker.equals(row.worker())
                && "running".equals(row.task().status()) && row.task().lastSeq()==0).findFirst().orElse(null);
        boolean recovery=recovering!=null;
        if (recovering==null && unfinished.stream().anyMatch(row->ACTIVE.contains(row.task().status()))) {
            return Map.of("action","idle");
        }
        Row next=recovering==null ? unfinished.stream().filter(row->"queued".equals(row.task().status()))
                .findFirst().orElse(null) : recovering;
        if (next==null) return Map.of("action","idle");
        Task task=next.task();
        if (!access.canRun(task.createdBy(),task.projectId(),node)) {
            jdbc.update("UPDATE project_coding_tasks SET status='cancelled' WHERE task_id=?",task.taskId());
            if (gateway() != null) gateway().revokeTask(task.taskId(), "lost_permission");
            return Map.of("action","idle");
        }
        boolean ancestorCancelled = cancelledAncestor(task);
        if (recovery && ancestorCancelled) {
            jdbc.update("UPDATE project_coding_tasks SET status='cancelling' WHERE task_id=?",task.taskId());
            if (gateway() != null) gateway().revokeTask(task.taskId(), "parent_cancelled");
            return Map.of("action","cancel","revoked",false,"lastSeq",task.lastSeq());
        }
        if (!recovery && ancestorCancelled) {
            jdbc.update("UPDATE project_coding_tasks SET status='cancelled' WHERE task_id=?",task.taskId());
            if (gateway() != null) gateway().revokeTask(task.taskId(), "parent_cancelled");
            return Map.of("action","idle");
        }
        if (!recovery && ServerDrains.active(jdbc, node)) {
            jdbc.update("UPDATE project_coding_tasks SET status='cancelled' WHERE task_id=?",task.taskId());
            if (gateway() != null) gateway().revokeTask(task.taskId(), ServerDrains.REASON);
            return Map.of("action","idle");
        }
        jdbc.update("UPDATE project_coding_tasks SET status='running',worker_id=?,last_seen=? WHERE task_id=?",
                worker,Timestamp.from(clock.instant()),task.taskId());
        return withGateway(Map.of("action","start","taskId",task.taskId(),"baseSha",task.baseSha(),"prompt",task.prompt(),
                "mode",task.mode(),"plan",task.plan()), task);
    }

    @Transactional
    public int record(long node,CodingNodeController.Receipt body) {
        Row row=nodeRow(node,body.taskId());
        Task t=row.task();
        if (!Objects.equals(row.worker(),body.workerId().toString())) throw conflict();
        JsonNode event=body.event();
        if (!event.isObject()) throw invalid();
        if (body.seq()<=t.lastSeq()) {
            var previous=jdbc.queryForObject("SELECT event_json FROM project_coding_events WHERE task_id=? AND seq=?",
                    String.class,t.taskId(),body.seq());
            if (!parse(previous).equals(event)) throw conflict();
            return body.seq();
        }
        if (!ACTIVE.contains(t.status()) || t.lastSeq()+1!=body.seq()) throw conflict();
        String type=event.path("type").asText();
        String state=t.status();
        String approval=t.approvalId();
        Boolean decision=t.decision();
        LocalDateTime approvalRequested=t.approvalRequestedAt();
        LocalDateTime approvalExpires=t.approvalExpiresAt();
        if (!access.canRun(t.createdBy(),t.projectId(),node)) {
            if (!"finished".equals(type) || !"cancelled".equals(event.path("status").asText())) throw conflict();
        }
        // 用户已经取消时，已记下的文件改动保留；节点不能再追加正文，只能回执 cancelled。
        if ("cancelling".equals(state)
                && !("finished".equals(type) && "cancelled".equals(event.path("status").asText()))) {
            throw conflict();
        }
        switch (type) {
            case "started" -> { if (body.seq()!=1) throw conflict(); }
            case "text" -> requiredText(event,"text",16000);
            case "change" -> {
                requiredText(event,"path",240);
                if (!requiredText(event,"beforeHash",64).matches("missing|[a-f0-9]{64}") ||
                        !digest(requiredText(event,"content",65536)).equals(requiredText(event,"afterHash",64))) throw invalid();
                if (t.plan()) throw conflict();
                if ("build".equals(t.mode()) && !Boolean.TRUE.equals(decision)) throw conflict();
                if (approval!=null) {
                    String saved=jdbc.queryForObject("""
                        SELECT e.event_json FROM project_coding_events e JOIN project_coding_tasks t
                        ON t.task_id=e.task_id AND t.approval_seq=e.seq WHERE t.task_id=?
                        """,String.class,t.taskId());
                    JsonNode original=parse(saved);
                    if (!Boolean.TRUE.equals(decision) || !List.of("path","beforeHash","afterHash").stream()
                            .allMatch(field->original.path(field).equals(event.path(field)))) throw conflict();
                }
                if (!"cancelling".equals(state)) state="running";
                approval=null; decision=null; approvalRequested=null; approvalExpires=null;
            }
            case "declined" -> {
                if (!Boolean.FALSE.equals(decision) || !Objects.equals(approval,event.path("approvalId").asText())) throw conflict();
                if (!"cancelling".equals(state)) state="running";
                approval=null; decision=null; approvalRequested=null; approvalExpires=null;
            }
            case "approval" -> {
                if (t.plan() || "cancelling".equals(state) || (approval!=null && decision==null)) throw conflict();
                approval=requiredText(event,"approvalId",36);
                try { if (!UUID.fromString(approval).toString().equals(approval)) throw invalid(); }
                catch (IllegalArgumentException bad) { throw invalid(); }
                requiredText(event,"path",240);
                String content=requiredText(event,"content",65536);
                if (!requiredText(event,"beforeHash",64).matches("missing|[a-f0-9]{64}") ||
                        !digest(content).equals(requiredText(event,"afterHash",64))) throw invalid();
                jdbc.update("UPDATE project_coding_tasks SET approval_seq=? WHERE task_id=?",body.seq(),t.taskId());
                state="awaiting_approval"; decision=null;
                approvalRequested=LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
                approvalExpires=approvalRequested.plus(APPROVAL_TTL);
            }
            case "patch" -> requiredText(event,"text",5*1024*1024);
            case "finished" -> {
                state=requiredText(event,"status",24);
                if (!OUTCOMES.contains(state)) throw invalid();
                approval=null; decision=null; approvalRequested=null; approvalExpires=null;
            }
            default -> throw invalid();
        }
        String encoded=event.toString();
        if (encoded.length()> ("patch".equals(type) ? 6*1024*1024 : 400000)) throw invalid();
        jdbc.update("INSERT INTO project_coding_events(task_id,seq,event_json) VALUES(?,?,?)",t.taskId(),body.seq(),encoded);
        jdbc.update("""
                UPDATE project_coding_tasks
                SET status=?,last_seq=?,approval_id=?,approval_decision=?,approval_requested_at=?,approval_expires_at=?
                WHERE task_id=?
                """, state, body.seq(), approval, decision, approvalRequested, approvalExpires, t.taskId());
        return body.seq();
    }
    private String requiredText(JsonNode event,String field,int limit) {
        JsonNode value=event.path(field);
        if (!value.isTextual() || value.textValue().length()>limit) throw invalid();
        return value.textValue();
    }
    private String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException missingAlgorithm) { throw new IllegalStateException(missingAlgorithm); }
    }

    private ModelGatewayService gateway() {
        return modelGateway == null ? null : modelGateway.getIfAvailable();
    }
    private Map<String,Object> withGateway(Map<String,Object> command, Task task) {
        var gateway = gateway();
        return gateway == null ? command : gateway.attach(command, task);
    }
}
