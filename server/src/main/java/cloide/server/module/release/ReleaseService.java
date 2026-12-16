package cloide.server.module.release;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.sse.ProjectEventStreamManager;
import cloide.server.common.sse.ProjectEventStreamManager.Poll;
import cloide.server.common.sse.ProjectEventStreamManager.StreamEvent;
import cloide.server.config.AppProperties;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.server.service.ServerDrains;
import com.fasterxml.jackson.core.JsonProcessingException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ReleaseService {
    public record Release(String id, long projectId, String environment, String service, long serverId, long generation,
            String action, String artifactId, String sha256, String kind, String previousHealthyId, String rollbackOf,
            String status, String evidence, long requestedBy, LocalDateTime createdAt, LocalDateTime claimedAt,
            LocalDateTime reportedAt, String migrationPhase, String configVersionId, String delivery) { }
    public record Deploy(@NotNull UUID requestId, @NotNull UUID artifactId, @Positive long serverId,
            @NotNull @Pattern(regexp="[a-z][a-z0-9-]{0,62}") String service,
            @Pattern(regexp="none|expand|contract") String migration, UUID configVersionId,
            @Pattern(regexp="http|consumer") String delivery) {
        /** 旧调用不声明迁移，也不绑定配置。缺省不是收缩，也不是“当时的最新配置”。缺省投递是 HTTP。 */
        public Deploy(UUID requestId, UUID artifactId, long serverId, String service) {
            this(requestId, artifactId, serverId, service, null, null, null);
        }

        public Deploy(UUID requestId, UUID artifactId, long serverId, String service, String migration) {
            this(requestId, artifactId, serverId, service, migration, null, null);
        }

        public Deploy(UUID requestId, UUID artifactId, long serverId, String service, String migration,
                UUID configVersionId) {
            this(requestId, artifactId, serverId, service, migration, configVersionId, null);
        }
    }
    public record Retry(@NotNull UUID requestId) { }
    public record Receipt(@NotNull @Pattern(regexp="[0-9a-f]{64}") String sha256,
            @NotNull @Pattern(regexp="healthy|failed|uncertain") String status,
            @NotBlank @Size(max=2048) String evidence) { }
    public record Event(long seq, String status, String actorType, Long actorId, String detail, LocalDateTime createdAt) { }
    /** 制品登记时的架构和目标节点当前架构不一致。reason 为 architecture_mismatch。 */
    public record ArchitectureGate(String artifactArch, String targetArch, Long sourceNodeId, long targetServerId,
            String reason) { }
    /**
     * 当前分配节点上，该服务两条链接各自仍在对外服务的健康发布，以及尚未终态的候选。
     * active* 是 http 里代次最大的 healthy，对应站点活动链接。consumer* 是 consumer 里代次最大的 healthy。
     * 一条链接上的新健康代次不抹掉另一条链接仍在服务的版本。更早的同链接 healthy 留在历史里。
     * inflight* 只表示 http 上的 queued、applying 或 uncertain。consumerInflight* 是消费者链接上的那一笔。
     * 两条链接可以同时各有一笔未终态，同一条链接上不能有第二笔。
     */
    public record NodeVersion(long serverId, String service, String activeReleaseId, Long activeGeneration,
            String activeArtifactId, String activeSha256, String activeAction, String inflightReleaseId,
            String inflightStatus, String inflightDelivery, String consumerReleaseId, Long consumerGeneration,
            String consumerArtifactId, String consumerSha256, String consumerAction,
            String consumerInflightReleaseId, String consumerInflightStatus) { }
    public record NodeVersions(List<NodeVersion> nodes, boolean truncated) { }
    /**
     * 某环境某服务是否暂停新的发布和回滚。未暂停时 heldBy 与 heldAt 为空。
     * 暂停不撤回已经排队的发布，节点仍可认领并回报。
     */
    public record ReleaseHold(String environment, String service, boolean paused, Long heldBy, LocalDateTime heldAt) { }
    /**
     * 兼容窗口是否开着。open 只在最近一次健康的结构声明是 expand 时为真。
     * 中控不执行迁移 SQL，也不记录备份字节。
     */
    public record SchemaWindow(String environment, String service, boolean open, String phase, String releaseId,
            Long generation) { }
    /** reason 为 contract_without_expand 或 schema_contracted。 */
    public record MigrationGate(String environment, String service, String migration, String reason) { }
    /** 非密钥配置项。密钥值不进这个结构。 */
    public record ConfigEntry(@NotNull @Pattern(regexp="[a-z][a-z0-9-]{0,62}") String key,
            @NotNull @Size(min=1, max=256) String value) { }
    public record ConfigPublish(@NotNull UUID requestId, @NotNull @Pattern(regexp="[a-z][a-z0-9-]{0,62}") String service,
            @Size(max=32) List<@Valid ConfigEntry> entries,
            @Size(max=16) List<@Pattern(regexp="[a-z][a-z0-9-]{0,62}") String> secretRefs) { }
    /** 未绑定时 id 与 version 为空。secretRefs 只有名字。 */
    public record ConfigVersion(String id, String environment, String service, Long version, List<ConfigEntry> entries,
            List<String> secretRefs) { }
    public record ConfigVersions(List<ConfigVersion> versions, boolean truncated) { }
    /** reason 为 config_environment：这份配置属于别的环境或服务。 */
    public record ConfigBinding(String environment, String service, String configVersionId, String reason) { }
    /** reason 为 consumer_requires_jar：后台消费者不能用静态站点包切换。 */
    public record DeliveryGate(String service, String delivery, String kind, String reason) { }
    /**
     * reason 为 test_link_missing：生产提升要求同一条链接上已有这次制品的健康测试发布。
     * 人工上传没有构建节点来源时仍是空的 409，不使用这个原因。
     */
    public record PromotionGate(String service, String delivery, String reason) { }
    /**
     * 生产新发布的一次性授权。有效期由调用方给出，最长 24 小时，过期不能再开新代次。
     * 绑定制品、节点、配置版本、迁移声明和链接。换了其中任何一项就对不上。
     */
    public record Authorize(@NotNull UUID requestId, @NotNull UUID artifactId, @Positive long serverId,
            @NotNull @Pattern(regexp="[a-z][a-z0-9-]{0,62}") String service,
            @Pattern(regexp="none|expand|contract") String migration, UUID configVersionId,
            @Pattern(regexp="http|consumer") String delivery, @NotNull LocalDateTime expiresAt) { }
    public record Authorization(String id, String environment, String service, long serverId, String artifactId,
            String configVersionId, String migrationPhase, String delivery, LocalDateTime expiresAt, long approvedBy) { }
    /** reason 为 authorization_missing 或 authorization_expired。回滚不使用这个门。 */
    public record AuthorizationGate(String service, String delivery, String reason) { }
    /**
     * 这个服务已经记下中间件依赖，但最近一次拨测不能证明还通着。
     * reason 为 dependency_unverified 或 dependency_unreachable。没有依赖时不使用。回滚不使用。
     */
    public record DependencyGate(String service, long dependencyId, String reason) { }
    /** 目标节点正在排空。新的发布和回滚都不增加代次。已经认领的发布仍可结束。 */
    public record NodeDrain(long serverId, String reason) { }

    private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("[a-z][a-z0-9-]{0,62}");
    private static final java.util.regex.Pattern SECRET_MATERIAL = java.util.regex.Pattern.compile(
            "(?i).*(password|secret|token|credential|private-key).*");

    private static final String SELECT = """
            SELECT r.*, a.sha256, a.kind FROM project_releases r JOIN project_artifacts a
            ON r.artifact_id=a.id AND r.project_id=a.project_id
            """;
    private static final DataClassRowMapper<Release> ROW = new DataClassRowMapper<>(Release.class);
    private static final String APPLYING_TIMEOUT = "节点认领后超过时限仍未回报，转为待核实；节点补报可覆盖，人工核实后可作废";
    private static final String UNCLAIMED_TIMEOUT = "节点在时限内没有认领，发布未下发，已取消";
    private static final String VOID_UNCERTAIN = "人工核实后作废待核实发布";
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ArtifactService artifacts;
    private final Clock clock;
    private final AppProperties properties;

    public List<Release> list(long project, String env) {
        access.requireRead(project);
        return jdbc.query(SELECT + " WHERE r.project_id=? AND r.environment=? ORDER BY r.created_at DESC,r.id LIMIT 100",
                ROW, project, env);
    }

    /** 按当前节点分配列出该服务仍在服务的版本。探针正文不进入这份名单。 */
    public NodeVersions nodeVersions(long project, String env, String service) {
        access.requireRead(project);
        if (!Set.of("dev", "test", "prod").contains(env) || service == null
                || !service.matches("[a-z][a-z0-9-]{0,62}")) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        var servers = jdbc.query("""
                SELECT n.server_id FROM project_nodes n
                JOIN servers s ON s.id=n.server_id AND s.deleted=0
                WHERE n.project_id=? AND n.environment=?
                ORDER BY n.server_id
                LIMIT 33
                """, (rs, row) -> rs.getLong(1), project, env);
        boolean truncated = servers.size() == 33;
        if (truncated) servers = servers.subList(0, 32);
        if (servers.isEmpty()) return new NodeVersions(List.of(), false);
        String marks = servers.stream().map(id -> "?").collect(Collectors.joining(","));
        var args = new ArrayList<Object>();
        args.add(project);
        args.add(env);
        args.add(service);
        args.addAll(servers);
        record Hit(String id, long generation, String artifactId, String sha256, String action, String status,
                String delivery) { }
        var hits = new HashMap<Long, Hit[]>();
        jdbc.query("""
                SELECT server_id, id, generation, artifact_id, sha256, action, status, delivery FROM (
                    SELECT r.server_id, r.id, r.generation, r.artifact_id, a.sha256, r.action, r.status, r.delivery,
                           ROW_NUMBER() OVER (
                               PARTITION BY r.server_id, CASE
                                   WHEN r.status='healthy' AND r.delivery='consumer' THEN 2
                                   WHEN r.status='healthy' THEN 0
                                   WHEN r.delivery='consumer' THEN 3
                                   ELSE 1 END
                               ORDER BY r.generation DESC, r.id DESC
                           ) AS rn
                    FROM project_releases r
                    JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
                    WHERE r.project_id=? AND r.environment=? AND r.service=? AND r.server_id IN (%s)
                      AND r.status IN ('healthy','queued','applying','uncertain')
                ) AS ranked WHERE rn=1
                """.formatted(marks), (rs, row) -> {
            var hit = new Hit(rs.getString("id"), rs.getLong("generation"), rs.getString("artifact_id"),
                    rs.getString("sha256"), rs.getString("action"), rs.getString("status"), rs.getString("delivery"));
            int slot = "healthy".equals(hit.status())
                    ? ("consumer".equals(hit.delivery()) ? 2 : 0)
                    : ("consumer".equals(hit.delivery()) ? 3 : 1);
            hits.computeIfAbsent(rs.getLong("server_id"), key -> new Hit[4])[slot] = hit;
            return hit;
        }, args.toArray());
        var nodes = new ArrayList<NodeVersion>();
        for (long server : servers) {
            Hit[] slots = hits.getOrDefault(server, new Hit[4]);
            Hit active = slots[0];
            Hit inflight = slots[1];
            Hit consumer = slots[2];
            Hit consumerInflight = slots[3];
            nodes.add(new NodeVersion(server, service,
                    active == null ? null : active.id(), active == null ? null : active.generation(),
                    active == null ? null : active.artifactId(), active == null ? null : active.sha256(),
                    active == null ? null : active.action(),
                    inflight == null ? null : inflight.id(), inflight == null ? null : inflight.status(),
                    inflight == null ? null : inflight.delivery(),
                    consumer == null ? null : consumer.id(), consumer == null ? null : consumer.generation(),
                    consumer == null ? null : consumer.artifactId(), consumer == null ? null : consumer.sha256(),
                    consumer == null ? null : consumer.action(),
                    consumerInflight == null ? null : consumerInflight.id(),
                    consumerInflight == null ? null : consumerInflight.status()));
        }
        return new NodeVersions(List.copyOf(nodes), truncated);
    }

    public ReleaseHold hold(long project, String env, String service) {
        access.requireRead(project);
        if (!Set.of("dev", "test", "prod").contains(env) || !validService(service)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return currentHold(project, env, service);
    }

    /** 再次暂停只更新操作者和时间。解开暂停删掉行，这样没有行就表示未暂停。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReleaseHold setPaused(long project, String env, String service, boolean paused) {
        requireRelease(project, env);
        if (!validService(service)) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        if (!paused) {
            jdbc.update("DELETE FROM release_holds WHERE project_id=? AND environment=? AND service=?",
                    project, env, service);
            return new ReleaseHold(env, service, false, null, null);
        }
        long user = access.principal().id();
        var at = now();
        jdbc.update("""
                INSERT INTO release_holds(project_id,environment,service,held_by,held_at)
                VALUES (?,?,?,?,?)
                ON DUPLICATE KEY UPDATE held_by=?, held_at=?
                """, project, env, service, user, at, user, at);
        return new ReleaseHold(env, service, true, user, at);
    }

    public SchemaWindow schemaWindow(long project, String env, String service) {
        access.requireRead(project);
        if (!Set.of("dev", "test", "prod").contains(env) || !validService(service)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return currentWindow(project, env, service);
    }

    public List<Event> events(long project, String env, String id) {
        access.requireRead(project);
        scoped(project, env, id);
        return jdbc.query("SELECT * FROM release_events WHERE release_id=? ORDER BY seq",
                new DataClassRowMapper<>(Event.class), id);
    }

    /** 终态或 queued/applying 之外的实际状态均允许补完审计事件后立即关闭。 */
    public ProjectEventStreamManager.Source stream(long project, String env, String id, long after) {
        if (!Set.of("dev", "test", "prod").contains(env)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        access.requireRead(project);
        scoped(project, env, id);
        return new ProjectEventStreamManager.Source() {
            private long cursor = after;

            @Override
            public Poll poll() {
                Release release = scoped(project, env, id);
                List<Event> events = jdbc.query("""
                        SELECT seq,status,actor_type,actor_id,detail,created_at FROM release_events
                        WHERE release_id=? AND seq>? ORDER BY seq LIMIT 64
                        """, new DataClassRowMapper<>(Event.class), id, cursor);
                List<StreamEvent> frames = new ArrayList<>(events.size());
                for (Event event : events) {
                    cursor = event.seq();
                    frames.add(new StreamEvent("release.event", Long.toString(cursor), event));
                }
                String cursorText = Long.toString(cursor);
                boolean active = "queued".equals(release.status()) || "applying".equals(release.status());
                if (!active && events.size() < 64) {
                    return Poll.terminal(cursorText, frames, "release.terminal", release);
                }
                return Poll.next(cursorText, frames);
            }
        };
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Release deploy(long project, String env, Deploy request) {
        requireRelease(project, env);
        artifacts.find(project, request.artifactId().toString());
        return create(project, env, request.service(), request.serverId(), request.artifactId().toString(),
                request.requestId().toString(), null, migrationPhase(request.migration()),
                request.configVersionId() == null ? null : request.configVersionId().toString(),
                deliveryOf(request.delivery()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Release rollback(long project, String env, String id, Retry request) {
        requireRelease(project, env);
        var source = scoped(project, env, id);
        if (!"healthy".equals(source.status()) || source.previousHealthyId() == null) throw conflict();
        var previous = scoped(project, env, source.previousHealthyId());
        // 回滚把上一健康制品装回当前这次发布使用的链接，不把消费者改回站点活动链接。
        return create(project, env, source.service(), source.serverId(), previous.artifactId(),
                request.requestId().toString(), id, "none", previous.configVersionId(), source.delivery());
    }

    private Release create(long project, String env, String service, long server, String artifactId, String requestId,
            String rollbackOf, String phase, String configVersionId, String delivery) {
        long user = access.principal().id();
        jdbc.update("""
                INSERT INTO release_targets(project_id,environment,service) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE generation=generation
                """, project, env, service);
        Long generation = jdbc.queryForObject("""
                SELECT generation FROM release_targets WHERE project_id=? AND environment=? AND service=? FOR UPDATE
                """, Long.class, project, env, service);
        var existing = jdbc.query(SELECT + " WHERE r.project_id=? AND r.requested_by=? AND r.request_id=?",
                ROW, project, user, requestId);
        if (!existing.isEmpty()) {
            var release = existing.getFirst();
            if (release.serverId() != server || !env.equals(release.environment()) || !service.equals(release.service())
                    || !artifactId.equals(release.artifactId()) || !Objects.equals(rollbackOf, release.rollbackOf())
                    || !phase.equals(release.migrationPhase())
                    || !Objects.equals(configVersionId, release.configVersionId())
                    || !delivery.equals(release.delivery())) throw conflict();
            return release;
        }
        if (!assigned(project, env, server)) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (count("""
                SELECT COUNT(*) FROM project_releases WHERE project_id=? AND environment=? AND service=?
                AND status IN ('queued','applying','uncertain')
                AND CASE WHEN delivery='consumer' THEN 'consumer' ELSE 'http' END=?
                """, project, env, service, delivery) > 0) throw conflict();
        var healthy = jdbc.query(SELECT + """
                 WHERE r.project_id=? AND r.environment=? AND r.service=? AND r.server_id=? AND r.status='healthy'
                 ORDER BY r.generation DESC LIMIT 1
                """, ROW, project, env, service, server);
        String previousId = healthy.isEmpty() ? null : healthy.getFirst().id();
        if (rollbackOf != null && !rollbackOf.equals(previousId)) throw conflict();
        if (rollbackOf == null && "prod".equals(env)) {
            requirePromotedFromTheSameLink(project, service, artifactId, delivery);
        }
        requireNotPaused(project, env, service);
        requireSchemaOrder(project, env, service, phase, rollbackOf);
        requireConfig(project, env, service, configVersionId);
        requireCompatibleArchitecture(project, server, artifactId);
        requireDelivery(project, service, artifactId, delivery);
        requireProductionAuthorization(project, env, service, server, artifactId, phase, configVersionId, delivery,
                rollbackOf);
        requireDependenciesReachable(project, env, service, rollbackOf);
        if (ServerDrains.active(jdbc, server)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT, new NodeDrain(server, ServerDrains.REASON));
        }
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                UPDATE release_targets SET generation=generation+1 WHERE project_id=? AND environment=? AND service=?
                """, project, env, service);
        jdbc.update("""
                INSERT INTO project_releases(id,request_id,project_id,environment,service,server_id,generation,action,
                artifact_id,previous_healthy_id,rollback_of,status,requested_by,created_at,migration_phase,config_version_id,
                delivery)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,'queued',?,?,?,?,?)
                """, id, requestId, project, env, service, server, generation + 1, rollbackOf == null ? "deploy" : "rollback",
                artifactId, previousId, rollbackOf, user, now(), phase, configVersionId, delivery);
        event(id, "queued", "user", user, null);
        return scoped(project, env, id);
    }

    /**
     * 两边都有架构且不相等时拒绝，并且不增加代次。任一侧未上报则放行，避免历史制品和未报告能力的节点被误拦。
     * 比较的是制品登记时冻结的 arch，不是源节点现在的报告。
     */
    private void requireCompatibleArchitecture(long project, long server, String artifactId) {
        record Origin(Long node, String arch) { }
        var rows = jdbc.query("""
                SELECT source_node_id, source_arch FROM project_artifacts WHERE project_id=? AND id=?
                """, (rs, row) -> new Origin(rs.getObject(1, Long.class), rs.getString(2)), project, artifactId);
        if (rows.isEmpty()) return;
        String sourceArch = rows.getFirst().arch();
        if (sourceArch == null || sourceArch.isBlank()) return;
        String targetArch = currentArch(server);
        if (targetArch == null || sourceArch.equals(targetArch)) return;
        throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                new ArchitectureGate(sourceArch, targetArch, rows.getFirst().node(), server, "architecture_mismatch"));
    }

    private String currentArch(long server) {
        var rows = jdbc.query("SELECT details_json FROM node_job_capabilities WHERE server_id=?",
                (rs, row) -> rs.getString(1), server);
        if (rows.isEmpty() || rows.getFirst() == null || rows.getFirst().isBlank()) return null;
        try {
            return ArtifactService.architectureLabel(rows.getFirst());
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    /**
     * 只把与执行器同一条链接的发布交给它。未声明按 HTTP：旧的站点执行器不能把消费者发布认领走再记失败。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Release claim(long server, Long project, String env, String service) {
        return claim(server, project, env, service, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Release claim(long server, Long project, String env, String service, String delivery) {
        String link = deliveryOf(delivery);
        List<Release> rows;
        String filter = " WHERE r.server_id=? AND r.status IN ('applying','queued')"
                + " AND CASE WHEN r.delivery='consumer' THEN 'consumer' ELSE 'http' END=?";
        String order = " ORDER BY CASE WHEN r.status='applying' THEN 0 ELSE 1 END,r.created_at,r.id LIMIT 1 FOR UPDATE";
        if (project == null && env == null && service == null) {
            rows = jdbc.query(SELECT + filter + order, ROW, server, link);
        } else if (project != null && env != null && service != null) {
            rows = jdbc.query(SELECT + filter + " AND r.project_id=? AND r.environment=? AND r.service=?" + order,
                    ROW, server, link, project, env, service);
        } else {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (rows.isEmpty()) return null;
        var release = rows.getFirst();
        if (!assigned(release.projectId(), release.environment(), server) || !authorized(release)) {
            boolean sent = "applying".equals(release.status());
            terminal(release, sent ? "uncertain" : "cancelled", "system", null, "发布授权或目标节点分配已变更");
            return null;
        }
        // 还没下发的排队发布不能在排空期间被领走，否则这条链接会一直被占住。已经认领的仍交回去做完。
        if ("queued".equals(release.status()) && ServerDrains.active(jdbc, server)) {
            terminal(release, "cancelled", "system", null, "节点正在排空");
            return null;
        }
        if ("queued".equals(release.status())) {
            jdbc.update("UPDATE project_releases SET status='applying',claimed_at=? WHERE id=?", now(), release.id());
            event(release.id(), "applying", "node", server, null);
        }
        return forNode(server, release.id(), false);
    }

    public ArtifactService.Artifact downloadForNode(long server, String id) {
        var release = forNode(server, id, false);
        if (!"applying".equals(release.status()) || !assigned(release.projectId(), release.environment(), server)
                || !authorized(release)) throw new BusinessException(ErrorCode.FORBIDDEN);
        return artifacts.find(release.projectId(), release.artifactId());
    }

    /** 只有正在执行的目标节点能读到冻结的配置。响应里没有密钥值。 */
    public ConfigVersion configForNode(long server, String id) {
        var release = forNode(server, id, false);
        if (!"applying".equals(release.status()) || !assigned(release.projectId(), release.environment(), server)
                || !authorized(release)) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (release.configVersionId() == null) {
            return new ConfigVersion(null, release.environment(), release.service(), null, List.of(), List.of());
        }
        return readConfig(release.projectId(), release.configVersionId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void report(long server, String id, Receipt receipt) {
        var release = forNode(server, id, true);
        if (!release.sha256().equals(receipt.sha256()) || !Set.of("healthy","failed","uncertain").contains(receipt.status())) {
            throw conflict();
        }
        // 已被人工核实并作废的待核实发布：执行器每轮先补报未确认回执，拒绝会让节点停在补报上、
        // 不再领取新发布。状态已经定案，迟到回执只留事件。queued 时就被取消的发布从未下发，照旧拒绝。
        if ("cancelled".equals(release.status()) && release.claimedAt() != null) {
            event(release.id(), "late_receipt", "node", server, clip(receipt.status() + "：" + receipt.evidence()));
            return;
        }
        if (release.status().equals(receipt.status()) && Objects.equals(release.evidence(), receipt.evidence())) return;
        // uncertain 之后三种回执都收：超时扫描置为 uncertain 后，重启的节点会补报自己的 uncertain 证据。
        if (!"applying".equals(release.status()) && !"uncertain".equals(release.status())) throw conflict();
        terminal(release, receipt.status(), "node", server, receipt.evidence());
    }

    /**
     * 发布收敛。调度线程没有登录主体，这里不经过 ProjectAccess；时限按应用时钟的 UTC 计算。
     * 还没人认领的 queued 超过同一时限就取消：节点没拿到它，不能把它留成待核实，否则这条链接一直被占住。
     * 已经认领的 applying 仍转为 uncertain，因为外部效果可能已经发生，节点补报可以覆盖。
     */
    @Scheduled(fixedDelay = 30000)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int sweepStaleApplying() {
        var cutoff = now().minusMinutes(properties.getRelease().getApplyingTimeoutMinutes());
        var unclaimed = jdbc.queryForList("""
                SELECT id FROM project_releases WHERE status='queued' AND created_at<?
                ORDER BY created_at,id LIMIT 100 FOR UPDATE
                """, String.class, cutoff);
        for (String id : unclaimed) {
            jdbc.update("""
                    UPDATE project_releases SET status='cancelled',evidence=?,reported_at=?
                    WHERE id=? AND status='queued'
                    """, UNCLAIMED_TIMEOUT, now(), id);
            event(id, "cancelled", "system", null, UNCLAIMED_TIMEOUT);
        }
        var stale = jdbc.queryForList("""
                SELECT id FROM project_releases WHERE status='applying' AND claimed_at<?
                ORDER BY claimed_at,id LIMIT 100 FOR UPDATE
                """, String.class, cutoff);
        for (String id : stale) {
            jdbc.update("UPDATE project_releases SET status='uncertain',evidence=?,reported_at=? WHERE id=?",
                    APPLYING_TIMEOUT, now(), id);
            event(id, "uncertain", "system", null, APPLYING_TIMEOUT);
        }
        return unclaimed.size() + stale.size();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Release cancel(long project, String env, String id) {
        requireRelease(project, env);
        var release = jdbc.query(SELECT + " WHERE r.project_id=? AND r.environment=? AND r.id=? FOR UPDATE", ROW,
                project, env, id).stream().findFirst().orElseThrow(ReleaseService::missing);
        if ("cancelled".equals(release.status())) return release;
        if ("queued".equals(release.status())) {
            terminal(release, "cancelled", "user", access.principal().id(), "用户取消尚未认领的发布");
        } else if ("uncertain".equals(release.status())) {
            // 保留节点留下的 uncertain 证据，只改状态并记事件。
            jdbc.update("UPDATE project_releases SET status='cancelled' WHERE id=?", release.id());
            event(release.id(), "cancelled", "user", access.principal().id(), VOID_UNCERTAIN);
        } else throw conflict();
        return scoped(project, env, id);
    }

    private void terminal(Release release, String status, String actor, Long actorId, String detail) {
        jdbc.update("UPDATE project_releases SET status=?,evidence=?,reported_at=? WHERE id=?", status, detail, now(), release.id());
        event(release.id(), status, actor, actorId, detail);
    }

    private void event(String id, String status, String actor, Long actorId, String detail) {
        jdbc.update("INSERT INTO release_events(release_id,status,actor_type,actor_id,detail,created_at) VALUES (?,?,?,?,?,?)",
                id, status, actor, actorId, detail, now());
    }

    private boolean assigned(long project, String env, long server) {
        return count("""
                SELECT COUNT(*) FROM project_nodes n JOIN servers s ON s.id=n.server_id AND s.deleted=0
                WHERE n.project_id=? AND n.environment=? AND n.server_id=?
                """, project, env, server) > 0;
    }

    private boolean authorized(Release r) {
        return count("""
                SELECT COUNT(*) FROM users u LEFT JOIN project_members m ON m.project_id=? AND m.user_id=u.id
                WHERE u.id=? AND u.review_status='approved' AND (u.role='admin' OR (? <> 'prod' AND m.member_role='owner'))
                """, r.projectId(), r.requestedBy(), r.environment()) > 0;
    }

    /**
     * 收缩只能发生在扩展已经健康之后。窗口由最近一次健康的 expand 或 contract 决定，失败的声明不算。
     * 窗口关上以后，回滚会把应用送回收缩前的制品，因此拒绝并保留当前健康版本。
     */
    private void requireSchemaOrder(long project, String env, String service, String phase, String rollbackOf) {
        var window = currentWindow(project, env, service);
        if (rollbackOf != null && "contract".equals(window.phase())) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new MigrationGate(env, service, "none", "schema_contracted"));
        }
        if ("contract".equals(phase) && !window.open()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new MigrationGate(env, service, "contract", "contract_without_expand"));
        }
    }

    private SchemaWindow currentWindow(long project, String env, String service) {
        record Mark(String id, long generation, String phase) { }
        var rows = jdbc.query("""
                SELECT id, generation, migration_phase FROM project_releases
                WHERE project_id=? AND environment=? AND service=? AND status='healthy'
                  AND migration_phase IN ('expand','contract')
                ORDER BY generation DESC LIMIT 1
                """, (rs, row) -> new Mark(rs.getString("id"), rs.getLong("generation"), rs.getString("migration_phase")),
                project, env, service);
        if (rows.isEmpty()) return new SchemaWindow(env, service, false, "none", null, null);
        var mark = rows.getFirst();
        return new SchemaWindow(env, service, "expand".equals(mark.phase()), mark.phase(), mark.id(), mark.generation());
    }

    /**
     * 生产提升只认同一条链接上的健康测试发布。测试里的消费者不能代替站点，站点也不能代替消费者。
     * 链接对上了但制品没有构建节点来源时，仍返回原来的空冲突，避免和链接缺失混成一个原因。
     */
    private void requirePromotedFromTheSameLink(long project, String service, String artifactId, String delivery) {
        if (count("""
                SELECT COUNT(*) FROM project_releases r
                WHERE r.project_id=? AND r.environment='test' AND r.service=? AND r.artifact_id=?
                  AND r.status='healthy'
                  AND CASE WHEN r.delivery='consumer' THEN 'consumer' ELSE 'http' END=?
                """, project, service, artifactId, delivery) == 0) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new PromotionGate(service, delivery, "test_link_missing"));
        }
        if (count("""
                SELECT COUNT(*) FROM project_releases r
                JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
                WHERE r.project_id=? AND r.environment='test' AND r.service=? AND r.artifact_id=?
                  AND r.status='healthy' AND a.source_node_id IS NOT NULL
                  AND CASE WHEN r.delivery='consumer' THEN 'consumer' ELSE 'http' END=?
                """, project, service, artifactId, delivery) == 0) throw conflict();
    }

    /** 未声明按 HTTP。消费者只能装 Java 包，并且在增加代次之前拒绝。 */
    private void requireDelivery(long project, String service, String artifactId, String delivery) {
        String kind = jdbc.queryForObject(
                "SELECT kind FROM project_artifacts WHERE project_id=? AND id=?", String.class, project, artifactId);
        if ("consumer".equals(delivery) && !"java-jar".equals(kind)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new DeliveryGate(service, delivery, kind, "consumer_requires_jar"));
        }
    }

    private static String deliveryOf(String raw) {
        if (raw == null || raw.isBlank()) return "http";
        if (!Set.of("http", "consumer").contains(raw)) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        return raw;
    }

    private static String migrationPhase(String raw) {
        if (raw == null || raw.isBlank()) return "none";
        if (!Set.of("none", "expand", "contract").contains(raw)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return raw;
    }

    public ConfigVersions listConfigs(long project, String env, String service) {
        access.requireRead(project);
        if (!Set.of("dev", "test", "prod").contains(env) || !validService(service)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        var ids = jdbc.query("""
                SELECT id FROM service_config_versions
                WHERE project_id=? AND environment=? AND service=?
                ORDER BY version DESC LIMIT 33
                """, (rs, row) -> rs.getString(1), project, env, service);
        boolean truncated = ids.size() == 33;
        if (truncated) ids = ids.subList(0, 32);
        return new ConfigVersions(ids.stream().map(id -> readConfig(project, id)).toList(), truncated);
    }

    /** 再次提交同一请求只返回原版本。密钥值在写入前拒绝，表里只留引用名。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ConfigVersion publishConfig(long project, String env, ConfigPublish request) {
        requireRelease(project, env);
        var entries = normalizeEntries(request.entries());
        var refs = normalizeRefs(request.secretRefs(), entries);
        long user = access.principal().id();
        var existing = jdbc.query("""
                SELECT id FROM service_config_versions
                WHERE project_id=? AND published_by=? AND request_id=?
                """, (rs, row) -> rs.getString(1), project, user, request.requestId().toString());
        if (!existing.isEmpty()) {
            var stored = readConfig(project, existing.getFirst());
            if (!env.equals(stored.environment()) || !request.service().equals(stored.service())
                    || !entries.equals(stored.entries()) || !refs.equals(stored.secretRefs())) throw conflict();
            return stored;
        }
        jdbc.update("""
                INSERT INTO service_config_heads(project_id,environment,service) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE version=version
                """, project, env, request.service());
        long head = jdbc.queryForObject("""
                SELECT version FROM service_config_heads
                WHERE project_id=? AND environment=? AND service=? FOR UPDATE
                """, Long.class, project, env, request.service());
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO service_config_versions
                  (id,request_id,project_id,environment,service,version,published_by,published_at)
                VALUES (?,?,?,?,?,?,?,?)
                """, id, request.requestId().toString(), project, env, request.service(), head + 1, user, now());
        for (var entry : entries) {
            jdbc.update("INSERT INTO service_config_entries(version_id,entry_key,entry_value) VALUES (?,?,?)",
                    id, entry.key(), entry.value());
        }
        for (String ref : refs) {
            jdbc.update("INSERT INTO service_config_secret_refs(version_id,secret_name) VALUES (?,?)", id, ref);
        }
        jdbc.update("""
                UPDATE service_config_heads SET version=version+1
                WHERE project_id=? AND environment=? AND service=?
                """, project, env, request.service());
        return readConfig(project, id);
    }

    private List<ConfigEntry> normalizeEntries(List<ConfigEntry> raw) {
        var entries = raw == null ? List.<ConfigEntry>of() : raw;
        var seen = new java.util.HashSet<String>();
        var sorted = new ArrayList<ConfigEntry>();
        for (var entry : entries) {
            if (entry.key() == null || entry.value() == null || !NAME.matcher(entry.key()).matches()
                    || SECRET_MATERIAL.matcher(entry.key()).matches() || SECRET_MATERIAL.matcher(entry.value()).matches()
                    || entry.value().length() > 256 || entry.value().chars().anyMatch(ch -> ch < 32)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            if (!seen.add(entry.key())) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            sorted.add(entry);
        }
        sorted.sort(Comparator.comparing(ConfigEntry::key));
        return List.copyOf(sorted);
    }

    private List<String> normalizeRefs(List<String> raw, List<ConfigEntry> entries) {
        var refs = raw == null ? List.<String>of() : raw;
        var names = entries.stream().map(ConfigEntry::key).collect(Collectors.toSet());
        var sorted = new ArrayList<String>();
        for (String ref : refs) {
            if (ref == null || !NAME.matcher(ref).matches() || SECRET_MATERIAL.matcher(ref).matches() || !names.add(ref)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            sorted.add(ref);
        }
        sorted.sort(Comparator.naturalOrder());
        return List.copyOf(sorted);
    }

    private ConfigVersion readConfig(long project, String id) {
        var rows = jdbc.query("""
                SELECT environment, service, version FROM service_config_versions WHERE id=? AND project_id=?
                """, (rs, row) -> new ConfigVersion(id, rs.getString(1), rs.getString(2), rs.getLong(3), List.of(), List.of()),
                id, project);
        if (rows.isEmpty()) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        var head = rows.getFirst();
        var entries = jdbc.query("""
                SELECT entry_key, entry_value FROM service_config_entries WHERE version_id=? ORDER BY entry_key
                """, (rs, row) -> new ConfigEntry(rs.getString(1), rs.getString(2)), id);
        var refs = jdbc.query("SELECT secret_name FROM service_config_secret_refs WHERE version_id=? ORDER BY secret_name",
                (rs, row) -> rs.getString(1), id);
        return new ConfigVersion(id, head.environment(), head.service(), head.version(), List.copyOf(entries), List.copyOf(refs));
    }

    /** 配置必须属于这次发布的项目、环境和服务。缺省保持空，不自动绑到最新版本。 */
    private void requireConfig(long project, String env, String service, String configVersionId) {
        if (configVersionId == null) return;
        var rows = jdbc.query("""
                SELECT environment, service FROM service_config_versions WHERE id=? AND project_id=?
                """, (rs, row) -> new String[] {rs.getString(1), rs.getString(2)}, configVersionId, project);
        if (rows.isEmpty()) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        if (!env.equals(rows.getFirst()[0]) || !service.equals(rows.getFirst()[1])) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new ConfigBinding(env, service, configVersionId, "config_environment"));
        }
    }

    /**
     * 已经记下的依赖必须有一次 24 小时内拨通的检查，否则不增加代次。
     * 拨测由站点节点执行，不能要求它等于这次发布的节点，否则消费者发布永远对不上。
     * 没有依赖的服务保持原样。回滚不看这道门，避免检查过期时撤不回上一版。
     * 最近一次若是失败，即使更早有成功也不放行。同一 requestId 的重放在调用前已经返回。
     */
    private void requireDependenciesReachable(long project, String env, String service, String rollbackOf) {
        if (rollbackOf != null) return;
        var edges = jdbc.query("""
                SELECT id FROM project_service_dependencies
                WHERE project_id=? AND environment=? AND service=?
                ORDER BY id
                """, (rs, row) -> rs.getLong(1), project, env, service);
        for (long dependency : edges) {
            var probes = jdbc.query("""
                    SELECT status, reachable, app_server_id, finished_at FROM project_connection_checks
                    WHERE project_id=? AND dependency_id=?
                    ORDER BY id DESC LIMIT 1
                    """, (rs, row) -> new Probe(rs.getString("status"), reach(rs), rs.getLong("app_server_id"),
                    rs.getObject("finished_at", LocalDateTime.class)), project, dependency);
            String reason = dependencyReason(project, env, probes);
            if (reason != null) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                        new DependencyGate(service, dependency, reason));
            }
        }
    }

    private String dependencyReason(long project, String env, List<Probe> probes) {
        if (probes.isEmpty()) return "dependency_unverified";
        Probe probe = probes.getFirst();
        if ("failed".equals(probe.status())
                || ("succeeded".equals(probe.status()) && !Boolean.TRUE.equals(probe.reachable()))) {
            return "dependency_unreachable";
        }
        if (!"succeeded".equals(probe.status()) || probe.finished() == null
                || !probe.finished().isAfter(now().minusHours(24))
                || !assigned(project, env, probe.server())) {
            return "dependency_unverified";
        }
        return null;
    }

    private static Boolean reach(java.sql.ResultSet rs) throws java.sql.SQLException {
        return switch (rs.getObject("reachable")) {
            case null -> null;
            case Boolean value -> value;
            case Number value -> value.intValue() == 1;
            default -> null;
        };
    }

    private record Probe(String status, Boolean reachable, long server, LocalDateTime finished) { }

    /**
     * 生产新发布要先有一份未过期、且对象完全相同的授权。测试和开发不走这道门。
     * 回滚沿用已经创建的发布路径，不再要求把上一版重新批一次，否则坏版本撤不回来。
     * 同一 requestId 的发布重放在调用前已经返回，过期不会改写已经排队的那一代。
     */
    private void requireProductionAuthorization(long project, String env, String service, long server, String artifactId,
            String phase, String configVersionId, String delivery, String rollbackOf) {
        if (rollbackOf != null || !"prod".equals(env)) return;
        var expires = jdbc.query("""
                SELECT expires_at FROM release_authorizations
                WHERE project_id=? AND environment=? AND service=? AND server_id=? AND artifact_id=?
                  AND migration_phase=? AND delivery=?
                  AND ((config_version_id IS NULL AND ? IS NULL) OR config_version_id=?)
                ORDER BY expires_at DESC LIMIT 1
                """, (rs, row) -> rs.getObject(1, LocalDateTime.class),
                project, env, service, server, artifactId, phase, delivery, configVersionId, configVersionId);
        if (expires.isEmpty() || !expires.getFirst().isAfter(now())) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT, new AuthorizationGate(service, delivery,
                    expires.isEmpty() ? "authorization_missing" : "authorization_expired"));
        }
    }

    /**
     * 只给生产发授权。同一请求重放返回原行，不把有效期顺延。
     * 有效期必须晚于现在，并且不超过 24 小时，避免一份授权一直盖住后来的换包。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Authorization authorize(long project, String env, Authorize request) {
        requireRelease(project, env);
        if (!"prod".equals(env)) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        String artifactId = request.artifactId().toString();
        artifacts.find(project, artifactId);
        if (!assigned(project, env, request.serverId())) throw new BusinessException(ErrorCode.FORBIDDEN);
        String phase = migrationPhase(request.migration());
        String delivery = deliveryOf(request.delivery());
        String configVersionId = request.configVersionId() == null ? null : request.configVersionId().toString();
        requireConfig(project, env, request.service(), configVersionId);
        requireDelivery(project, request.service(), artifactId, delivery);
        long user = access.principal().id();
        var existing = findAuthorization(project, user, request.requestId().toString());
        if (existing != null) {
            if (existing.serverId() != request.serverId() || !request.service().equals(existing.service())
                    || !artifactId.equals(existing.artifactId()) || !phase.equals(existing.migrationPhase())
                    || !delivery.equals(existing.delivery())
                    || !Objects.equals(configVersionId, existing.configVersionId())
                    || !request.expiresAt().equals(existing.expiresAt())) throw conflict();
            return existing;
        }
        LocalDateTime current = now();
        if (!request.expiresAt().isAfter(current) || request.expiresAt().isAfter(current.plusHours(24))) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO release_authorizations
                  (id,request_id,project_id,environment,service,server_id,artifact_id,config_version_id,
                   migration_phase,delivery,expires_at,approved_by,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, request.requestId().toString(), project, env, request.service(), request.serverId(),
                artifactId, configVersionId, phase, delivery, request.expiresAt(), user, current);
        return findAuthorization(project, user, request.requestId().toString());
    }

    private Authorization findAuthorization(long project, long user, String requestId) {
        return jdbc.query("""
                SELECT id, environment, service, server_id, artifact_id, config_version_id, migration_phase, delivery,
                       expires_at, approved_by
                FROM release_authorizations
                WHERE project_id=? AND approved_by=? AND request_id=?
                """, (rs, row) -> new Authorization(rs.getString("id"), rs.getString("environment"),
                rs.getString("service"), rs.getLong("server_id"), rs.getString("artifact_id"),
                rs.getString("config_version_id"), rs.getString("migration_phase"), rs.getString("delivery"),
                rs.getObject("expires_at", LocalDateTime.class), rs.getLong("approved_by")),
                project, user, requestId).stream().findFirst().orElse(null);
    }

    /** 暂停只拒绝新的代次。同一 requestId 的重放在调用前已经返回。 */
    private void requireNotPaused(long project, String env, String service) {
        var hold = currentHold(project, env, service);
        if (hold.paused()) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT, hold);
    }

    private ReleaseHold currentHold(long project, String env, String service) {
        return jdbc.query("""
                SELECT held_by, held_at FROM release_holds
                WHERE project_id=? AND environment=? AND service=?
                """, (rs, row) -> new ReleaseHold(env, service, true, rs.getLong("held_by"),
                rs.getObject("held_at", LocalDateTime.class)), project, env, service)
                .stream().findFirst().orElse(new ReleaseHold(env, service, false, null, null));
    }

    private static boolean validService(String service) {
        return service != null && service.matches("[a-z][a-z0-9-]{0,62}");
    }

    private void requireRelease(long project, String env) {
        if (!Set.of("dev", "test", "prod").contains(env)) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        access.requireOwner(project);
        if ("prod".equals(env)) access.requireAdmin();
    }

    private int count(String sql, Object... args) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Integer.class, args));
    }

    private Release scoped(long project, String env, String id) {
        return jdbc.query(SELECT + " WHERE r.project_id=? AND r.environment=? AND r.id=?", ROW, project, env, id)
                .stream().findFirst().orElseThrow(ReleaseService::missing);
    }

    private Release forNode(long server, String id, boolean lock) {
        return jdbc.query(SELECT + " WHERE r.server_id=? AND r.id=?" + (lock ? " FOR UPDATE" : ""), ROW, server, id)
                .stream().findFirst().orElseThrow(ReleaseService::missing);
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    /** release_events.detail 与 project_releases.evidence 的列宽是 2048。 */
    private static String clip(String text) { return text.length() <= 2048 ? text : text.substring(0, 2048); }
    private static BusinessException conflict() { return new BusinessException(ErrorCode.RESOURCE_CONFLICT); }
    private static BusinessException missing() { return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND); }
}
