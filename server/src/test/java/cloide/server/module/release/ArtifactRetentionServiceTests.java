package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ArtifactRetentionServiceTests {
    private static final long PROJECT = 50L, OTHER_PROJECT = 51L, ACTOR = 5L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    @TempDir Path storage;
    private JdbcTemplate jdbc;
    private ArtifactFiles files;
    private ArtifactRetentionService retentions;
    private final ProjectAccess access = mock(ProjectAccess.class);

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V42__project_artifacts_and_releases.sql"),
                new ClassPathResource("db/migration/V50__artifact_build_origin.sql"),
                new ClassPathResource("db/migration/V60__project_acceptance_records.sql"),
                new ClassPathResource("db/migration/V68__artifact_source_architecture.sql"),
                new ClassPathResource("db/migration/V85__artifact_source_toolchains.sql"),
                new ClassPathResource("db/migration/V86__release_authorizations.sql"),
                new ClassPathResource("db/migration/V89__project_artifact_retention.sql"),
                new ClassPathResource("db/migration/V103__artifact_digest_locks.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        files = new ArtifactFiles(storage.toString(), 1024);
        retentions = new ArtifactRetentionService(jdbc, access, files, clock);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ACTOR, "owner", "user", "approved", null, null));
    }

    @AfterEach
    void close() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void policyCanBeReadSetClearedAndValidated() {
        var initial = retentions.get(PROJECT);
        assertNull(initial.retentionDays());
        assertNull(initial.updatedBy());

        var set = retentions.set(PROJECT, 30);
        assertEquals(PROJECT, set.projectId());
        assertEquals(30, set.retentionDays());
        assertEquals(ACTOR, set.updatedBy());
        assertEquals(LocalDateTime.of(2026, 12, 15, 10, 0), set.updatedAt());
        assertEquals(set, retentions.get(PROJECT));

        var updated = retentions.set(PROJECT, 7);
        assertEquals(7, updated.retentionDays());

        for (Integer invalid : new Integer[]{null, 0, 3651}) {
            assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                    assertThrows(BusinessException.class, () -> retentions.set(PROJECT, invalid)).getErrorCode());
        }
        assertEquals(7, retentions.get(PROJECT).retentionDays());

        var cleared = retentions.clear(PROJECT);
        assertNull(cleared.retentionDays());
        assertNull(retentions.get(PROJECT).retentionDays());
        verify(access, atLeastOnce()).requireOwner(PROJECT);
        verify(access, atLeastOnce()).requireRead(PROJECT);
    }

    @Test
    void cleanupDeletesOnlyExpiredUnreferencedArtifactsAndFreesUnusedBlobs() throws Exception {
        var expired = add(PROJECT, "2026-11-01T00:00:00", "expired");
        var fresh = add(PROJECT, "2026-12-10T00:00:00", "fresh");
        var released = add(PROJECT, "2026-11-01T00:00:00", "released");
        var authorized = add(PROJECT, "2026-11-01T00:00:00", "authorized");
        var accepted = add(PROJECT, "2026-11-01T00:00:00", "accepted");
        insertRelease(released.id());
        insertAuthorization(authorized.id());
        insertAcceptance("{\"releases\":[{\"artifactId\":\"" + accepted.id() + "\"}]}");

        retentions.set(PROJECT, 30);
        var result = retentions.cleanupExpired();

        assertEquals(1, result.policies());
        assertEquals(1, result.artifactsDeleted());
        assertEquals(1, result.blobsDeleted());
        assertEquals(0, result.blobFailures());
        assertEquals(0, count("SELECT COUNT(*) FROM project_artifacts WHERE id=?", expired.id()));
        assertFalse(blobExists(expired.sha256()));
        for (var kept : java.util.List.of(fresh, released, authorized, accepted)) {
            assertEquals(1, count("SELECT COUNT(*) FROM project_artifacts WHERE id=?", kept.id()));
            assertTrue(blobExists(kept.sha256()));
        }
        assertEquals(new ArtifactRetentionService.Cleanup(1, 0, 0, 0), retentions.cleanupExpired());
    }

    @Test
    void sharedBlobStaysUntilTheLastReferencingArtifactIsCleaned() throws Exception {
        var shared = sha("shared-bytes");
        var first = add(PROJECT, "2026-11-01T00:00:00", shared, "shared-bytes");
        var second = add(OTHER_PROJECT, "2026-11-01T00:00:00", shared, "shared-bytes");

        retentions.set(PROJECT, 30);
        var firstRun = retentions.cleanupExpired();
        assertEquals(1, firstRun.artifactsDeleted());
        assertEquals(0, firstRun.blobsDeleted());
        assertEquals(0, count("SELECT COUNT(*) FROM project_artifacts WHERE id=?", first.id()));
        assertTrue(blobExists(shared));
        assertEquals(1, count("SELECT COUNT(*) FROM project_artifacts WHERE id=?", second.id()));

        retentions.set(OTHER_PROJECT, 30);
        var secondRun = retentions.cleanupExpired();
        assertEquals(1, secondRun.artifactsDeleted());
        assertEquals(1, secondRun.blobsDeleted());
        assertFalse(blobExists(shared));
    }

    private Artifact add(long project, String createdAt, String content) throws Exception {
        return add(project, createdAt, sha(content), content);
    }

    private Artifact add(long project, String createdAt, String sha, String content) throws Exception {
        files.put(sha, new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_artifacts
                  (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, id, project, UUID.randomUUID().toString(), "orders", "a".repeat(40), "static-tar",
                sha, content.length(), ACTOR, LocalDateTime.parse(createdAt));
        return new Artifact(id, sha);
    }

    private void insertRelease(String artifactId) {
        jdbc.update("""
                INSERT INTO release_targets(project_id,environment,service,generation) VALUES (?, 'test', 'orders', 1)
                """, PROJECT);
        jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,status,
                   requested_by,created_at)
                VALUES (?,?,?,'test','orders',13,1,'deploy',?,'healthy',?,?)
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), PROJECT, artifactId, ACTOR,
                LocalDateTime.of(2026, 11, 1, 0, 0));
    }

    private void insertAuthorization(String artifactId) {
        jdbc.update("""
                INSERT INTO release_authorizations
                  (id,request_id,project_id,environment,service,server_id,artifact_id,migration_phase,delivery,
                   expires_at,approved_by,created_at)
                VALUES (?,?,?,'prod','orders',13,?,'none','http',?,?,?)
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), PROJECT, artifactId,
                LocalDateTime.of(2026, 12, 16, 0, 0), ACTOR, LocalDateTime.of(2026, 12, 15, 0, 0));
    }

    private void insertAcceptance(String evidenceJson) {
        jdbc.update("""
                INSERT INTO project_acceptance_records
                  (id,project_id,request_id,request_sha,created_by,merge_run_id,requirement_title,status,
                   evidence_json,created_at)
                VALUES (?,?,?,?,?,?,?,'accepted',?,?)
                """, UUID.randomUUID().toString(), PROJECT, UUID.randomUUID().toString(), "f".repeat(64), ACTOR,
                UUID.randomUUID().toString(), "订单取消", evidenceJson,
                LocalDateTime.of(2026, 12, 1, 0, 0));
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private boolean blobExists(String sha) {
        return Files.exists(storage.resolve(sha.substring(0, 2)).resolve(sha).resolve("blob"));
    }

    private static String sha(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private record Artifact(String id, String sha256) { }
}
