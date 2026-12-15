package cloide.server.module.coding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class CodingApprovalExpiryTests {
    private final ObjectMapper json = new ObjectMapper();
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final UUID worker = UUID.randomUUID();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private final CodingController.Create request = new CodingController.Create(
            UUID.randomUUID(), 4, "orders", "a".repeat(40), "edit", null, false, null);
    private final String hash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private SourceBaselineService baselines;
    private CodingService service;
    private UUID taskId;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V43__project_coding_tasks.sql"),
                new ClassPathResource("db/migration/V55__coding_snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V87__server_drains.sql"),
                new ClassPathResource("db/migration/V94__coding_approval_expiry.sql"),
                new ClassPathResource("db/migration/V111__coding_task_parent.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        when(access.principal()).thenReturn(new AuthenticatedUser(1L, "dev", "user", "approved", null, null));
        when(access.canRun(1, 2, 4)).thenReturn(true);
        baselines = new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc));
        service = serviceAt(clock);
        taskId = UUID.fromString(commit(() -> service.create(2, request)).taskId());
        commit(() -> service.poll(4, new CodingNodeController.Poll(worker, 2, "orders", null)));
        report(1, Map.of("type", "started"));
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void approvalBeforeExpiryCanStillBeApprovedAndRecordsTimestamps() {
        var approval = approval();
        var task = service.get(2, taskId);
        assertEquals("awaiting_approval", task.status());
        assertEquals(LocalDateTime.of(2026, 12, 15, 10, 0), task.approvalRequestedAt());
        assertEquals(LocalDateTime.of(2026, 12, 15, 10, 30), task.approvalExpiresAt());

        commit(() -> serviceAt(Clock.offset(clock, Duration.ofMinutes(29)))
                .decide(2, taskId, new CodingController.Decision(approval, true)));
        var decided = service.get(2, taskId);
        assertEquals(true, decided.decision());
        assertEquals(Map.of("action", "decision", "approvalId", approval.toString(), "allow", true),
                commit(() -> serviceAt(Clock.offset(clock, Duration.ofMinutes(29)))
                        .poll(4, new CodingNodeController.Poll(worker, 2, "orders", taskId))));
        report(3, Map.of("type", "change", "path", "a.java", "beforeHash", "missing",
                "afterHash", hash, "content", ""));
        var changed = service.get(2, taskId);
        assertEquals("running", changed.status());
        assertNull(changed.approvalId());
        assertNull(changed.approvalExpiresAt());
    }

    @Test
    void expiredApprovalCannotBeApprovedAndNodeReceivesDecline() {
        var approval = approval();
        var later = serviceAt(Clock.offset(clock, Duration.ofMinutes(31)));

        var rejected = assertThrows(BusinessException.class, () -> commit(() ->
                later.decide(2, taskId, new CodingController.Decision(approval, true))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, rejected.getErrorCode());

        // 超时自动拒绝后，节点下一次轮询拿到 allow=false，而不是必须等到有人点拒绝。
        assertEquals(Map.of("action", "decision", "approvalId", approval.toString(), "allow", false),
                commit(() -> later.poll(4, new CodingNodeController.Poll(worker, 2, "orders", taskId))));
        assertEquals(3, commit(() -> later.record(4, new CodingNodeController.Receipt(worker, taskId, 3,
                json.valueToTree(Map.of("type", "declined", "approvalId", approval.toString()))))));
        var declined = service.get(2, taskId);
        assertEquals("running", declined.status());
        assertNull(declined.approvalId());
        assertNull(declined.approvalExpiresAt());
        assertNull(declined.approvalRequestedAt());
    }

    @Test
    void scheduledSweepMarksExpiredApprovalDeclinedBeforeNodePoll() {
        var approval = approval();
        jdbc.update("UPDATE project_coding_tasks SET last_seen=? WHERE task_id=?",
                java.sql.Timestamp.from(Instant.parse("2099-01-01T00:00:00Z")), taskId);
        var later = serviceAt(Clock.offset(clock, Duration.ofMinutes(40)));
        later.expireLeases();
        assertEquals("awaiting_approval", service.get(2, taskId).status());
        assertEquals(false, service.get(2, taskId).decision());
        assertEquals(Map.of("action", "decision", "approvalId", approval.toString(), "allow", false),
                commit(() -> later.poll(4, new CodingNodeController.Poll(worker, 2, "orders", taskId))));
    }

    private UUID approval() {
        UUID approval = UUID.randomUUID();
        assertEquals(2, report(2, Map.of("type", "approval", "path", "a.java", "beforeHash", "missing",
                "afterHash", hash, "approvalId", approval.toString(), "content", "")));
        return approval;
    }

    private CodingService serviceAt(Clock at) {
        return new CodingService(jdbc, access, json, at, baselines, null);
    }

    private int report(int seq, Map<String, Object> event) {
        return commit(() -> service.record(4, new CodingNodeController.Receipt(worker, taskId, seq,
                json.valueToTree(event))));
    }

    private <T> T commit(Supplier<T> call) {
        return tx.execute(status -> call.get());
    }
}
