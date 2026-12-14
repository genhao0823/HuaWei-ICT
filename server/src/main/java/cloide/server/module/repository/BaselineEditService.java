package cloide.server.module.repository;

import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 同一快照上的人的工作区差异、编码任务文件改动和测试作业分列返回。
 * 不把三边拼成一份差异：工作区相对 HEAD，编码内容在任务事件里，测试作业只记下入队时的提交。
 * 同一路径会在 sharedPaths 点名，正文仍留在原来的两边。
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
    /** 人和编码改了同一路径。source 为 tracked 或 untracked，不含任一边的正文。 */
    public record SharedPath(String path, String workspaceId, long ownerId, String taskId, long createdBy, String source) {}
    public record BaselineEdits(String snapshotId, String recordedCommitSha, List<WorkspaceEdit> workspaces,
            List<CodingEdit> codingTasks, List<TestCheckout> testRuns, boolean workspacesTruncated,
            boolean codingTasksTruncated, boolean testRunsTruncated, List<SharedPath> sharedPaths,
            boolean sharedPathsPartial) {}

    public BaselineEdits read(long project, String snapshotId) {
        var recorded = identities.snapshotRow(project, snapshotId);
        boolean manager = access.manages(project);
        var seen = workspaces(project, recorded.snapshotId(), manager);
        var coding = tasks(project, recorded.snapshotId());
        boolean workspacesCut = workspacesTruncated(project, recorded.snapshotId(), manager);
        boolean tasksCut = tasksTruncated(project, recorded.snapshotId());
        var shared = share(seen, coding, workspacesCut || tasksCut);
        return new BaselineEdits(recorded.snapshotId(), recorded.commitSha(),
                seen.stream().map(SeenWorkspace::edit).toList(),
                coding,
                testRuns(project, recorded.snapshotId()),
                workspacesCut,
                tasksCut,
                testRunsTruncated(project, recorded.snapshotId()),
                shared.paths(),
                shared.partial());
    }

    private List<SeenWorkspace> workspaces(long project, String snapshotId, boolean manager) {
        String sql = """
                SELECT id, owner_id, working_tree_head, working_tree_clean, working_tree_diff, working_tree_diff_truncated,
                       working_tree_untracked, working_tree_untracked_files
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
            Integer untracked = rs.getObject("working_tree_untracked", Integer.class);
            var edit = new WorkspaceEdit(rs.getString("id"), rs.getLong("owner_id"), rs.getString("working_tree_head"),
                    clean == null ? null : clean != 0,
                    rs.getString("working_tree_diff"),
                    truncated == null ? null : truncated != 0);
            return new SeenWorkspace(edit, untracked == null ? 0 : untracked, untrackedPaths(rs.getString("working_tree_untracked_files")));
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

    private Shared share(List<SeenWorkspace> spaces, List<CodingEdit> tasks, boolean listsCut) {
        boolean partial = listsCut;
        List<SharedPath> found = new ArrayList<>();
        for (SeenWorkspace space : spaces) {
            if (Boolean.TRUE.equals(space.edit().diffTruncated())) partial = true;
            List<String> untracked = space.untrackedPaths();
            if (space.untrackedCount() > untracked.size()) partial = true;
            Set<String> tracked = new LinkedHashSet<>(trackedPaths(space.edit().trackedDiff()));
            Set<String> extra = new LinkedHashSet<>(untracked);
            for (CodingEdit task : tasks) {
                if (task.changesTruncated()) partial = true;
                Set<String> seen = new LinkedHashSet<>();
                for (FileChange change : task.changes()) {
                    if (!seen.add(change.path())) continue;
                    String source = tracked.contains(change.path()) ? "tracked"
                            : extra.contains(change.path()) ? "untracked" : null;
                    if (source == null) continue;
                    if (found.size() == PAGE) {
                        partial = true;
                        continue;
                    }
                    found.add(new SharedPath(change.path(), space.edit().workspaceId(), space.edit().ownerId(),
                            task.taskId(), task.createdBy(), source));
                }
            }
        }
        return new Shared(List.copyOf(found), partial);
    }

    private List<String> untrackedPaths(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        JsonNode node = parse(raw);
        if (!node.isArray()) return List.of();
        List<String> paths = new ArrayList<>();
        for (JsonNode item : node) {
            if (item.path("path").isTextual()) paths.add(item.path("path").asText());
        }
        return List.copyOf(paths);
    }

    /** 从已保存的 unified diff 取出 a/ 与 b/ 路径。截断后的 diff 只覆盖看得见的文件头。 */
    static List<String> trackedPaths(String diff) {
        if (diff == null || diff.isEmpty()) return List.of();
        Set<String> paths = new LinkedHashSet<>();
        for (String line : diff.split("\n", -1)) {
            if (!line.startsWith("diff --git ")) continue;
            String rest = line.substring("diff --git ".length());
            Token left = nextToken(rest);
            Token right = nextToken(rest.substring(left.consumed()));
            if (left.value() != null) paths.add(left.value());
            if (right.value() != null) paths.add(right.value());
        }
        return List.copyOf(paths);
    }

    private static Token nextToken(String source) {
        int index = 0;
        while (index < source.length() && source.charAt(index) == ' ') index++;
        if (index >= source.length()) return new Token(null, index);
        if (source.charAt(index) == '"') {
            StringBuilder path = new StringBuilder();
            index++;
            while (index < source.length() && source.charAt(index) != '"') {
                if (source.charAt(index) == '\\' && index + 1 < source.length()) index++;
                path.append(source.charAt(index));
                index++;
            }
            if (index < source.length() && source.charAt(index) == '"') index++;
            return new Token(stripGitPrefix(path.toString()), index);
        }
        int start = index;
        while (index < source.length() && source.charAt(index) != ' ') index++;
        return new Token(stripGitPrefix(source.substring(start, index)), index);
    }

    private static String stripGitPrefix(String path) {
        if (path.isEmpty() || "/dev/null".equals(path)) return null;
        if (path.startsWith("a/") || path.startsWith("b/")) return path.substring(2);
        return path;
    }

    private record SeenWorkspace(WorkspaceEdit edit, int untrackedCount, List<String> untrackedPaths) {}
    private record Shared(List<SharedPath> paths, boolean partial) {}
    private record Token(String value, int consumed) {}
    private record Event(int seq, JsonNode body) {}
}
