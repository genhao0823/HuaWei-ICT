package cloide.server.module.acceptance;

import static cloide.server.module.acceptance.AcceptanceFixture.A;
import static cloide.server.module.acceptance.AcceptanceFixture.ADMIN;
import static cloide.server.module.acceptance.AcceptanceFixture.B;
import static cloide.server.module.acceptance.AcceptanceFixture.B_USER;
import static cloide.server.module.acceptance.AcceptanceFixture.DEVELOPER;
import static cloide.server.module.acceptance.AcceptanceFixture.MERGE_SHA;
import static cloide.server.module.acceptance.AcceptanceFixture.OWNER;
import static cloide.server.module.acceptance.AcceptanceFixture.VIEWER;
import static cloide.server.module.acceptance.AcceptanceFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.gateway.ModelUsageLedger;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** A5 企业签收账本：证据由库内事实汇总，申报值单列，签收时冻结且职责分离。 */
class AcceptanceServiceTests {
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private AcceptanceFixture fx;
    private AcceptanceService service;

    @BeforeEach
    void open() {
        fx = new AcceptanceFixture();
        service = new AcceptanceService(fx.jdbc, new ProjectAccess(fx.jdbc), new ObjectMapper(), clock,
                new ModelUsageLedger(fx.jdbc));
    }

    @AfterEach
    void close() {
        fx.shutdown();
    }

    private AcceptanceController.Create request(UUID requestId, String mergeRunId, String title) {
        return new AcceptanceController.Create(requestId, UUID.fromString(mergeRunId), title, "已发货订单拒绝取消",
                "enterprise-model-1", 1200L, 800L, new BigDecimal("1.50"), "CNY", "企业计价单 2026-12",
                "审批 1 次，无手工改码");
    }

    @Test
    void developerRecordsAndAnotherOwnerSignsOffWithFrozenEvidence() {
        fx.completeChain("template");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "订单取消"));
        assertEquals("open", created.status());
        assertFalse(created.evidenceFrozen());
        var evidence = created.evidence();
        assertEquals("template", evidence.entryMode());
        assertEquals("acme/order-template", evidence.repository().templateFullName());
        assertEquals(9L, evidence.pull().number());
        assertEquals(fx.taskId, evidence.codingTask().taskId());
        assertEquals(1, evidence.codingTask().approvals().size());
        assertEquals(OWNER, evidence.codingTask().approvals().getFirst().actorId());
        assertEquals(MERGE_SHA, evidence.mergeRun().mergeSha());
        assertEquals(0, evidence.job().exitCode());
        assertEquals(AcceptanceService.reportSha256(0, "report", List.of()), evidence.job().reportSha256());
        assertEquals(fx.artifactId, evidence.artifacts().getFirst().artifactId());
        assertEquals(java.util.Set.of("test", "prod"),
                evidence.releases().stream().map(r -> r.environment()).collect(java.util.stream.Collectors.toSet()));
        assertEquals(List.of(), evidence.gaps());
        assertEquals("enterprise-model-1", created.declared().model());
        assertEquals(0, new BigDecimal("1.5").compareTo(created.declared().cost()));

        login(OWNER);
        var signed = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", "业务验收通过"));
        assertEquals("accepted", signed.status());
        assertTrue(signed.evidenceFrozen());
        assertEquals(OWNER, signed.signedBy());
        assertEquals("2026-12-01T10:00", signed.signedAt());
        String stored = fx.jdbc.queryForObject(
                "SELECT evidence_json FROM project_acceptance_records WHERE id=?", String.class, created.id());
        assertEquals(AcceptanceService.sha256(stored), signed.evidenceSha256());

        // 冻结后上游数据变化（例如生产被回滚、作业被改写）不影响已签收证据。
        fx.jdbc.update("UPDATE project_releases SET status='failed' WHERE id=?", fx.prodReleaseId);
        fx.jdbc.update("UPDATE project_runs SET status='failed', exit_code=1 WHERE job_id=?", fx.jobId);
        login(DEVELOPER);
        var reread = service.read(A, created.id());
        assertEquals(signed.evidenceSha256(), reread.evidenceSha256());
        assertEquals("succeeded", reread.evidence().job().status());
        assertEquals(List.of(), reread.evidence().gaps());
    }

    @Test
    void replayReturnsTheSameRecordAndChangedParametersConflict() {
        fx.completeChain("import");
        login(DEVELOPER);
        UUID key = UUID.randomUUID();
        var first = service.create(A, request(key, fx.mergeRunId, "订单取消"));
        var replay = service.create(A, new AcceptanceController.Create(key, UUID.fromString(fx.mergeRunId),
                " 订单取消 ", "已发货订单拒绝取消", "enterprise-model-1", 1200L, 800L, new BigDecimal("1.5000"),
                "CNY", "企业计价单 2026-12", "审批 1 次，无手工改码"));
        assertEquals(first.id(), replay.id());
        assertCode(ErrorCode.RESOURCE_CONFLICT, () -> service.create(A, request(key, fx.mergeRunId, "订单取消 v2")));
        login(OWNER);
        assertCode(ErrorCode.RESOURCE_CONFLICT,
                () -> service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "重复登记")));
        assertCode(ErrorCode.RESOURCE_NOT_FOUND,
                () -> service.create(A, request(UUID.randomUUID(), UUID.randomUUID().toString(), "不存在的合并运行")));
        assertEquals(1, fx.count("project_acceptance_records"));
        assertEquals("import", service.read(A, first.id()).evidence().entryMode());
    }

    @Test
    void mergeRunOfAnotherProjectIsNotFound() {
        fx.completeChain("template");
        fx.jdbc.update("INSERT INTO project_members VALUES (51,2,'developer')");
        login(DEVELOPER);
        assertCode(ErrorCode.RESOURCE_NOT_FOUND,
                () -> service.create(B, request(UUID.randomUUID(), fx.mergeRunId, "跨项目登记")));
        assertEquals(0, fx.count("project_acceptance_records"));
    }

    @Test
    void recorderCannotSignOwnRecordButAdminCan() {
        fx.completeChain("template");
        login(OWNER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "负责人自己登记"));
        assertCode(ErrorCode.ACCEPTANCE_SELF_SIGN_OFF,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)));
        login(ADMIN);
        assertEquals("accepted",
                service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)).status());
    }

    @Test
    void blockingGapsPreventAcceptanceButRejectionFreezesThem() {
        fx.completeChain("template");
        fx.jdbc.update("UPDATE project_runs SET status='failed', exit_code=1 WHERE job_id=?", fx.jobId);
        fx.jdbc.update("DELETE FROM project_releases");
        fx.jdbc.update("DELETE FROM project_artifacts");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "失败测试"));
        assertEquals(List.of("job_not_succeeded", "artifact_missing", "test_release_missing", "prod_release_missing"),
                created.evidence().gaps());
        login(OWNER);
        assertCode(ErrorCode.ACCEPTANCE_EVIDENCE_INCOMPLETE,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)));
        var rejected = service.signOff(A, created.id(), new AcceptanceController.SignOff("rejected", "测试未通过"));
        assertEquals("rejected", rejected.status());
        assertEquals(1, rejected.evidence().job().exitCode());
        assertTrue(rejected.evidence().gaps().contains("job_not_succeeded"));
    }

    @Test
    void signedRecordIsImmutableExceptForTheSameReplay() {
        fx.completeChain("template");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "订单取消"));
        login(OWNER);
        var signed = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", "通过"));
        var replay = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", "再次提交"));
        assertEquals(signed.evidenceSha256(), replay.evidenceSha256());
        assertEquals("通过", replay.signComment());
        assertCode(ErrorCode.RESOURCE_CONFLICT,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("rejected", null)));
        login(ADMIN);
        assertCode(ErrorCode.RESOURCE_CONFLICT,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)));
    }

    @Test
    void unconfirmedMergeMismatchedArtifactAndMissingTaskAreReported() {
        fx.completeChain(null);
        fx.jdbc.update("UPDATE project_merge_runs SET merge_sha=NULL, status='awaiting_confirmation' WHERE id=?",
                fx.mergeRunId);
        fx.jdbc.update("DELETE FROM project_github_pulls");
        login(DEVELOPER);
        var created = service.create(A, new AcceptanceController.Create(UUID.randomUUID(),
                UUID.fromString(fx.mergeRunId), "历史仓库", null, null, null, null, null, null, null, null));
        var evidence = created.evidence();
        assertEquals("unknown", evidence.entryMode());
        assertNull(evidence.pull());
        assertNull(evidence.codingTask());
        assertEquals(List.of("coding_task_missing", "merge_sha_unconfirmed", "declared_model_missing",
                "declared_cost_missing"), evidence.gaps());
        login(OWNER);
        assertCode(ErrorCode.ACCEPTANCE_EVIDENCE_INCOMPLETE,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)));

        fx.jdbc.update("UPDATE project_merge_runs SET merge_sha=?, status='succeeded' WHERE id=?",
                "f".repeat(40), fx.mergeRunId);
        assertTrue(service.read(A, created.id()).evidence().gaps().contains("artifact_commit_mismatch"));
    }

    @Test
    void deniedApprovalIsReportedAsMissingApproval() {
        fx.completeChain("template");
        fx.jdbc.update("UPDATE project_coding_decisions SET allowed=FALSE");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "审批被拒"));
        assertEquals(List.of("approval_missing"), created.evidence().gaps());
    }

    @Test
    void costRequiresCurrency() {
        fx.completeChain("template");
        login(DEVELOPER);
        assertCode(ErrorCode.INVALID_REQUEST_PARAMETER, () -> service.create(A, new AcceptanceController.Create(
                UUID.randomUUID(), UUID.fromString(fx.mergeRunId), "缺币种", null, null, null, null,
                BigDecimal.ONE, null, null, null)));
    }

    @Test
    void measuredGatewayUsageIsCollectedAndCoversMissingDeclarations() {
        fx.completeChain("template");
        fx.insertGatewayCall("enterprise-model-1", 1000, 600, "succeeded", "2", "8", "CNY");
        fx.insertGatewayCall("enterprise-model-1", 200, 200, "budget_exhausted", "2", "8", "CNY");
        fx.insertGatewayCall("enterprise-model-1", 0, 0, "failed", "2", "8", "CNY");
        login(DEVELOPER);
        var created = service.create(A, new AcceptanceController.Create(UUID.randomUUID(),
                UUID.fromString(fx.mergeRunId), "只靠实测", null, null, null, null, null, null, null, null));
        var measured = created.evidence().measuredUsage();
        assertEquals("model_gateway", measured.source());
        assertEquals(List.of("enterprise-model-1"), measured.models());
        assertEquals(1200, measured.inputTokens());
        assertEquals(800, measured.outputTokens());
        assertEquals(3, measured.calls());
        assertEquals(2, measured.billedRounds());
        // 1200×2 + 800×8 = 8800 / 1e6
        assertEquals("priced", measured.cost().status());
        assertEquals(0, new BigDecimal("0.0088").compareTo(measured.cost().amount()));
        assertEquals("CNY", measured.cost().currency());
        // 实测已覆盖模型与费用，不再要求申报。
        assertEquals(List.of(), created.evidence().gaps());

        login(OWNER);
        var signed = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", "按实测签收"));
        // 冻结后新增调用不改变已签收的实测值。
        fx.insertGatewayCall("enterprise-model-1", 5000, 5000, "succeeded", "2", "8", "CNY");
        assertEquals(1200, service.read(A, signed.id()).evidence().measuredUsage().inputTokens());
    }

    @Test
    void declaredValuesThatDisagreeWithTheGatewayAreFlagged() {
        fx.completeChain("template");
        fx.insertGatewayCall("enterprise-model-1", 1200, 800, "succeeded", "500", "1250", "CNY");
        login(DEVELOPER);
        // 1200×500 + 800×1250 = 1,600,000 / 1e6 = 1.6，与申报 1.50 不符。
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "申报偏差"));
        assertEquals(List.of("declared_usage_mismatch"), created.evidence().gaps());
        login(OWNER);
        // 偏差不阻塞签收，由签收人判断。
        assertEquals("accepted",
                service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", "以实测为准")).status());
    }

    @Test
    void matchingDeclarationHasNoMismatch() {
        fx.completeChain("template");
        fx.insertGatewayCall("enterprise-model-1", 1200, 800, "succeeded", "500", "1125", "CNY");
        login(DEVELOPER);
        // 1200×500 + 800×1125 = 1,500,000 / 1e6 = 1.5，与申报 1.50 CNY 一致。
        assertEquals(List.of(), service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "申报一致"))
                .evidence().gaps());
    }

    @Test
    void declaredModelOrTokensThatDisagreeAreFlaggedEvenWhenCostMatches() {
        fx.completeChain("template");
        // 实测费用 1.5 CNY 与申报一致，只有模型不同。
        fx.insertGatewayCall("enterprise-model-2", 1200, 800, "succeeded", "500", "1125", "CNY");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "模型不符"));
        assertEquals(List.of("declared_usage_mismatch"), created.evidence().gaps());

        fx.jdbc.update("UPDATE project_model_calls SET model='enterprise-model-1', input_tokens=1250, output_tokens=700");
        fx.jdbc.update("UPDATE project_model_leases SET model='enterprise-model-1', output_price_per_million=1250");
        // 模型一致；1250×500 + 700×1250 = 1,500,000 → 1.5 CNY 也一致；只有 token 数与申报 1200/800 不同。
        // 未签收的记录读取时重新采集证据。
        var tokens = service.read(A, created.id()).evidence();
        assertEquals(0, new BigDecimal("1.5").compareTo(tokens.measuredUsage().cost().amount()));
        assertEquals(List.of("declared_usage_mismatch"), tokens.gaps());
        assertEquals(1250, tokens.measuredUsage().inputTokens());
    }

    @Test
    void evidenceWithoutCodingTaskStillCarriesAnExplicitNoneUsage() {
        fx.completeChain(null);
        fx.jdbc.update("DELETE FROM project_github_pulls");
        login(DEVELOPER);
        var evidence = service.create(A, new AcceptanceController.Create(UUID.randomUUID(),
                UUID.fromString(fx.mergeRunId), "无任务", null, null, null, null, null, null, null, null)).evidence();
        assertNull(evidence.codingTask());
        assertEquals("none", evidence.measuredUsage().source());
        assertEquals("none", evidence.measuredUsage().cost().status());
    }

    @Test
    void unpricedOrMixedCurrencyUsageIsReportedWithoutAnAmount() {
        fx.completeChain("template");
        fx.insertGatewayCall("enterprise-model-1", 100, 50, "succeeded", null, null, null);
        login(DEVELOPER);
        var created = service.create(A, new AcceptanceController.Create(UUID.randomUUID(),
                UUID.fromString(fx.mergeRunId), "未定价", null, null, null, null, null, null, null, null));
        var measured = created.evidence().measuredUsage();
        assertEquals("unpriced", measured.cost().status());
        assertNull(measured.cost().amount());
        assertEquals(List.of("declared_cost_missing", "measured_cost_unpriced"), created.evidence().gaps());

        fx.jdbc.update("UPDATE project_model_leases SET input_price_per_million=1, output_price_per_million=1,"
                + " price_currency='USD'");
        fx.insertGatewayCall("enterprise-model-1", 100, 50, "succeeded", "1", "1", "CNY");
        var mixed = service.read(A, created.id()).evidence();
        assertEquals("mixed_currency", mixed.measuredUsage().cost().status());
        assertEquals(List.of("declared_cost_missing", "measured_cost_unpriced"), mixed.gaps());
    }

    @Test
    void evidenceFrozenBeforeV62StillReadsWithoutMeasuredUsage() {
        fx.completeChain("template");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "旧冻结证据"));
        assertEquals("none", created.evidence().measuredUsage().source());
        login(OWNER);
        service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null));
        // 模拟 V62 之前冻结的证据：JSON 里没有 measuredUsage 字段。
        String stored = fx.jdbc.queryForObject("SELECT evidence_json FROM project_acceptance_records WHERE id=?",
                String.class, created.id());
        String legacy = stored.replaceAll(",\\\"measuredUsage\\\":\\{.*?\\}\\}", "");
        assertFalse(legacy.contains("measuredUsage"));
        fx.jdbc.update("UPDATE project_acceptance_records SET evidence_json=? WHERE id=?", legacy, created.id());
        var reread = service.read(A, created.id());
        assertNull(reread.evidence().measuredUsage());
        assertEquals(MERGE_SHA, reread.evidence().mergeRun().mergeSha());
    }

    @Test
    void consumerHealthyDoesNotCloseTheSiteGap() {
        fx.completeChain("template");
        fx.jdbc.update("UPDATE project_releases SET delivery='consumer' WHERE id=?", fx.testReleaseId);
        login(DEVELOPER);
        var evidence = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "只发布了消费者")).evidence();
        assertEquals("consumer", deliveryOf(evidence, "test"));
        assertEquals("http", deliveryOf(evidence, "prod"));
        assertEquals(List.of("test_release_missing"), evidence.gaps());
    }

    @Test
    void failedConsumerStaysBesideTheHealthySite() {
        fx.completeChain("template");
        fx.jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,status,
                   evidence,requested_by,created_at,delivery)
                VALUES (?,?,50,'test','orders',13,2,'deploy',?,'failed','signed',1,CURRENT_TIMESTAMP(6),'consumer')
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), fx.artifactId);
        login(DEVELOPER);
        var evidence = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "消费者没有起来")).evidence();
        assertEquals("http", deliveryOf(evidence, "test"));
        assertEquals(List.of("test_consumer_release_missing"), evidence.gaps());
    }

    @Test
    void signOffFreezesTheReportDigest() {
        fx.completeChain("template");
        fx.jdbc.update("INSERT INTO project_run_logs (job_id, seq, log_text) VALUES (?,?,?)", fx.jobId, 2, "second");
        fx.jdbc.update("INSERT INTO project_run_logs (job_id, seq, log_text) VALUES (?,?,?)", fx.jobId, 1, "first");
        fx.jdbc.update("INSERT INTO project_run_logs (job_id, seq, log_text) VALUES (?,?,?)",
                UUID.randomUUID().toString(), 1, "other-job");
        var expected = AcceptanceService.reportSha256(0, "report", List.of(
                new AcceptanceService.ReportSegment(1, "first"),
                new AcceptanceService.ReportSegment(2, "second")));
        assertNotEquals(expected, AcceptanceService.reportSha256(0, "abc", List.of()));
        assertNotEquals(AcceptanceService.reportSha256(0, "abc", List.of()),
                AcceptanceService.reportSha256(0, "ab", List.of(new AcceptanceService.ReportSegment(1, "c"))));
        assertNotEquals(AcceptanceService.reportSha256(null, null, List.of()),
                AcceptanceService.reportSha256(null, "", List.of()));
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "报告摘要"));
        assertEquals(expected, created.evidence().job().reportSha256());
        login(OWNER);
        var signed = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null));
        String stored = fx.jdbc.queryForObject(
                "SELECT evidence_json FROM project_acceptance_records WHERE id=?", String.class, created.id());
        assertTrue(stored.contains(expected));
        assertFalse(stored.contains("first"));
        assertFalse(stored.contains("other-job"));
        fx.jdbc.update("UPDATE project_runs SET output='rewritten' WHERE job_id=?", fx.jobId);
        fx.jdbc.update("UPDATE project_run_logs SET log_text='changed' WHERE job_id=? AND seq=1", fx.jobId);
        var reread = service.read(A, created.id());
        assertEquals(expected, reread.evidence().job().reportSha256());
        assertEquals(signed.evidenceSha256(), reread.evidenceSha256());
        String legacy = stored.replace(",\"reportSha256\":\"" + expected + "\"", "");
        assertFalse(legacy.contains("reportSha256"));
        fx.jdbc.update("UPDATE project_acceptance_records SET evidence_json=? WHERE id=?", legacy, created.id());
        assertNull(service.read(A, created.id()).evidence().job().reportSha256());
        assertEquals(signed.evidenceSha256(), service.read(A, created.id()).evidenceSha256());
    }

    @Test
    void evidenceFrozenBeforeDeliveryStillReads() {
        fx.completeChain("template");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "旧冻结证据没有投递方式"));
        assertEquals("http", deliveryOf(created.evidence(), "test"));
        login(OWNER);
        var signed = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null));
        String stored = fx.jdbc.queryForObject(
                "SELECT evidence_json FROM project_acceptance_records WHERE id=?", String.class, created.id());
        String legacy = stored.replace(",\"delivery\":\"http\"", "");
        assertFalse(legacy.contains("delivery"));
        fx.jdbc.update("UPDATE project_acceptance_records SET evidence_json=? WHERE id=?", legacy, created.id());
        var reread = service.read(A, created.id());
        assertNull(reread.evidence().releases().getFirst().delivery());
        assertEquals(signed.evidenceSha256(), reread.evidenceSha256());
        assertEquals(List.of(), reread.evidence().gaps());
    }

    private static String deliveryOf(AcceptanceService.Evidence evidence, String environment) {
        return evidence.releases().stream().filter(release -> environment.equals(release.environment()))
                .map(AcceptanceService.ReleaseEvidence::delivery).findFirst().orElseThrow();
    }

    @Test
    void listPagesNewestFirstWithAStableCursor() {
        // 5 条记录，其中 3 条同一时刻：同刻按 id 倒序，翻页不重不漏。
        String[] ids = {"00000000-0000-4000-8000-000000000001", "00000000-0000-4000-8000-000000000002",
                "00000000-0000-4000-8000-000000000003", "00000000-0000-4000-8000-000000000004",
                "00000000-0000-4000-8000-000000000005"};
        String[] at = {"2026-12-01 09:00:00.000001", "2026-12-01 09:00:00.5", "2026-12-01 09:00:00.5",
                "2026-12-01 09:00:00.5", "2026-12-01 08:00:00"};
        for (int i = 0; i < ids.length; i++) {
            fx.jdbc.update("""
                    INSERT INTO project_acceptance_records(id,project_id,request_id,request_sha,created_by,merge_run_id,
                      requirement_title,status,created_at)
                    VALUES (?,50,?,?,2,?,?,'open',?)
                    """, ids[i], UUID.randomUUID().toString(), "a".repeat(64), UUID.randomUUID().toString(),
                    "需求" + i, java.sql.Timestamp.valueOf(at[i]));
        }
        login(VIEWER);
        var first = service.list(A, 2, null);
        assertEquals(List.of(ids[3], ids[2]), first.items().stream().map(AcceptanceService.Summary::id).toList());
        assertNotNull(first.nextCursor());
        // 翻页期间新登记的记录不影响后续页。
        fx.jdbc.update("""
                INSERT INTO project_acceptance_records(id,project_id,request_id,request_sha,created_by,merge_run_id,
                  requirement_title,status,created_at)
                VALUES ('00000000-0000-4000-8000-000000000009',50,?,?,2,?,'新需求','open',TIMESTAMP '2026-12-02 00:00:00')
                """, UUID.randomUUID().toString(), "a".repeat(64), UUID.randomUUID().toString());
        var second = service.list(A, 2, first.nextCursor());
        assertEquals(List.of(ids[1], ids[0]), second.items().stream().map(AcceptanceService.Summary::id).toList());
        var last = service.list(A, 2, second.nextCursor());
        assertEquals(List.of(ids[4]), last.items().stream().map(AcceptanceService.Summary::id).toList());
        assertNull(last.nextCursor());
        // 换页大小续翻：剩余恰好等于 limit 时 nextCursor 为 null（limit+1 探测）。
        var exact = service.list(A, 3, first.nextCursor());
        assertEquals(List.of(ids[1], ids[0], ids[4]), exact.items().stream().map(AcceptanceService.Summary::id).toList());
        assertNull(exact.nextCursor());
        // 不传 limit 取默认页大小（20），6 条一页取完。
        assertEquals(6, service.list(A, null, null).items().size());
        assertNull(service.list(A, null, null).nextCursor());
        assertCode(ErrorCode.INVALID_REQUEST_PARAMETER, () -> service.list(A, 0, null));
        assertCode(ErrorCode.INVALID_REQUEST_PARAMETER, () -> service.list(A, AcceptanceService.MAX_PAGE + 1, null));
        assertCode(ErrorCode.INVALID_REQUEST_PARAMETER, () -> service.list(A, 2, "tampered"));
        // 非成员看不到该项目（按不存在处理，不泄露项目存在）。
        login(B_USER);
        assertCode(ErrorCode.RESOURCE_NOT_FOUND, () -> service.list(A, 2, null));
        // 先鉴权后解码：合法或篡改的游标都不能让非成员拿到 400，以免借错误码差异探测项目是否存在。
        assertCode(ErrorCode.RESOURCE_NOT_FOUND, () -> service.list(A, 2, first.nextCursor()));
        assertCode(ErrorCode.RESOURCE_NOT_FOUND, () -> service.list(A, 2, "tampered"));
    }

    private static void assertCode(ErrorCode code, Executable call) {
        assertEquals(code, assertThrows(BusinessException.class, call).getErrorCode());
    }
}
