package cloide.server.module.repository;

import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 同一快照上的人的工作区差异、编码任务文件改动和测试作业分列返回。
 * 不把三边拼成一份差异：工作区相对 HEAD，编码内容在任务事件里，测试作业只记下入队时的提交。
 */
@Service
public class BaselineEditService {
    static final int PAGE = 32;
    static final int CHANGES = 64;
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final SourceIdentityService identities;
    private final ObjectMapper json;

    public BaselineEditService(JdbcTemplate jdbc, ProjectAccess access, SourceIdentityService identities, ObjectMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.identities = identities;
        this.json = json;
    }

    public record FileChange(int seq, String type, String path, String beforeHash, String afterHash, String content) {}
    public record WorkspaceEdit(String workspaceId, long ownerId, String headSha, Boolean clean,
            String trackedDiff, Boolean diffTruncated) {}
    public record CodingEdit(String taskId, long createdBy, String status, boolean patchRecorded,
            List<FileChange> changes, boolean changesTruncated) {}
    /** 测试作业入队时记下的提交。节点协议不另回传一份检出 SHA，所以这里就是派发时钉住的那一次。 */
    public record TestCheckout(String jobId, long serverId, long createdBy, String commitSha, String status, Integer exitCode) {}
    public record BaselineEdits(String snapshotId, String recordedCommitSha, List<WorkspaceEdit> workspaces,
            List<CodingEdit> codingTasks, List<TestCheckout> testRuns, boolean workspacesTruncated,
            boolean codingTasksTruncated, boolean testRunsTruncated) {}

    public BaselineEdits read(long project, String snapshotId) {
        var recorded = identities.snapshotRow(project, snapshotId);
        boolean manager = access.manages(project);
        return new BaselineEdits(recorded.snapshotId(), recorded.commitSha(),
                workspaces(project, recorded.snapshotId(), manager),
                tasks(project, recorded.snapshotId()),
                testRuns(project, recorded.snapshotId()),
                workspacesTruncated(project, recorded.snapshotId(), manager),
                tasksTruncated(project, recorded.snapshotId()),
                testRunsTruncated(project, recorded.snapshotId()));
    }

    private List<WorkspaceEdit> workspaces(long project, String snapshotId, boolean manager) {
        String sql = """
                SELECT id, owner_id, working_tree_head, working_tree_clean, working_tree_diff, working_tree_diff_truncated
                FROM workspaces
                WHERE project_id=? AND snapshot_id=? AND active=TRUE
                """ + (manager ? "" : " AND owner_id=?") + """
                 ORDER BY id LIMIT ?
                """;
        Object[] params = manager
                ? new Object[]{project, snapshotId, PAGE}
                : new Object[]{project, snapshotId, access.principal().id(), PAGE};
        return jdbc.query(sql, (rs, row) -> {
            Integer clean = rs.getObject("working_tree_clean", Integer.class);
            Integer truncated = rs.getObject("working_tree_diff_truncated", Integer.class);
            return new WorkspaceEdit(rs.getString("id"), rs.getLong("owner_id"), rs.getString("working_tree_head"),
                    clean == null ? null : clean != 0,
                    rs.getString("working_tree_diff"),
                    truncated == null ? null : truncated != 0);
        }, params);
    }

    private boolean workspacesTruncated(long project, String snapshotId, boolean manager) {
        String sql = "SELECT COUNT(*) FROM workspaces WHERE project_id=? AND snapshot_id=? AND active=TRUE"
                + (manager ? "" : " AND owner_id=?");
        Integer count = manager
                ? jdbc.queryForObject(sql, Integer.class, project, snapshotId)
                : jdbc.queryForObject(sql, Integer.class, project, snapshotId, access.principal().id());
        return count != null && count > PAGE;
    }

    private List<CodingEdit> tasks(long project, String snapshotId) {
        var rows = jdbc.query("""
                SELECT task_id, created_by, status FROM project_coding_tasks
                WHERE project_id=? AND snapshot_id=?
                ORDER BY created_at, task_id LIMIT ?
                """, (rs, row) -> new String[]{rs.getString("task_id"), rs.getString("status"),
                Long.toString(rs.getLong("created_by"))}, project, snapshotId, PAGE);
        List<CodingEdit> edits = new ArrayList<>();
        for (String[] row : rows) {
            edits.add(changes(row[0], Long.parseLong(row[2]), row[1]));
        }
        return List.copyOf(edits);
    }

    private List<TestCheckout> testRuns(long project, String snapshotId) {
        return jdbc.query("""
                SELECT job_id, server_id, created_by, commit_sha, status, exit_code
                FROM project_runs WHERE project_id=? AND snapshot_id=?
                ORDER BY created_at, job_id LIMIT ?
                """, (rs, row) -> new TestCheckout(rs.getString("job_id"), rs.getLong("server_id"),
                rs.getLong("created_by"), rs.getString("commit_sha"), rs.getString("status"),
                rs.getObject("exit_code", Integer.class)), project, snapshotId, PAGE);
    }

    private boolean testRunsTruncated(long project, String snapshotId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_runs WHERE project_id=? AND snapshot_id=?",
                Integer.class, project, snapshotId);
        return count != null && count > PAGE;
    }

    private boolean tasksTruncated(long project, String snapshotId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_coding_tasks WHERE project_id=? AND snapshot_id=?",
                Integer.class, project, snapshotId);
        return count != null && count > PAGE;
    }

    private CodingEdit changes(String taskId, long createdBy, String status) {
        var events = jdbc.query("""
                SELECT seq, event_json FROM project_coding_events WHERE task_id=? ORDER BY seq
                """, (rs, row) -> new Event(rs.getInt("seq"), parse(rs.getString("event_json"))), taskId);
        List<FileChange> changes = new ArrayList<>();
        boolean patch = false;
        boolean truncated = false;
        for (Event event : events) {
            String type = event.body().path("type").asText("");
            if ("patch".equals(type)) {
                patch = true;
                continue;
            }
            if (!"change".equals(type) && !"approval".equals(type)) continue;
            JsonNode body = event.body();
            if (!body.path("path").isTextual() || !body.path("content").isTextual()) continue;
            if (changes.size() == CHANGES) {
                truncated = true;
                continue;
            }
            changes.add(new FileChange(event.seq(), type, body.path("path").asText(),
                    text(body, "beforeHash"), text(body, "afterHash"), body.path("content").asText()));
        }
        return new CodingEdit(taskId, createdBy, status, patch, List.copyOf(changes), truncated);
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private JsonNode parse(String source) {
        try {
            return json.readTree(source);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private record Event(int seq, JsonNode body) {}
}
