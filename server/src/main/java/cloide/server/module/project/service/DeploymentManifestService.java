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
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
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
