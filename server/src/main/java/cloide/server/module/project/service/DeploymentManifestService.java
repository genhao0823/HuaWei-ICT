package cloide.server.module.project.service;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目部署清单确认版本。导入或模板新建项目确认的 cloide.dev/v1alpha1 清单按项目保存，
 * 每次确认产生递增版本；同一项目、确认人和请求号的重放返回原版本。
 */
@Service
public class DeploymentManifestService {
    public record ManifestVersion(long projectId, int version, String sha256, JsonNode manifest,
            long confirmedBy, LocalDateTime confirmedAt) { }

    public record ManifestVersionSummary(long projectId, int version, String sha256, long confirmedBy,
            LocalDateTime confirmedAt, int serviceCount, String migration) { }

    public record ImpactReport(long projectId, int baseVersion, String baseSha256, Integer targetVersion,
            String targetSha256, boolean hasChanges, String breakingRisk, List<String> riskReasons,
            DeploymentManifestImpactAnalyzer.ReleaseChanges releaseChanges,
            List<DeploymentManifestImpactAnalyzer.ServiceChange> serviceChanges,
            List<DeploymentManifestImpactAnalyzer.DownstreamAffectedService> downstreamAffectedServices,
            List<DeploymentManifestImpactAnalyzer.ActiveDeployment> activeDeployments,
            List<String> requiredChecks) { }

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ObjectMapper json;
    private final Clock clock;

    public DeploymentManifestService(JdbcTemplate jdbc, ProjectAccess access, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
        this.clock = clock;
    }

    public ManifestVersion latest(long projectId) {
        access.requireRead(projectId);
        return readLatest(projectId).orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    @Transactional(readOnly = true)
    public List<ManifestVersionSummary> versions(long projectId) {
        access.requireRead(projectId);
        return jdbc.query("""
                SELECT project_id,version,manifest_sha256,manifest_json,confirmed_by,created_at
                FROM project_deployment_manifests WHERE project_id=?
                ORDER BY version DESC LIMIT 50
                """, (rs, row) -> {
            ManifestVersion version = map(rs);
            return new ManifestVersionSummary(projectId, version.version(), version.sha256(), version.confirmedBy(),
                    version.confirmedAt(), version.manifest().path("services").size(),
                    version.manifest().path("release").path("migration").textValue());
        }, projectId);
    }

    @Transactional(readOnly = true)
    public ManifestVersion version(long projectId, int version) {
        access.requireRead(projectId);
        return readVersion(projectId, version);
    }

    @Transactional(readOnly = true)
    public ImpactReport analyzeImpact(long projectId, Integer baseVersion, Integer targetVersion, JsonNode manifest) {
        access.requireRead(projectId);
        if ((targetVersion == null) == (manifest == null) || (baseVersion != null && baseVersion < 0)
                || (targetVersion != null && targetVersion < 1)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String targetSha256;
        Integer selectedTargetVersion = null;
        JsonNode targetManifest;
        if (manifest != null) {
            targetSha256 = sha256(DeploymentManifestValidator.validate(json, manifest));
            targetManifest = manifest;
        } else {
            ManifestVersion target = readVersion(projectId, targetVersion);
            selectedTargetVersion = target.version();
            targetSha256 = target.sha256();
            targetManifest = target.manifest();
        }

        int selectedBaseVersion = 0;
        String baseSha256 = null;
        JsonNode baseManifest = null;
        if (baseVersion == null) {
            Optional<ManifestVersion> latest = readLatest(projectId);
            if (latest.isPresent()) {
                selectedBaseVersion = latest.get().version();
                baseSha256 = latest.get().sha256();
                baseManifest = latest.get().manifest();
            }
        } else if (baseVersion > 0) {
            ManifestVersion base = readVersion(projectId, baseVersion);
            selectedBaseVersion = base.version();
            baseSha256 = base.sha256();
            baseManifest = base.manifest();
        }

        var analysis = DeploymentManifestImpactAnalyzer.compare(baseManifest, targetManifest);
        var active = activeDeployments(projectId, analysis);
        var assessment = DeploymentManifestImpactAnalyzer.assess(analysis, active);
        return new ImpactReport(projectId, selectedBaseVersion, baseSha256, selectedTargetVersion, targetSha256,
                analysis.hasChanges(), assessment.breakingRisk(), assessment.riskReasons(), analysis.releaseChanges(),
                analysis.serviceChanges(), analysis.downstreamAffectedServices(), active, assessment.requiredChecks());
    }

    private List<DeploymentManifestImpactAnalyzer.ActiveDeployment> activeDeployments(long projectId,
            DeploymentManifestImpactAnalyzer.Analysis analysis) {
        if (!analysis.hasChanges() || analysis.impactedServices().isEmpty()) return List.of();
        Set<String> direct = new TreeSet<>(analysis.directlyChangedServices());
        Set<String> impacted = analysis.impactedServices();
        String marks = impacted.stream().map(name -> "?").collect(Collectors.joining(","));
        var args = new ArrayList<Object>();
        args.add(projectId);
        args.addAll(impacted);
        return jdbc.query("""
                SELECT environment,service,delivery,server_id,id AS active_release_id,generation AS active_generation
                FROM (
                    SELECT r.environment,r.service,
                           CASE WHEN r.delivery='consumer' THEN 'consumer' ELSE 'http' END AS delivery,
                           r.server_id,r.id,r.generation,
                           ROW_NUMBER() OVER (
                               PARTITION BY r.environment,r.service,r.server_id,
                                    CASE WHEN r.delivery='consumer' THEN 'consumer' ELSE 'http' END
                               ORDER BY r.generation DESC,r.id DESC
                           ) AS rn
                    FROM project_releases r
                    WHERE r.project_id=? AND r.status='healthy' AND r.service IN (%s)
                ) AS ranked
                WHERE rn=1
                ORDER BY environment,service,delivery,server_id
                """.formatted(marks), (rs, row) -> {
            String service = rs.getString("service");
            return new DeploymentManifestImpactAnalyzer.ActiveDeployment(rs.getString("environment"), service,
                    rs.getString("delivery"), rs.getLong("server_id"), rs.getString("active_release_id"),
                    rs.getLong("active_generation"), direct.contains(service) ? "direct" : "downstream");
        }, args.toArray());
    }

    @Transactional
    public ManifestVersion confirm(long projectId, UUID requestId, Integer expectedVersion, JsonNode manifest) {
        access.requireDeveloper(projectId);
        if (requestId == null) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        String canonical = DeploymentManifestValidator.validate(json, manifest);
        long actor = access.principal().id();
        // 项目行锁让同一项目的确认版本号分配串行。
        jdbc.queryForList("SELECT id FROM projects WHERE id=? FOR UPDATE", Long.class, projectId);
        var replay = jdbc.query("""
                SELECT project_id,version,manifest_sha256,manifest_json,confirmed_by,created_at
                FROM project_deployment_manifests
                WHERE project_id=? AND confirmed_by=? AND request_id=?
                """, (rs, row) -> map(rs), projectId, actor, requestId.toString());
        if (!replay.isEmpty()) {
            ManifestVersion existing = replay.getFirst();
            if (!existing.manifest().equals(manifest)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return existing;
        }
        int latestVersion = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version),0) FROM project_deployment_manifests WHERE project_id=?",
                Integer.class, projectId);
        if (latestVersion == 0) {
            if (expectedVersion != null && expectedVersion != 0) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
        } else if (expectedVersion == null || expectedVersion != latestVersion) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        int version = latestVersion + 1;
        String sha = sha256(canonical);
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.update("""
                    INSERT INTO project_deployment_manifests
                      (project_id,version,request_id,confirmed_by,manifest_sha256,manifest_json,created_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, projectId, version, requestId.toString(), actor, sha, canonical, now);
        } catch (DuplicateKeyException raced) {
            var again = jdbc.query("""
                    SELECT project_id,version,manifest_sha256,manifest_json,confirmed_by,created_at
                    FROM project_deployment_manifests
                    WHERE project_id=? AND confirmed_by=? AND request_id=?
                    """, (rs, row) -> map(rs), projectId, actor, requestId.toString());
            if (!again.isEmpty() && again.getFirst().manifest().equals(manifest)) {
                return again.getFirst();
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return new ManifestVersion(projectId, version, sha, parse(canonical), actor, now);
    }

    private Optional<ManifestVersion> readLatest(long projectId) {
        return jdbc.query("""
                SELECT project_id,version,manifest_sha256,manifest_json,confirmed_by,created_at
                FROM project_deployment_manifests WHERE project_id=?
                ORDER BY version DESC LIMIT 1
                """, (rs, row) -> map(rs), projectId).stream().findFirst();
    }

    private ManifestVersion readVersion(long projectId, int version) {
        return jdbc.query("""
                SELECT project_id,version,manifest_sha256,manifest_json,confirmed_by,created_at
                FROM project_deployment_manifests WHERE project_id=? AND version=?
                """, (rs, row) -> map(rs), projectId, version).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    private ManifestVersion map(java.sql.ResultSet rs) throws java.sql.SQLException {
        JsonNode manifest = parse(rs.getString("manifest_json"));
        return new ManifestVersion(rs.getLong("project_id"), rs.getInt("version"),
                rs.getString("manifest_sha256"), manifest, rs.getLong("confirmed_by"),
                rs.getObject("created_at", LocalDateTime.class));
    }

    private JsonNode parse(String raw) {
        try {
            return json.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.DATABASE_ERROR);
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

}
