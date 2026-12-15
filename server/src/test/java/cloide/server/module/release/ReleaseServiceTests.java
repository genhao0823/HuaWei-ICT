package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import cloide.server.module.job.ProjectRun;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

class ReleaseServiceTests {
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final ProjectRunService runs = mock(ProjectRunService.class);
    private final String runId = UUID.randomUUID().toString();
    private ArtifactService artifacts;
    private ReleaseService releases;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private Clock clock;
    @TempDir Path storage;

    @BeforeEach void start() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V42__project_artifacts_and_releases.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V48__node_job_capabilities.sql"),
                new ClassPathResource("db/migration/V50__artifact_build_origin.sql"),
                new ClassPathResource("db/migration/V58__merge_build_runs.sql"),
                new ClassPathResource("db/migration/V68__artifact_source_architecture.sql"),
                new ClassPathResource("db/migration/V69__release_holds.sql"),
                new ClassPathResource("db/migration/V70__release_migration_phase.sql"),
                new ClassPathResource("db/migration/V71__service_config_versions.sql"),
                new ClassPathResource("db/migration/V84__release_delivery.sql"),
                new ClassPathResource("db/migration/V85__artifact_source_toolchains.sql"),
                new ClassPathResource("db/migration/V86__release_authorizations.sql"),
                new ClassPathResource("db/migration/V78__project_service_dependencies.sql"),
                new ClassPathResource("db/migration/V79__project_connection_checks.sql"),
                new ClassPathResource("db/migration/V97__connection_check_dns_hostname.sql"),
                new ClassPathResource("db/migration/V87__server_drains.sql"),
                new ClassPathResource("db/migration/V103__artifact_digest_locks.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE servers(id BIGINT,deleted INTEGER)");
        jdbc.execute("CREATE TABLE project_nodes(project_id BIGINT,server_id BIGINT, environment VARCHAR)");
        jdbc.execute("CREATE TABLE users(id BIGINT,role VARCHAR,review_status VARCHAR)");
        jdbc.execute("CREATE TABLE project_members(user_id BIGINT,project_id BIGINT,member_role VARCHAR)");
        jdbc.update("INSERT INTO servers VALUES(11,0),(12,0)");
        jdbc.update("INSERT INTO project_nodes VALUES(1,11,'test'),(1,12,'prod')");
        jdbc.update("INSERT INTO users VALUES(5,'admin','approved')");
        when(access.principal()).thenReturn(new AuthenticatedUser(5L,"operator","admin","approved",null,null));
        successfulRun("succeeded");
        var clock = Clock.fixed(Instant.parse("2026-11-12T11:12:13Z"), ZoneOffset.UTC);
        this.clock = clock;
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        artifacts = new ArtifactService(jdbc, access, runs, new ArtifactFiles(storage.toString(), 100), clock);
        releases = sweptAfter(Duration.ZERO, new AppProperties());
    }

    /** 同一个库上换时钟和配置再装一个服务，用来把超时扫描推到“稍后”。 */
    private ReleaseService sweptAfter(Duration later, AppProperties properties) {
        return new ReleaseService(jdbc, access, artifacts, Clock.offset(clock, later), properties);
    }

    private void successfulRun(String status) {
        when(runs.read(1,runId)).thenReturn(new ProjectRun(runId,1,11,5,"orders","1".repeat(40),null,status,
                status.equals("succeeded") ? 0 : 1, "", null, null, 1, "", null, null));
    }

    @AfterEach void stop() { if (jdbc != null) jdbc.execute("SHUTDOWN"); }
    private <T> T commit(Supplier<T> work) { return tx.execute(ignored -> work.get()); }
    private ArtifactService.Artifact upload(String text) throws Exception {
        return upload("static-tar", text);
    }

    private ArtifactService.Artifact upload(String kind, String text) throws Exception {
        byte[] data = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        return artifacts.upload(1, runId, kind, digest, new ByteArrayInputStream(data));
    }
    private ReleaseService.Deploy request(ArtifactService.Artifact a, long server) {
        return new ReleaseService.Deploy(UUID.randomUUID(), UUID.fromString(a.id()), server, "orders");
    }
    private void report(long node, ReleaseService.Release r, String status) {
        tx.executeWithoutResult(ignored -> releases.report(node, r.id(), new ReleaseService.Receipt(r.sha256(), status, "probe " + status)));
    }

    @Test void identicalUploadsPreserveMetadataAndCorruptedObjectsFailClosed() throws Exception {
        var artifact = upload("static");
        assertNull(artifact.sourceArch());
        assertNull(artifact.sourceToolchains());
        assertEquals(artifact, upload("static"));
        assertEquals(1, artifacts.list(1).size());
        try (var read = artifacts.download(1, artifact.id()).getBody().getInputStream()) {
            assertArrayEquals("static".getBytes(), read.readAllBytes());
        }
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> artifacts.download(2, artifact.id())).getErrorCode());
        assertThrows(BusinessException.class, () -> artifacts.upload(1, runId, "java-jar", artifact.sha256(),
                new ByteArrayInputStream(new byte[101])));
        successfulRun("failed");
        assertThrows(BusinessException.class, () -> upload("second"));
        successfulRun("succeeded");
        Files.writeString(storage.resolve(artifact.sha256().substring(0,2)).resolve(artifact.sha256()).resolve("blob"), "broken");
        assertThrows(BusinessException.class, () -> artifacts.download(1, artifact.id()));
        assertThrows(BusinessException.class, () -> upload("static"));
    }

    @Test void receiptAndPromotionKeepSameObjectAndUndoCreatesNewGeneration() throws Exception {
        var first = upload("v1");
        var second = upload("v2");
        var production = request(first, 12);
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1,"prod", production)));
        var test = request(first, 11);
        var candidate = commit(() -> releases.deploy(1, "test", test));
        assertEquals(candidate.id(), commit(() -> releases.deploy(1, "test", test)).id());
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test", request(second,11))));
        assertEquals("applying", commit(() -> releases.claim(11, 1L, "test", "orders")).status());
        assertEquals(candidate.id(), commit(() -> releases.claim(11, null, null, null)).id());
        assertThrows(BusinessException.class, () -> releases.downloadForNode(12,candidate.id()));
        assertEquals(first, releases.downloadForNode(11,candidate.id()));
        report(11, candidate, "healthy");
        report(11, candidate, "healthy");
        assertThrows(BusinessException.class, () -> report(11, candidate,"failed"));
        assertEquals(List.of("queued","applying","healthy"), releases.events(1,"test",candidate.id()).stream().map(ReleaseService.Event::status).toList());
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1,"prod",production)),
                "人工关联成功测试的文件不能独立证明是本次运行的构建产物");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?",first.id());
        allowProd(first, 12, null, null, null);
        var prod = commit(() -> releases.deploy(1,"prod",production));
        assertEquals(first.sha256(), prod.sha256());
        verify(access, times(4)).requireAdmin();
        var upgrade = commit(() -> releases.deploy(1,"test",request(second,11)));
        commit(() -> releases.claim(11,null,null,null));
        report(11, upgrade, "uncertain");
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test", request(first,11))));
        report(11, upgrade, "healthy");
        var undo = new ReleaseService.Retry(UUID.randomUUID());
        var rollback = commit(() -> releases.rollback(1,"test",upgrade.id(),undo));
        assertEquals(3,rollback.generation());
        assertEquals(first.sha256(),rollback.sha256());
        commit(() -> releases.claim(11,null,null,null));
        report(11,rollback,"healthy");
        assertEquals(rollback.id(),commit(() -> releases.rollback(1,"test",upgrade.id(),undo)).id());
        assertThrows(BusinessException.class, () -> commit(() -> releases.rollback(1,"test",upgrade.id(),
                new ReleaseService.Retry(UUID.randomUUID()))));
    }

    @Test void revocationAndAssignmentChangesFenceDispatchAndKeepUnknownState() throws Exception {
        var a = upload("a");
        var request = request(a,11);
        var first = commit(() -> releases.deploy(1,"test",request));
        jdbc.update("UPDATE users SET review_status='pending'");
        assertNull(commit(() -> releases.claim(11,null,null,null)));
        assertEquals("cancelled",releases.list(1,"test").getFirst().status());
        assertThrows(BusinessException.class, () -> report(11,first,"healthy"));
        jdbc.update("UPDATE users SET review_status='approved'");
        var second = commit(() -> releases.deploy(1,"test",request(a,11)));
        commit(() -> releases.claim(11,null,null,null));
        assertThrows(BusinessException.class, () -> commit(() -> releases.cancel(1,"test",second.id())));
        jdbc.update("DELETE FROM project_nodes WHERE server_id=11");
        assertThrows(BusinessException.class, () -> releases.downloadForNode(11,second.id()));
        assertNull(commit(() -> releases.claim(11,null,null,null)));
        assertEquals("uncertain",releases.events(1,"test",second.id()).getLast().status());
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "Prod", request(a,12))));
    }

    @Test void voidingUncertainReleaseUnblocksServiceAndLateReceiptsOnlyLeaveEvents() throws Exception {
        var a = upload("a");
        var stuck = commit(() -> releases.deploy(1,"test",request(a,11)));
        commit(() -> releases.claim(11,null,null,null));
        report(11, stuck, "uncertain");
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1,"test",request(a,11))));
        // 人工核实后作废是 uncertain 离开活跃状态的唯一出口，作废后同一服务才能再次发布。
        assertEquals("cancelled", commit(() -> releases.cancel(1,"test",stuck.id())).status());
        var next = commit(() -> releases.deploy(1,"test",request(a,11)));
        assertNotEquals(stuck.id(), next.id());
        // 执行器每轮先补报未确认回执：作废后的迟到回执必须成功，否则节点不再领取新发布。
        report(11, stuck, "healthy");
        assertEquals("cancelled", releases.list(1,"test").stream()
                .filter(r -> r.id().equals(stuck.id())).findFirst().orElseThrow().status());
        assertEquals(List.of("queued","applying","uncertain","cancelled","late_receipt"),
                releases.events(1,"test",stuck.id()).stream().map(ReleaseService.Event::status).toList());
        assertEquals("node", releases.events(1,"test",stuck.id()).getLast().actorType());
    }

    @Test void staleApplyingSweepMarksUncertainWithoutLoginPrincipalAndNodeEvidenceStillWins() throws Exception {
        var a = upload("a");
        var stale = commit(() -> releases.deploy(1,"test",request(a,11)));
        commit(() -> releases.claim(11,null,null,null));
        // 未到默认 30 分钟时限不动。
        assertEquals(0, (int) commit(() -> sweptAfter(Duration.ofMinutes(29), new AppProperties()).sweepStaleApplying()));
        assertEquals("applying", releases.list(1,"test").getFirst().status());
        // 时限可配：调到 60 分钟后，第 31 分钟仍不动。
        var hour = new AppProperties();
        hour.getRelease().setApplyingTimeoutMinutes(60);
        assertEquals(0, (int) commit(() -> sweptAfter(Duration.ofMinutes(31), hour).sweepStaleApplying()));
        // 调度线程没有登录主体：扫描全程不得经过 ProjectAccess（#01 的同类问题）。
        clearInvocations(access);
        assertEquals(1, (int) commit(() -> sweptAfter(Duration.ofMinutes(31), new AppProperties()).sweepStaleApplying()));
        verifyNoInteractions(access);
        assertEquals("uncertain", releases.list(1,"test").getFirst().status());
        assertEquals("system", releases.events(1,"test",stale.id()).getLast().actorType());
        // 扫描只是把状态变成待核实，服务仍被占住；重启的节点补报自己的 uncertain 证据必须被接受。
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1,"test",request(a,11))));
        report(11, stale, "uncertain");
        assertEquals("probe uncertain", releases.list(1,"test").getFirst().evidence());
        assertEquals("cancelled", commit(() -> releases.cancel(1,"test",stale.id())).status());
        assertNotEquals(stale.id(), commit(() -> releases.deploy(1,"test",request(a,11))).id());
    }

    @Test void unclaimedReleaseIsCancelledAndTheSameRequestStaysCancelled() throws Exception {
        var a = upload("a");
        var waiting = request(a, 11);
        var queued = commit(() -> releases.deploy(1, "test", waiting));
        var billing = upload("billing-bytes");
        var other = commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(billing.id()), 11L, "billing")));
        commit(() -> releases.claim(11, 1L, "test", "orders"));
        assertEquals("applying", releases.list(1, "test").stream()
                .filter(r -> r.id().equals(queued.id())).findFirst().orElseThrow().status());
        assertEquals("queued", releases.list(1, "test").stream()
                .filter(r -> r.id().equals(other.id())).findFirst().orElseThrow().status());
        clearInvocations(access);
        assertEquals(0, (int) commit(() -> sweptAfter(Duration.ofMinutes(29), new AppProperties()).sweepStaleApplying()));
        assertEquals(2, (int) commit(() -> sweptAfter(Duration.ofMinutes(31), new AppProperties()).sweepStaleApplying()));
        verifyNoInteractions(access);
        var orders = releases.list(1, "test").stream().filter(r -> r.id().equals(queued.id())).findFirst().orElseThrow();
        var side = releases.list(1, "test").stream().filter(r -> r.id().equals(other.id())).findFirst().orElseThrow();
        assertEquals("uncertain", orders.status());
        assertEquals("cancelled", side.status());
        assertEquals("节点在时限内没有认领，发布未下发，已取消", side.evidence());
        assertEquals("system", releases.events(1, "test", other.id()).getLast().actorType());
        assertEquals(side.id(), commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(
                UUID.fromString(jdbc.queryForObject(
                        "SELECT request_id FROM project_releases WHERE id=?", String.class, other.id())),
                UUID.fromString(billing.id()), 11L, "billing"))).id());
        assertEquals("cancelled", commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(
                UUID.fromString(jdbc.queryForObject(
                        "SELECT request_id FROM project_releases WHERE id=?", String.class, other.id())),
                UUID.fromString(billing.id()), 11L, "billing"))).status());
        var again = commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(billing.id()), 11L, "billing")));
        assertNotEquals(other.id(), again.id());
        assertEquals("queued", again.status());
    }

    @Test void drainingNodeRefusesNewGenerationsAndLetsAnApplyingReleaseFinish() throws Exception {
        var a = upload("a");
        var first = commit(() -> releases.deploy(1, "test", request(a, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, first, "healthy");
        var secondRequest = request(a, 11);
        var second = commit(() -> releases.deploy(1, "test", secondRequest));
        commit(() -> releases.claim(11, null, null, null));
        report(11, second, "healthy");
        drain(11);
        Long generation = jdbc.queryForObject("""
                SELECT generation FROM release_targets
                WHERE project_id=1 AND environment='test' AND service='orders'
                """, Long.class);
        var blocked = assertThrows(BusinessException.class,
                () -> commit(() -> releases.deploy(1, "test", request(a, 11))));
        assertEquals(new ReleaseService.NodeDrain(11L, "node_draining"), blocked.getData());
        var undo = assertThrows(BusinessException.class, () -> commit(() -> releases.rollback(1, "test", second.id(),
                new ReleaseService.Retry(UUID.randomUUID()))));
        assertEquals(new ReleaseService.NodeDrain(11L, "node_draining"), undo.getData());
        assertEquals(generation, jdbc.queryForObject("""
                SELECT generation FROM release_targets
                WHERE project_id=1 AND environment='test' AND service='orders'
                """, Long.class));
        assertEquals(second.id(), commit(() -> releases.deploy(1, "test", secondRequest)).id());
        jdbc.update("DELETE FROM server_drains WHERE server_id=11");
        var waiting = commit(() -> releases.deploy(1, "test", request(a, 11)));
        drain(11);
        assertNull(commit(() -> releases.claim(11, null, null, null)));
        assertEquals("cancelled", releases.list(1, "test").stream()
                .filter(r -> r.id().equals(waiting.id())).findFirst().orElseThrow().status());
        jdbc.update("DELETE FROM server_drains WHERE server_id=11");
        var applying = commit(() -> releases.deploy(1, "test", request(a, 11)));
        assertEquals("applying", commit(() -> releases.claim(11, null, null, null)).status());
        drain(11);
        assertEquals(applying.id(), commit(() -> releases.claim(11, null, null, null)).id());
        assertEquals("applying", releases.list(1, "test").stream()
                .filter(r -> r.id().equals(applying.id())).findFirst().orElseThrow().status());
    }

    private void drain(long server) {
        jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (?,?,?)",
                server, 5L, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    @Test void mismatchedArchitectureLeavesTheRunningVersionInPlace() throws Exception {
        jdbc.update("INSERT INTO servers VALUES(13,0)");
        jdbc.update("INSERT INTO project_nodes VALUES(1,13,'test')");
        putArch(11, "amd64");
        putArch(13, "arm64");
        var built = upload("built");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11, source_arch='amd64' WHERE id=?", built.id());
        var mismatch = assertThrows(BusinessException.class,
                () -> commit(() -> releases.deploy(1, "test", request(built, 13))));
        assertEquals(new ReleaseService.ArchitectureGate("amd64", "arm64", 11L, 13L, "architecture_mismatch"),
                mismatch.getData());
        assertTrue(releases.list(1, "test").isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM release_targets", Integer.class));

        var placed = commit(() -> releases.deploy(1, "test", request(built, 11)));
        assertEquals(1, placed.generation());
        commit(() -> releases.claim(11, null, null, null));
        report(11, placed, "healthy");

        var next = upload("next");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11, source_arch='amd64' WHERE id=?", next.id());
        var current = commit(() -> releases.deploy(1, "test", request(next, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, current, "healthy");
        putArch(11, "arm64");
        long generation = jdbc.queryForObject("""
                SELECT generation FROM release_targets WHERE project_id=1 AND environment='test' AND service='orders'
                """, Long.class);
        var blocked = assertThrows(BusinessException.class, () -> commit(() -> releases.rollback(1, "test", current.id(),
                new ReleaseService.Retry(UUID.randomUUID()))));
        assertEquals(new ReleaseService.ArchitectureGate("amd64", "arm64", 11L, 11L, "architecture_mismatch"),
                blocked.getData());
        assertEquals("healthy", releases.list(1, "test").stream().filter(row -> row.id().equals(current.id()))
                .findFirst().orElseThrow().status());
        assertEquals(generation, jdbc.queryForObject("""
                SELECT generation FROM release_targets WHERE project_id=1 AND environment='test' AND service='orders'
                """, Long.class));
    }

    @Test void eachAssignedNodeShowsTheHealthyVersionStillServing() throws Exception {
        jdbc.update("INSERT INTO servers VALUES(13,0)");
        jdbc.update("INSERT INTO project_nodes VALUES(1,13,'test'),(2,11,'test')");
        var idle = releases.nodeVersions(1, "test", "orders");
        assertFalse(idle.truncated());
        assertEquals(List.of(11L, 13L), idle.nodes().stream().map(ReleaseService.NodeVersion::serverId).toList());
        assertTrue(idle.nodes().stream().allMatch(node -> node.activeReleaseId() == null && node.inflightReleaseId() == null));
        assertTrue(releases.nodeVersions(2, "test", "orders").nodes().stream()
                .allMatch(node -> node.activeReleaseId() == null));

        var first = upload("v1");
        var queued = commit(() -> releases.deploy(1, "test", request(first, 11)));
        var waiting = version(11);
        assertNull(waiting.activeReleaseId());
        assertNull(waiting.consumerReleaseId());
        assertEquals(queued.id(), waiting.inflightReleaseId());
        assertEquals("queued", waiting.inflightStatus());
        assertEquals("http", waiting.inflightDelivery());
        assertNull(version(13).inflightReleaseId());
        assertNull(releases.nodeVersions(2, "test", "orders").nodes().getFirst().inflightReleaseId());

        commit(() -> releases.claim(11, null, null, null));
        report(11, queued, "healthy");
        var serving = version(11);
        assertEquals(queued.id(), serving.activeReleaseId());
        assertEquals(1L, serving.activeGeneration());
        assertEquals(first.id(), serving.activeArtifactId());
        assertEquals(first.sha256(), serving.activeSha256());
        assertEquals("deploy", serving.activeAction());
        assertNull(serving.inflightReleaseId());
        assertTrue(releases.nodeVersions(1, "test", "billing").nodes().stream()
                .allMatch(node -> node.activeReleaseId() == null));

        var second = upload("v2");
        var candidate = commit(() -> releases.deploy(1, "test", request(second, 11)));
        commit(() -> releases.claim(11, null, null, null));
        var applying = version(11);
        assertEquals(queued.id(), applying.activeReleaseId());
        assertEquals(candidate.id(), applying.inflightReleaseId());
        assertEquals("applying", applying.inflightStatus());
        report(11, candidate, "failed");
        assertEquals(queued.id(), version(11).activeReleaseId());
        assertNull(version(11).inflightReleaseId());

        var third = upload("v3");
        var upgrade = commit(() -> releases.deploy(1, "test", request(third, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, upgrade, "healthy");
        var rolled = commit(() -> releases.rollback(1, "test", upgrade.id(), new ReleaseService.Retry(UUID.randomUUID())));
        commit(() -> releases.claim(11, null, null, null));
        report(11, rolled, "healthy");
        var current = version(11);
        assertEquals(rolled.id(), current.activeReleaseId());
        assertEquals("rollback", current.activeAction());
        assertEquals(4L, current.activeGeneration());
        assertEquals(first.sha256(), current.activeSha256());

        jdbc.update("UPDATE servers SET deleted=1 WHERE id=13");
        assertEquals(List.of(11L), releases.nodeVersions(1, "test", "orders").nodes().stream()
                .map(ReleaseService.NodeVersion::serverId).toList());
        assertEquals(List.of(12L), releases.nodeVersions(1, "prod", "orders").nodes().stream()
                .map(ReleaseService.NodeVersion::serverId).toList());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> releases.nodeVersions(1, "Prod", "orders")).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> releases.nodeVersions(1, "test", "Orders")).getErrorCode());
    }

    @Test void pauseRejectsANewGenerationAndStillLetsTheQueuedReleaseFinish() throws Exception {
        var first = upload("held-v1");
        var second = upload("held-v2");
        var queued = commit(() -> releases.deploy(1, "test", request(first, 11)));
        var heldAt = LocalDateTime.of(2026, 11, 12, 11, 12, 13);
        var hold = commit(() -> releases.setPaused(1, "test", "orders", true));
        assertEquals(new ReleaseService.ReleaseHold("test", "orders", true, 5L, heldAt), hold);
        assertEquals(hold, releases.hold(1, "test", "orders"));
        commit(() -> releases.setPaused(1, "test", "orders", true));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM release_holds", Integer.class));

        assertEquals("applying", commit(() -> releases.claim(11, 1L, "test", "orders")).status());
        report(11, queued, "healthy");

        var blocked = assertThrows(BusinessException.class,
                () -> commit(() -> releases.deploy(1, "test", request(second, 11))));
        assertEquals(hold, blocked.getData());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_releases WHERE service='orders'", Integer.class));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT generation FROM release_targets WHERE service='orders'", Long.class));

        assertEquals(new ReleaseService.ReleaseHold("test", "orders", false, null, null),
                commit(() -> releases.setPaused(1, "test", "orders", false)));
        var upgrade = commit(() -> releases.deploy(1, "test", request(second, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, upgrade, "healthy");

        var pausedAgain = commit(() -> releases.setPaused(1, "test", "orders", true));
        var rolled = assertThrows(BusinessException.class,
                () -> commit(() -> releases.rollback(1, "test", upgrade.id(), new ReleaseService.Retry(UUID.randomUUID()))));
        assertEquals(pausedAgain, rolled.getData());
        assertEquals(2L, jdbc.queryForObject(
                "SELECT generation FROM release_targets WHERE service='orders'", Long.class));

        var billing = commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(second.id()), 11L, "billing")));
        assertEquals("queued", billing.status());
        assertEquals(new ReleaseService.ReleaseHold("test", "billing", false, null, null),
                releases.hold(1, "test", "billing"));

        commit(() -> releases.setPaused(1, "test", "orders", false));
        var resumed = commit(() -> releases.rollback(1, "test", upgrade.id(), new ReleaseService.Retry(UUID.randomUUID())));
        assertEquals(3L, resumed.generation());
        assertEquals("rollback", resumed.action());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> releases.setPaused(1, "test", "Orders", true)).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> releases.hold(1, "stage", "orders")).getErrorCode());
    }

    @Test void contractWaitsForAnExpandAndAClosedWindowRejectsRollback() throws Exception {
        var first = upload("schema-v1");
        var second = upload("schema-v2");
        assertEquals(new ReleaseService.SchemaWindow("test", "orders", false, "none", null, null),
                releases.schemaWindow(1, "test", "orders"));
        var blocked = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test",
                request(first, 11, "contract"))));
        assertEquals(new ReleaseService.MigrationGate("test", "orders", "contract", "contract_without_expand"),
                blocked.getData());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_releases", Integer.class));

        var expanded = commit(() -> releases.deploy(1, "test", request(first, 11, "expand")));
        assertEquals("expand", expanded.migrationPhase());
        commit(() -> releases.claim(11, 1L, "test", "orders"));
        report(11, expanded, "healthy");
        var open = releases.schemaWindow(1, "test", "orders");
        assertEquals(new ReleaseService.SchemaWindow("test", "orders", true, "expand", expanded.id(), 1L), open);
        assertEquals(new ReleaseService.SchemaWindow("test", "billing", false, "none", null, null),
                releases.schemaWindow(1, "test", "billing"));

        var upgraded = commit(() -> releases.deploy(1, "test", request(second, 11, "none")));
        commit(() -> releases.claim(11, null, null, null));
        report(11, upgraded, "healthy");
        var rolled = commit(() -> releases.rollback(1, "test", upgraded.id(), new ReleaseService.Retry(UUID.randomUUID())));
        assertEquals("none", rolled.migrationPhase());
        assertEquals(expanded.id(), open.releaseId());
        commit(() -> releases.claim(11, null, null, null));
        report(11, rolled, "healthy");
        assertTrue(releases.schemaWindow(1, "test", "orders").open());

        var failed = commit(() -> releases.deploy(1, "test", request(second, 11, "contract")));
        commit(() -> releases.claim(11, null, null, null));
        report(11, failed, "failed");
        assertTrue(releases.schemaWindow(1, "test", "orders").open());

        var contracted = commit(() -> releases.deploy(1, "test", request(second, 11, "contract")));
        commit(() -> releases.claim(11, null, null, null));
        report(11, contracted, "healthy");
        var closed = releases.schemaWindow(1, "test", "orders");
        assertEquals(new ReleaseService.SchemaWindow("test", "orders", false, "contract", contracted.id(),
                contracted.generation()), closed);
        var undo = assertThrows(BusinessException.class, () -> commit(() -> releases.rollback(1, "test",
                contracted.id(), new ReleaseService.Retry(UUID.randomUUID()))));
        assertEquals(new ReleaseService.MigrationGate("test", "orders", "none", "schema_contracted"), undo.getData());
        assertEquals(contracted.generation(), jdbc.queryForObject(
                "SELECT generation FROM release_targets WHERE service='orders'", Long.class));
        var forward = commit(() -> releases.deploy(1, "test", request(first, 11, null)));
        assertEquals("none", forward.migrationPhase());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> releases.deploy(1, "test", request(first, 11, "shrink"))).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> releases.schemaWindow(1, "stage", "orders")).getErrorCode());
    }

    private ReleaseService.Deploy request(ArtifactService.Artifact artifact, long server, String migration) {
        return new ReleaseService.Deploy(UUID.randomUUID(), UUID.fromString(artifact.id()), server, "orders", migration);
    }

    private long depend(String env, String service) {
        jdbc.update("""
                INSERT INTO project_service_dependencies
                  (project_id,environment,service,instance_id,actor_id,recorded_at)
                VALUES (1,?,?,1,5,?)
                """, env, service, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        return jdbc.queryForObject("SELECT MAX(id) FROM project_service_dependencies", Long.class);
    }

    private void probe(long dependency, long server, String status, boolean reachable) {
        LocalDateTime current = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO project_connection_checks
                  (check_id,project_id,dependency_id,request_id,actor_id,app_server_id,listen_host,listen_port,
                   status,reachable,deadline,created_at,finished_at)
                VALUES (?,?,?,?,?,?, '127.0.0.1',5432,?,?,?,?,?)
                """, UUID.randomUUID().toString(), 1L, dependency, UUID.randomUUID().toString(), 5L, server,
                status, reachable ? 1 : 0, current.plusHours(1), current, current);
    }

    private ReleaseService.Authorization allowProd(ArtifactService.Artifact artifact, long server, String migration,
            String configId, String delivery) {
        return commit(() -> releases.authorize(1, "prod", new ReleaseService.Authorize(UUID.randomUUID(),
                UUID.fromString(artifact.id()), server, "orders", migration,
                configId == null ? null : UUID.fromString(configId), delivery,
                LocalDateTime.ofInstant(clock.instant().plus(Duration.ofHours(1)), ZoneOffset.UTC))));
    }

    @Test void configVersionIsFrozenPerEnvironmentAndDoesNotStoreSecretValues() throws Exception {
        var leaked = new ReleaseService.ConfigPublish(UUID.randomUUID(), "orders",
                List.of(new ReleaseService.ConfigEntry("db-password", "8080")), List.of());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> commit(() -> releases.publishConfig(1, "test", leaked))).getErrorCode());
        var hidden = new ReleaseService.ConfigPublish(UUID.randomUUID(), "orders",
                List.of(new ReleaseService.ConfigEntry("note", "secret-value")), List.of("orders-db"));
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> commit(() -> releases.publishConfig(1, "test", hidden))).getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM service_config_versions", Integer.class));

        var request = new ReleaseService.ConfigPublish(UUID.randomUUID(), "orders",
                List.of(new ReleaseService.ConfigEntry("port", "8080")), List.of("orders-db"));
        var testConfig = commit(() -> releases.publishConfig(1, "test", request));
        assertEquals(testConfig, commit(() -> releases.publishConfig(1, "test", request)));
        assertEquals(1L, testConfig.version());
        assertEquals(List.of("orders-db"), testConfig.secretRefs());
        var changed = new ReleaseService.ConfigPublish(request.requestId(), "orders",
                List.of(new ReleaseService.ConfigEntry("port", "9090")), List.of("orders-db"));
        assertThrows(BusinessException.class, () -> commit(() -> releases.publishConfig(1, "test", changed)));
        var prodConfig = commit(() -> releases.publishConfig(1, "prod", new ReleaseService.ConfigPublish(UUID.randomUUID(),
                "orders", List.of(new ReleaseService.ConfigEntry("port", "9090")), List.of("orders-db"))));

        var first = upload("cfg-v1");
        var second = upload("cfg-v2");
        var crossed = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test",
                deploy(first, 11, prodConfig.id()))));
        assertEquals(new ReleaseService.ConfigBinding("test", "orders", prodConfig.id(), "config_environment"),
                crossed.getData());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_releases", Integer.class));

        var placed = commit(() -> releases.deploy(1, "test", deploy(first, 11, testConfig.id())));
        assertEquals(testConfig.id(), placed.configVersionId());
        assertEquals(ErrorCode.FORBIDDEN, assertThrows(BusinessException.class,
                () -> releases.configForNode(11, placed.id())).getErrorCode());
        commit(() -> releases.claim(11, 1L, "test", "orders"));
        var shown = releases.configForNode(11, placed.id());
        assertEquals(List.of(new ReleaseService.ConfigEntry("port", "8080")), shown.entries());
        assertEquals(List.of("orders-db"), shown.secretRefs());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> releases.configForNode(12, placed.id())).getErrorCode());
        report(11, placed, "healthy");
        assertEquals(ErrorCode.FORBIDDEN, assertThrows(BusinessException.class,
                () -> releases.configForNode(11, placed.id())).getErrorCode());

        var nextConfig = commit(() -> releases.publishConfig(1, "test", new ReleaseService.ConfigPublish(UUID.randomUUID(),
                "orders", List.of(new ReleaseService.ConfigEntry("port", "8081")), List.of("orders-db"))));
        assertEquals(testConfig.id(), releases.list(1, "test").stream()
                .filter(row -> row.id().equals(placed.id())).findFirst().orElseThrow().configVersionId());
        assertEquals(nextConfig.id(), releases.listConfigs(1, "test", "orders").versions().getFirst().id());

        var upgraded = commit(() -> releases.deploy(1, "test", deploy(second, 11, nextConfig.id())));
        commit(() -> releases.claim(11, null, null, null));
        report(11, upgraded, "healthy");
        var rolled = commit(() -> releases.rollback(1, "test", upgraded.id(), new ReleaseService.Retry(UUID.randomUUID())));
        assertEquals(testConfig.id(), rolled.configVersionId());
        commit(() -> releases.claim(11, null, null, null));
        report(11, rolled, "healthy");

        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", first.id());
        allowProd(first, 12, null, prodConfig.id(), null);
        var production = commit(() -> releases.deploy(1, "prod", deploy(first, 12, prodConfig.id())));
        assertEquals(first.id(), production.artifactId());
        assertEquals(prodConfig.id(), production.configVersionId());
        assertNotEquals(placed.configVersionId(), production.configVersionId());
    }

    @Test void consumerDeliveryStaysOnItsOwnSwitchAndStaticPackagesDoNotQueue() throws Exception {
        var site = upload("site");
        var blocked = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test",
                new ReleaseService.Deploy(UUID.randomUUID(), UUID.fromString(site.id()), 11L, "orders", null, null,
                        "consumer"))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, blocked.getErrorCode());
        assertEquals(new ReleaseService.DeliveryGate("orders", "consumer", "static-tar", "consumer_requires_jar"),
                blocked.getData());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_releases", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM release_targets", Integer.class));

        var first = upload("java-jar", "jar-v1");
        var http = commit(() -> releases.deploy(1, "test", request(first, 11)));
        assertEquals("http", http.delivery());
        assertEquals("applying", commit(() -> releases.claim(11, null, null, null)).status());
        report(11, http, "healthy");

        var second = upload("java-jar", "jar-v2");
        var requestId = UUID.randomUUID();
        var consumerRequest = new ReleaseService.Deploy(requestId, UUID.fromString(second.id()), 11L, "orders", null,
                null, "consumer");
        var consumer = commit(() -> releases.deploy(1, "test", consumerRequest));
        assertEquals("consumer", consumer.delivery());
        assertNull(commit(() -> releases.claim(11, null, null, null)));
        assertEquals("consumer", commit(() -> releases.claim(11, null, null, null, "consumer")).delivery());
        report(11, consumer, "healthy");
        assertEquals(consumer.id(), commit(() -> releases.deploy(1, "test", consumerRequest)).id());
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test",
                new ReleaseService.Deploy(requestId, UUID.fromString(second.id()), 11L, "orders", null, null, "http"))));

        var rolled = commit(() -> releases.rollback(1, "test", consumer.id(), new ReleaseService.Retry(UUID.randomUUID())));
        assertEquals("consumer", rolled.delivery());
        assertEquals("rollback", rolled.action());
        assertEquals(first.id(), rolled.artifactId());
        assertEquals(3, rolled.generation());
    }

    @Test void productionPromotionStaysOnTheTestedLink() throws Exception {
        var jar = upload("java-jar", "jar-v1");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", jar.id());
        var consumer = commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(jar.id()), 11L, "orders", null, null, "consumer")));
        commit(() -> releases.claim(11, null, null, null, "consumer"));
        report(11, consumer, "healthy");

        var blocked = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "prod",
                request(jar, 12))));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, blocked.getErrorCode());
        assertEquals(new ReleaseService.PromotionGate("orders", "http", "test_link_missing"), blocked.getData());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE environment='prod'", Integer.class));

        allowProd(jar, 12, null, null, "consumer");
        var promoted = commit(() -> releases.deploy(1, "prod", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(jar.id()), 12L, "orders", null, null, "consumer")));
        assertEquals("consumer", promoted.delivery());
        assertEquals(jar.id(), promoted.artifactId());
        commit(() -> releases.claim(12, null, null, null, "consumer"));
        report(12, promoted, "healthy");

        var site = upload("java-jar", "jar-site");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", site.id());
        var http = commit(() -> releases.deploy(1, "test", request(site, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, http, "healthy");
        var siteBlocked = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "prod",
                new ReleaseService.Deploy(UUID.randomUUID(), UUID.fromString(site.id()), 12L, "orders", null, null,
                        "consumer"))));
        assertEquals(new ReleaseService.PromotionGate("orders", "consumer", "test_link_missing"), siteBlocked.getData());
        allowProd(site, 12, null, null, null);
        var siteProd = commit(() -> releases.deploy(1, "prod", request(site, 12)));
        assertEquals("http", siteProd.delivery());
        assertEquals(site.id(), siteProd.artifactId());
    }

    @Test void productionAuthorizationBindsTheExactChange() throws Exception {
        var jar = upload("java-jar", "jar-v1");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", jar.id());
        var tested = commit(() -> releases.deploy(1, "test", request(jar, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, tested, "healthy");

        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> releases.authorize(1, "test", new ReleaseService.Authorize(UUID.randomUUID(),
                        UUID.fromString(jar.id()), 12, "orders", null, null, null,
                        LocalDateTime.ofInstant(clock.instant().plus(Duration.ofHours(1)), ZoneOffset.UTC))))
                .getErrorCode());
        var tooLong = assertThrows(BusinessException.class, () -> releases.authorize(1, "prod",
                new ReleaseService.Authorize(UUID.randomUUID(), UUID.fromString(jar.id()), 12, "orders", null, null,
                        null, LocalDateTime.ofInstant(clock.instant().plus(Duration.ofHours(25)), ZoneOffset.UTC))));
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, tooLong.getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM release_authorizations", Integer.class));

        var grant = allowProd(jar, 12, null, null, null);
        assertEquals(grant, commit(() -> releases.authorize(1, "prod", new ReleaseService.Authorize(
                UUID.fromString(jdbc.queryForObject(
                        "SELECT request_id FROM release_authorizations WHERE id=?", String.class, grant.id())),
                UUID.fromString(jar.id()), 12, "orders", null, null, null, grant.expiresAt()))));
        var otherJar = upload("java-jar", "jar-v2");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", otherJar.id());
        var otherTest = commit(() -> releases.deploy(1, "test", request(otherJar, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, otherTest, "healthy");
        var changed = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "prod",
                request(otherJar, 12))));
        assertEquals(new ReleaseService.AuthorizationGate("orders", "http", "authorization_missing"), changed.getData());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE environment='prod'", Integer.class));

        jdbc.update("INSERT INTO servers VALUES(16,0)");
        jdbc.update("INSERT INTO project_nodes VALUES(1,16,'prod')");
        var otherNode = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "prod",
                request(jar, 16))));
        assertEquals(new ReleaseService.AuthorizationGate("orders", "http", "authorization_missing"),
                otherNode.getData());

        var request = request(jar, 12);
        var prod = commit(() -> releases.deploy(1, "prod", request));
        commit(() -> releases.claim(12, null, null, null));
        report(12, prod, "healthy");
        var later = sweptAfter(Duration.ofHours(2), new AppProperties());
        assertEquals(prod.id(), commit(() -> later.deploy(1, "prod", request)).id());
        var next = upload("java-jar", "jar-v3");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", next.id());
        var nextTest = commit(() -> releases.deploy(1, "test", request(next, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, nextTest, "healthy");
        var expiredGrant = allowProd(next, 12, null, null, null);
        var expired = assertThrows(BusinessException.class, () -> commit(() -> later.deploy(1, "prod",
                request(next, 12))));
        assertEquals(new ReleaseService.AuthorizationGate("orders", "http", "authorization_expired"), expired.getData());
        assertEquals(expiredGrant.id(), jdbc.queryForObject(
                "SELECT id FROM release_authorizations WHERE artifact_id=?", String.class, next.id()));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE environment='prod'", Integer.class));

        var second = upload("java-jar", "jar-v4");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", second.id());
        var secondTest = commit(() -> releases.deploy(1, "test", request(second, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, secondTest, "healthy");
        allowProd(second, 12, null, null, null);
        var upgraded = commit(() -> releases.deploy(1, "prod", request(second, 12)));
        commit(() -> releases.claim(12, null, null, null));
        report(12, upgraded, "healthy");
        var rolled = commit(() -> later.rollback(1, "prod", upgraded.id(), new ReleaseService.Retry(UUID.randomUUID())));
        assertEquals("rollback", rolled.action());
        assertEquals(prod.artifactId(), rolled.artifactId());
    }

    @Test void freshDependencyCheckIsRequiredBeforeTheNextGeneration() throws Exception {
        var firstJar = upload("java-jar", "dep-v1");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", firstJar.id());
        var first = commit(() -> releases.deploy(1, "test", request(firstJar, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, first, "healthy");
        depend("test", "billing");
        var otherService = upload("java-jar", "dep-v2");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", otherService.id());
        var second = commit(() -> releases.deploy(1, "test", request(otherService, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, second, "healthy");

        long edge = depend("test", "orders");
        var missing = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test",
                request(otherService, 11))));
        assertEquals(new ReleaseService.DependencyGate("orders", edge, "dependency_unverified"), missing.getData());
        probe(edge, 99, "succeeded", true);
        var elsewhere = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test",
                request(otherService, 11))));
        assertEquals(new ReleaseService.DependencyGate("orders", edge, "dependency_unverified"), elsewhere.getData());
        probe(edge, 11, "failed", false);
        var down = assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test",
                request(otherService, 11))));
        assertEquals(new ReleaseService.DependencyGate("orders", edge, "dependency_unreachable"), down.getData());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM project_releases", Integer.class));

        probe(edge, 11, "succeeded", true);
        var again = request(otherService, 11);
        var third = commit(() -> releases.deploy(1, "test", again));
        probe(edge, 11, "failed", false);
        assertEquals(third.id(), commit(() -> releases.deploy(1, "test", again)).id());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM project_releases", Integer.class));
        commit(() -> releases.claim(11, null, null, null));
        report(11, third, "healthy");

        var later = sweptAfter(Duration.ofHours(25), new AppProperties());
        var fourth = upload("java-jar", "dep-v3");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", fourth.id());
        var stale = assertThrows(BusinessException.class, () -> commit(() -> later.deploy(1, "test",
                request(fourth, 11))));
        assertEquals(new ReleaseService.DependencyGate("orders", edge, "dependency_unreachable"), stale.getData());
        probe(edge, 11, "succeeded", true);
        var expired = assertThrows(BusinessException.class, () -> commit(() -> later.deploy(1, "test",
                request(fourth, 11))));
        assertEquals(new ReleaseService.DependencyGate("orders", edge, "dependency_unverified"), expired.getData());
        var rolled = commit(() -> later.rollback(1, "test", third.id(), new ReleaseService.Retry(UUID.randomUUID())));
        assertEquals("rollback", rolled.action());
        assertEquals(second.artifactId(), rolled.artifactId());
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM project_releases", Integer.class));
    }

    @Test void httpAndConsumerEachKeepTheNewestHealthyRelease() throws Exception {
        var site = upload("java-jar", "site-jar");
        var http = commit(() -> releases.deploy(1, "test", request(site, 11)));
        commit(() -> releases.claim(11, null, null, null));
        report(11, http, "healthy");

        var worker = upload("java-jar", "worker-jar");
        var consumer = commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(worker.id()), 11L, "orders", null, null, "consumer")));
        commit(() -> releases.claim(11, null, null, null, "consumer"));
        var switching = version(11);
        assertEquals(http.id(), switching.activeReleaseId());
        assertEquals(site.sha256(), switching.activeSha256());
        assertNull(switching.consumerReleaseId());
        assertNull(switching.inflightReleaseId());
        assertNull(switching.inflightDelivery());
        assertEquals(consumer.id(), switching.consumerInflightReleaseId());
        assertEquals("applying", switching.consumerInflightStatus());
        report(11, consumer, "healthy");

        var serving = version(11);
        assertEquals(http.id(), serving.activeReleaseId());
        assertEquals(1L, serving.activeGeneration());
        assertEquals("deploy", serving.activeAction());
        assertEquals(consumer.id(), serving.consumerReleaseId());
        assertEquals(2L, serving.consumerGeneration());
        assertEquals(worker.id(), serving.consumerArtifactId());
        assertEquals(worker.sha256(), serving.consumerSha256());
        assertEquals("deploy", serving.consumerAction());
        assertNull(serving.inflightReleaseId());
        assertNull(serving.inflightDelivery());
        assertNull(serving.consumerInflightReleaseId());
        assertEquals(List.of(11L), releases.nodeVersions(1, "test", "orders").nodes().stream()
                .map(ReleaseService.NodeVersion::serverId).toList());

        var broken = upload("java-jar", "worker-bad");
        var failed = commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(broken.id()), 11L, "orders", null, null, "consumer")));
        commit(() -> releases.claim(11, null, null, null, "consumer"));
        report(11, failed, "failed");
        var kept = version(11);
        assertEquals(http.id(), kept.activeReleaseId());
        assertEquals(consumer.id(), kept.consumerReleaseId());
        assertNull(kept.inflightReleaseId());
        assertNull(kept.consumerInflightReleaseId());
    }

    @Test void otherLinkQueuesWhileThisLinkIsStillOpen() throws Exception {
        var site = upload("java-jar", "site-jar");
        var http = commit(() -> releases.deploy(1, "test", request(site, 11)));
        var worker = upload("java-jar", "worker-jar");
        var consumer = commit(() -> releases.deploy(1, "test", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(worker.id()), 11L, "orders", null, null, "consumer")));
        assertEquals(2, consumer.generation());
        var extra = upload("java-jar", "site-again");
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test", request(extra, 11))));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM project_releases", Integer.class));

        var open = version(11);
        assertEquals(http.id(), open.inflightReleaseId());
        assertEquals("queued", open.inflightStatus());
        assertEquals("http", open.inflightDelivery());
        assertEquals(consumer.id(), open.consumerInflightReleaseId());
        assertEquals("queued", open.consumerInflightStatus());
        assertNull(open.activeReleaseId());
        assertNull(open.consumerReleaseId());

        assertEquals(http.id(), commit(() -> releases.claim(11, null, null, null)).id());
        assertEquals(consumer.id(), commit(() -> releases.claim(11, null, null, null, "consumer")).id());
        assertThrows(BusinessException.class, () -> commit(() -> releases.deploy(1, "test",
                new ReleaseService.Deploy(UUID.randomUUID(), UUID.fromString(worker.id()), 11L, "orders", null, null,
                        "consumer"))));
        report(11, http, "healthy");
        var next = commit(() -> releases.deploy(1, "test", request(extra, 11)));
        assertEquals(3, next.generation());
        assertEquals("http", next.delivery());
        var both = version(11);
        assertEquals(http.id(), both.activeReleaseId());
        assertEquals(next.id(), both.inflightReleaseId());
        assertEquals(consumer.id(), both.consumerInflightReleaseId());
        assertEquals("applying", both.consumerInflightStatus());
    }

    @Test void configListStopsAtThirtyTwo() {
        for (int i = 0; i < 33; i++) {
            commit(() -> releases.publishConfig(1, "test", new ReleaseService.ConfigPublish(UUID.randomUUID(), "billing",
                    List.of(new ReleaseService.ConfigEntry("port", "8080")), List.of())));
        }
        var page = releases.listConfigs(1, "test", "billing");
        assertTrue(page.truncated());
        assertEquals(32, page.versions().size());
        assertEquals(33L, page.versions().getFirst().version());
        assertEquals(2L, page.versions().get(31).version());
    }

    private ReleaseService.Deploy deploy(ArtifactService.Artifact artifact, long server, String configVersionId) {
        return new ReleaseService.Deploy(UUID.randomUUID(), UUID.fromString(artifact.id()), server, "orders", null,
                UUID.fromString(configVersionId));
    }

    @Test void nodeVersionListStopsAtThirtyTwo() {
        for (int id = 20; id <= 51; id++) {
            jdbc.update("INSERT INTO servers VALUES(?,0)", id);
            jdbc.update("INSERT INTO project_nodes VALUES(1,?,'test')", id);
        }
        var page = releases.nodeVersions(1, "test", "orders");
        assertTrue(page.truncated());
        assertEquals(32, page.nodes().size());
        assertEquals(11L, page.nodes().getFirst().serverId());
        assertEquals(50L, page.nodes().get(31).serverId());
    }

    private ReleaseService.NodeVersion version(long server) {
        return releases.nodeVersions(1, "test", "orders").nodes().stream()
                .filter(node -> node.serverId() == server).findFirst().orElseThrow();
    }

    private void putArch(long server, String arch) {
        jdbc.update("DELETE FROM node_job_capabilities WHERE server_id=?", server);
        jdbc.update("INSERT INTO node_job_capabilities(server_id,details_json) VALUES (?, ? FORMAT JSON)",
                server, "{\"os\":\"linux\",\"arch\":\"" + arch + "\",\"cpus\":2}");
    }
}
