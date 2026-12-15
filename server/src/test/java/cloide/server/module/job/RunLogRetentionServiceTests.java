package cloide.server.module.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class RunLogRetentionServiceTests {
    private static final long PROJECT = 50L, OTHER = 51L, ACTOR = 5L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private RunLogRetentionService retentions;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V58__merge_build_runs.sql"),
                new ClassPathResource("db/migration/V60__project_acceptance_records.sql"),
                new ClassPathResource("db/migration/V92__project_run_log_retention.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        retentions = new RunLogRetentionService(jdbc, access, clock);
        when(access.principal()).thenReturn(new AuthenticatedUser(ACTOR, "owner", "user", "approved", null, null));
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void policyCanBeReadSetClearedAndValidated() {
        assertNull(retentions.get(PROJECT).retentionDays());
        var set = retentions.set(PROJECT, 30);
        assertEquals(30, set.retentionDays());
        assertEquals(ACTOR, set.updatedBy());
        assertEquals(LocalDateTime.of(2026, 12, 15, 10, 0), set.updatedAt());
        assertEquals(set, retentions.get(PROJECT));

        for (Integer invalid : new Integer[]{null, 0, 3651}) {
            assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                    assertThrows(BusinessException.class, () -> retentions.set(PROJECT, invalid)).getErrorCode());
        }
        assertEquals(30, retentions.get(PROJECT).retentionDays());
        assertNull(retentions.clear(PROJECT).retentionDays());
        assertNull(retentions.get(PROJECT).retentionDays());
        verify(access, atLeastOnce()).requireRead(PROJECT);
        verify(access, atLeastOnce()).requireOwner(PROJECT);
    }

    @Test
    void cleanupOnlyDeletesExpiredTerminalRunLogsAndProtectsAcceptanceJobs() {
        var oldSucceeded = job(PROJECT, "2026-11-01T00:00:00", "succeeded");
        logs(oldSucceeded, 3);
        var oldFailed = job(PROJECT, "2026-11-01T00:00:00", "failed");
        logs(oldFailed, 2);
        var running = job(PROJECT, "2026-11-01T00:00:00", "running");
        logs(running, 1);
        var fresh = job(PROJECT, "2026-12-10T00:00:00", "succeeded");
        logs(fresh, 1);
        var accepted = job(PROJECT, "2026-11-01T00:00:00", "succeeded");
        logs(accepted, 2);
        acceptance(accepted);
        var otherProject = job(OTHER, "2026-11-01T00:00:00", "succeeded");
        logs(otherProject, 1);
        var empty = job(PROJECT, "2026-11-01T00:00:00", "cancelled");

        retentions.set(PROJECT, 30);
        var result = retentions.cleanupExpired();

        assertEquals(1, result.policies());
        assertEquals(2, result.jobsCleaned());
        assertEquals(5, result.logsDeleted());
        assertEquals(0, logCount(oldSucceeded));
        assertEquals(0, logCount(oldFailed));
        assertEquals(1, logCount(running));
        assertEquals(1, logCount(fresh));
        assertEquals(2, logCount(accepted));
        assertEquals(1, logCount(otherProject));
        assertEquals(1, runCount(oldSucceeded));
        assertEquals(1, runCount(accepted));
        assertEquals(1, runCount(empty));
        assertEquals(new RunLogRetentionService.Cleanup(1, 0, 0), retentions.cleanupExpired());
    }

    private String job(long project, String createdAt, String status) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id,request_id,project_id,created_by,server_id,repository,commit_sha,status,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, id, UUID.randomUUID().toString(), project, ACTOR, 13, "orders", "a".repeat(40), status,
                LocalDateTime.parse(createdAt));
        return id;
    }

    private void logs(String jobId, int count) {
        for (int seq = 1; seq <= count; seq++) {
            jdbc.update("INSERT INTO project_run_logs(job_id,seq,log_text) VALUES (?,?,?)",
                    jobId, seq, "line " + seq);
        }
    }

    private void acceptance(String jobId) {
        String mergeRunId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_merge_runs
                  (id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,target_ref,
                   server_id,service,executor_id,status,delivery_id,job_id,created_at,updated_at)
                VALUES (?,?,?,1,9,?,1,1,'refs/heads/main',13,'orders',?, 'succeeded',?,?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, mergeRunId, PROJECT, 88L, "b".repeat(40), ACTOR, UUID.randomUUID().toString(), jobId);
        jdbc.update("""
                INSERT INTO project_acceptance_records
                  (id,project_id,request_id,request_sha,created_by,merge_run_id,requirement_title,status,created_at)
                VALUES (?,?,?,?,?,?,?,'accepted',CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), PROJECT, UUID.randomUUID().toString(), "c".repeat(64), ACTOR,
                mergeRunId, "订单取消");
    }

    private int logCount(String jobId) {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM project_run_logs WHERE job_id=?", Integer.class, jobId);
        return value == null ? 0 : value;
    }

    private int runCount(String jobId) {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM project_runs WHERE job_id=?", Integer.class, jobId);
        return value == null ? 0 : value;
    }
}
