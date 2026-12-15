package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import cloide.server.common.GlobalExceptionHandler;
import cloide.server.config.AppProperties;
import cloide.server.module.job.ProjectRun;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.LongStream;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * H2（MySQL 模式）由 Flyway 执行发布相关真实迁移脚本，经 MockMvc 与服务层验证多节点滚动发布批次的创建、
 * 在途等待、逐台推进、自动止损、生产授权门禁回滚、活动批次互斥、取消、幂等与权限。
 */
class ReleaseBatchTests {
    private static final long PROJECT = 1L;
    private static final long ADMIN = 5L;
    private static final long OWNER = 6L;
    private static final long DEVELOPER = 7L;
    private static final long VIEWER = 8L;
    private static final long OUTSIDER = 9L;
    private static final long PENDING = 10L;
    private static final String BASE = "/api/projects/{projectId}/environments/{environment}/release-batches";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-16T10:00:00Z"), ZoneOffset.UTC);

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final String runId = UUID.randomUUID().toString();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AppProperties properties;
    private ArtifactService artifacts;
    private ReleaseService releases;
    private ReleaseBatchService batches;
    private MockMvc mvc;
    @TempDir Path storage;
    @TempDir Path migrationDir;

    @BeforeEach
    void open() throws IOException {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        migrate(db);
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT);
                CREATE TABLE projects(id BIGINT PRIMARY KEY);
                CREATE TABLE project_members(project_id BIGINT, user_id BIGINT, member_role VARCHAR(20),
                  PRIMARY KEY(project_id, user_id));
                CREATE TABLE project_nodes(server_id BIGINT PRIMARY KEY, project_id BIGINT, environment VARCHAR(20));
                """);
        jdbc.update("""
                INSERT INTO users VALUES (5,'admin','approved'),(6,'user','approved'),(7,'user','approved'),
                  (8,'user','approved'),(9,'user','approved'),(10,'user','pending')
                """);
        jdbc.update("INSERT INTO projects VALUES (1),(2)");
        jdbc.update("""
                INSERT INTO project_members VALUES (1,6,'owner'),(1,7,'developer'),(1,8,'viewer'),(1,10,'owner')
                """);
        jdbc.update("INSERT INTO servers VALUES (11,0),(12,0),(13,0),(21,0),(22,0),(99,1)");
        jdbc.update("""
                INSERT INTO project_nodes VALUES (11,1,'test'),(12,1,'test'),(13,1,'test'),
                  (21,1,'prod'),(22,1,'prod')
                """);
        var access = new ProjectAccess(jdbc);
        var runs = mock(ProjectRunService.class);
        when(runs.read(PROJECT, runId)).thenReturn(new ProjectRun(runId, PROJECT, 11L, ADMIN, "orders",
                "1".repeat(40), null, "succeeded", 0, "", null, null, 1, "", null, null));
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        properties = new AppProperties();
        artifacts = new ArtifactService(jdbc, access, runs, new ArtifactFiles(storage.toString(), 1024 * 1024),
                CLOCK);
        releases = new ReleaseService(jdbc, access, artifacts, CLOCK, properties);
        batches = new ReleaseBatchService(jdbc, access, artifacts, releases, CLOCK, properties);
        mvc = MockMvcBuilders.standaloneSetup(new ReleaseBatchController(batches))
                .setControllerAdvice(new GlobalExceptionHandler(60L))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .build();
        login(OWNER);
    }

    @AfterEach
    void close() {
        SecurityContextHolder.clearContext();
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    private void migrate(JdbcDataSource db) throws IOException {
        for (String name : List.of(
                "V42__project_artifacts_and_releases.sql",
                "V44__project_github_repositories.sql",
                "V48__node_job_capabilities.sql",
                "V50__artifact_build_origin.sql",
                "V58__merge_build_runs.sql",
                "V68__artifact_source_architecture.sql",
                "V69__release_holds.sql",
                "V70__release_migration_phase.sql",
                "V71__service_config_versions.sql",
                "V78__project_service_dependencies.sql",
                "V79__project_connection_checks.sql",
                "V84__release_delivery.sql",
                "V85__artifact_source_toolchains.sql",
                "V86__release_authorizations.sql",
                "V87__server_drains.sql",
                "V97__connection_check_dns_hostname.sql",
                "V103__artifact_digest_locks.sql",
                "V112__project_release_batches.sql")) {
            try (var in = new ClassPathResource("db/migration/" + name).getInputStream()) {
                Files.copy(in, migrationDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        String location = "filesystem:" + migrationDir.toAbsolutePath().toString().replace('\\', '/');
        Flyway.configure().dataSource(db).locations(location).load().migrate();
    }

    private void login(long userId) {
        String role = userId == ADMIN ? "admin" : "user";
        String review = userId == PENDING ? "pending" : "approved";
        var principal = new AuthenticatedUser(userId, "user-" + userId, role, review, null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }

    private <T> T commit(Supplier<T> work) {
        return tx.execute(ignored -> work.get());
    }

    private ArtifactService.Artifact upload(String kind, String text) throws Exception {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        return artifacts.upload(PROJECT, runId, kind, digest, new ByteArrayInputStream(data));
    }

    private ReleaseBatchService.Create body(UUID requestId, ArtifactService.Artifact artifact, String service,
            List<Long> serverIds, String migration, String delivery) {
        return new ReleaseBatchService.Create(requestId, UUID.fromString(artifact.id()), service, serverIds,
                migration, null, delivery);
    }

    private MvcResult postJson(String path, Object value, Object... vars) throws Exception {
        return tx.execute(status -> {
            try {
                MvcResult result = mvc.perform(post(path, vars).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(value))).andReturn();
                if (result.getResponse().getStatus() >= 400) status.setRollbackOnly();
                return result;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private MvcResult postAction(String path, Object... vars) throws Exception {
        return tx.execute(status -> {
            try {
                MvcResult result = mvc.perform(post(path, vars)).andReturn();
                if (result.getResponse().getStatus() >= 400) status.setRollbackOnly();
                return result;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private MvcResult getJson(String path, Object... vars) throws Exception {
        return tx.execute(status -> {
            try {
                return mvc.perform(get(path, vars)).andReturn();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private MvcResult create(Object body, String env) throws Exception {
        return postJson(BASE, body, PROJECT, env);
    }

    private MvcResult advance(String batchId, String env) throws Exception {
        return postAction(BASE + "/{batchId}/advance", PROJECT, env, UUID.fromString(batchId));
    }

    private MvcResult advance(String batchId) throws Exception {
        return advance(batchId, "test");
    }

    private MvcResult cancel(String batchId, String env) throws Exception {
        return postAction(BASE + "/{batchId}/cancel", PROJECT, env, UUID.fromString(batchId));
    }

    private MvcResult cancel(String batchId) throws Exception {
        return cancel(batchId, "test");
    }

    private MvcResult getList(String service, String status) throws Exception {
        return tx.execute(ignored -> {
            try {
                var request = get(BASE, PROJECT, "test");
                if (service != null) request.param("service", service);
                if (status != null) request.param("status", status);
                return mvc.perform(request).andReturn();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private JsonNode response(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static List<String> statuses(JsonNode targets) {
        var values = new ArrayList<String>();
        for (JsonNode target : targets) values.add(target.path("status").asText());
        return values;
    }

    private String createdBatchId(MvcResult result) throws Exception {
        assertEquals(200, result.getResponse().getStatus());
        return response(result).path("data").path("id").asText();
    }

    private ReleaseService.Release claim(long server, String env, String service, String delivery) {
        return commit(() -> releases.claim(server, PROJECT, env, service, delivery));
    }

    private void report(ReleaseService.Release release, long server, String status) {
        commit(() -> {
            releases.report(server, release.id(), new ReleaseService.Receipt(release.sha256(), status,
                    "probe " + status));
            return null;
        });
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @Test
    void threeNodeRollingBatchAdvancesOnlyAfterEachNodeHealthy() throws Exception {
        var artifact = upload("static-tar", "orders-v1");
        var request = body(UUID.randomUUID(), artifact, "orders", List.of(11L, 12L, 13L), null, null);
        MvcResult created = create(request, "test");
        assertEquals(200, created.getResponse().getStatus());
        var data = response(created).path("data");
        String batchId = data.path("id").asText();
        assertEquals("active", data.path("status").asText());
        assertEquals("none", data.path("migrationPhase").asText());
        assertEquals("http", data.path("delivery").asText());
        assertEquals(List.of("deploying", "pending", "pending"), statuses(data.path("targets")));
        var firstTarget = data.path("targets").get(0);
        assertEquals(1, firstTarget.path("position").asInt());
        assertEquals("queued", firstTarget.path("releaseStatus").asText());
        assertEquals(1, firstTarget.path("releaseGeneration").asLong());
        assertEquals(ReleaseBatchService.targetRequestId(batchId, 11L).toString(),
                jdbc.queryForObject("SELECT request_id FROM project_releases WHERE id=?", String.class,
                        firstTarget.path("releaseId").asText()));

        MvcResult inflight = advance(batchId);
        assertEquals(409, inflight.getResponse().getStatus());
        var inflightBody = response(inflight);
        assertEquals(40900, inflightBody.path("code").asInt());
        assertEquals(11, inflightBody.path("data").path("serverId").asLong());
        assertEquals("queued", inflightBody.path("data").path("releaseStatus").asText());
        assertEquals("target_release_inflight", inflightBody.path("data").path("reason").asText());

        var claimed1 = claim(11L, "test", "orders", "http");
        assertNotNull(claimed1);
        MvcResult applying = advance(batchId);
        assertEquals(409, applying.getResponse().getStatus());
        assertEquals("applying", response(applying).path("data").path("releaseStatus").asText());
        report(claimed1, 11L, "healthy");

        MvcResult moved1 = advance(batchId);
        assertEquals(200, moved1.getResponse().getStatus());
        var moved1Data = response(moved1).path("data");
        assertEquals(List.of("healthy", "deploying", "pending"), statuses(moved1Data.path("targets")));
        var secondTarget = moved1Data.path("targets").get(1);
        assertEquals("queued", secondTarget.path("releaseStatus").asText());
        assertEquals(2, secondTarget.path("releaseGeneration").asLong());
        assertEquals(ReleaseBatchService.targetRequestId(batchId, 12L).toString(),
                jdbc.queryForObject("SELECT request_id FROM project_releases WHERE id=?", String.class,
                        secondTarget.path("releaseId").asText()));

        var claimed2 = claim(12L, "test", "orders", "http");
        assertNotNull(claimed2);
        report(claimed2, 12L, "healthy");
        MvcResult moved2 = advance(batchId);
        assertEquals(200, moved2.getResponse().getStatus());
        var moved2Data = response(moved2).path("data");
        assertEquals(List.of("healthy", "healthy", "deploying"), statuses(moved2Data.path("targets")));
        assertEquals("queued", moved2Data.path("targets").get(2).path("releaseStatus").asText());
        assertEquals(3, moved2Data.path("targets").get(2).path("releaseGeneration").asLong());

        var claimed3 = claim(13L, "test", "orders", "http");
        assertNotNull(claimed3);
        report(claimed3, 13L, "healthy");
        MvcResult completed = advance(batchId);
        assertEquals(200, completed.getResponse().getStatus());
        var completedData = response(completed).path("data");
        assertEquals("completed", completedData.path("status").asText());
        assertTrue(completedData.path("finishedAt").isTextual());
        assertTrue(completedData.path("targets").get(0).path("finishedAt").isTextual());
        for (JsonNode target : completedData.path("targets")) {
            assertEquals("healthy", target.path("status").asText());
            assertEquals("healthy", target.path("releaseStatus").asText());
        }
        assertEquals(409, advance(batchId).getResponse().getStatus());

        MvcResult fetched = getJson(BASE + "/{batchId}", PROJECT, "test", UUID.fromString(batchId));
        assertEquals(200, fetched.getResponse().getStatus());
        assertEquals("completed", response(fetched).path("data").path("status").asText());
    }

    @Test
    void failedTargetHaltsBatchAndNeverDispatchesLaterNodes() throws Exception {
        var artifact = upload("static-tar", "orders-failed");
        MvcResult created = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L, 12L, 13L),
                null, null), "test");
        String batchId = createdBatchId(created);
        var claimed = claim(11L, "test", "orders", "http");
        assertNotNull(claimed);
        report(claimed, 11L, "failed");

        MvcResult halted = advance(batchId);
        assertEquals(200, halted.getResponse().getStatus());
        var data = response(halted).path("data");
        assertEquals("halted", data.path("status").asText());
        assertEquals("target_failed:server=11", data.path("haltReason").asText());
        assertEquals(List.of("failed", "cancelled", "cancelled"), statuses(data.path("targets")));
        assertEquals("failed", data.path("targets").get(0).path("releaseStatus").asText());
        assertTrue(data.path("finishedAt").isTextual());
        assertTrue(data.path("targets").get(0).path("finishedAt").isTextual());
        assertTrue(data.path("targets").get(1).path("finishedAt").isTextual());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND service='orders'",
                Integer.class, PROJECT));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND server_id IN (12,13)",
                Integer.class, PROJECT));
        assertEquals(409, advance(batchId).getResponse().getStatus());
        assertEquals(409, cancel(batchId).getResponse().getStatus());
    }

    @Test
    void timedOutUncertainTargetHaltsBatchAndCancelsPending() throws Exception {
        var artifact = upload("static-tar", "orders-uncertain");
        MvcResult created = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L, 12L, 13L),
                null, null), "test");
        String batchId = createdBatchId(created);
        var claimed = claim(11L, "test", "orders", "http");
        assertNotNull(claimed);
        var later = new ReleaseService(jdbc, new ProjectAccess(jdbc), artifacts,
                Clock.offset(CLOCK, Duration.ofMinutes(31)), properties);
        int swept = commit(() -> later.sweepStaleApplying());
        assertEquals(1, swept);
        assertEquals("uncertain", jdbc.queryForObject(
                "SELECT status FROM project_releases WHERE id=?", String.class, claimed.id()));

        MvcResult halted = advance(batchId);
        assertEquals(200, halted.getResponse().getStatus());
        var data = response(halted).path("data");
        assertEquals("halted", data.path("status").asText());
        assertEquals("target_uncertain:server=11", data.path("haltReason").asText());
        assertEquals(List.of("uncertain", "cancelled", "cancelled"), statuses(data.path("targets")));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND server_id IN (12,13)",
                Integer.class, PROJECT));
    }

    @Test
    void productionAuthorizationGateRollsBackAndRetryAfterGrantSucceeds() throws Exception {
        login(ADMIN);
        var artifact = upload("static-tar", "orders-prod");
        jdbc.update("UPDATE project_artifacts SET source_node_id=11 WHERE id=?", artifact.id());
        var testRelease = commit(() -> releases.deploy(PROJECT, "test",
                new ReleaseService.Deploy(UUID.randomUUID(), UUID.fromString(artifact.id()), 11L, "orders",
                        "none", null, "http")));
        var testClaimed = claim(11L, "test", "orders", "http");
        assertNotNull(testClaimed);
        assertEquals(testRelease.id(), testClaimed.id());
        report(testClaimed, 11L, "healthy");

        LocalDateTime expiresAt = LocalDateTime.ofInstant(CLOCK.instant(), ZoneOffset.UTC).plusHours(1);
        commit(() -> releases.authorize(PROJECT, "prod", new ReleaseService.Authorize(UUID.randomUUID(),
                UUID.fromString(artifact.id()), 21L, "orders", "none", null, "http", expiresAt)));
        MvcResult created = create(body(UUID.randomUUID(), artifact, "orders", List.of(21L, 22L),
                null, null), "prod");
        String batchId = createdBatchId(created);
        assertEquals(List.of("deploying", "pending"),
                statuses(response(created).path("data").path("targets")));

        var claimed21 = claim(21L, "prod", "orders", "http");
        assertNotNull(claimed21);
        report(claimed21, 21L, "healthy");

        MvcResult denied = advance(batchId, "prod");
        assertEquals(409, denied.getResponse().getStatus());
        var deniedBody = response(denied);
        assertEquals(40900, deniedBody.path("code").asInt());
        assertEquals("orders", deniedBody.path("data").path("service").asText());
        assertEquals("http", deniedBody.path("data").path("delivery").asText());
        assertEquals("authorization_missing", deniedBody.path("data").path("reason").asText());

        MvcResult afterDenied = getJson(BASE + "/{batchId}", PROJECT, "prod", UUID.fromString(batchId));
        assertEquals(200, afterDenied.getResponse().getStatus());
        var afterDeniedData = response(afterDenied).path("data");
        assertEquals("active", afterDeniedData.path("status").asText());
        assertEquals(List.of("deploying", "pending"), statuses(afterDeniedData.path("targets")));
        assertEquals("healthy", afterDeniedData.path("targets").get(0).path("releaseStatus").asText());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND environment='prod' AND server_id=22",
                Integer.class, PROJECT));

        commit(() -> releases.authorize(PROJECT, "prod", new ReleaseService.Authorize(UUID.randomUUID(),
                UUID.fromString(artifact.id()), 22L, "orders", "none", null, "http", expiresAt)));
        MvcResult moved = advance(batchId, "prod");
        assertEquals(200, moved.getResponse().getStatus());
        var movedData = response(moved).path("data");
        assertEquals(List.of("healthy", "deploying"), statuses(movedData.path("targets")));
        assertEquals("queued", movedData.path("targets").get(1).path("releaseStatus").asText());

        var claimed22 = claim(22L, "prod", "orders", "http");
        assertNotNull(claimed22);
        report(claimed22, 22L, "healthy");
        MvcResult completed = advance(batchId, "prod");
        assertEquals(200, completed.getResponse().getStatus());
        assertEquals("completed", response(completed).path("data").path("status").asText());
    }

    @Test
    void activeBatchBlocksSameLinkButOtherDeliveryCanOpenIndependently() throws Exception {
        var site = upload("static-tar", "site-v1");
        var jar = upload("java-jar", "worker-v1");
        String firstBatch = createdBatchId(create(body(UUID.randomUUID(), site, "orders", List.of(11L, 12L),
                null, null), "test"));

        MvcResult conflict = create(body(UUID.randomUUID(), site, "orders", List.of(13L), null, "http"), "test");
        assertEquals(409, conflict.getResponse().getStatus());
        var conflictBody = response(conflict);
        assertEquals(40900, conflictBody.path("code").asInt());
        assertEquals(firstBatch, conflictBody.path("data").path("activeBatchId").asText());
        assertEquals("batch_already_active", conflictBody.path("data").path("reason").asText());

        MvcResult consumer = create(body(UUID.randomUUID(), jar, "orders", List.of(11L, 12L), null, "consumer"),
                "test");
        assertEquals(200, consumer.getResponse().getStatus());
        var consumerData = response(consumer).path("data");
        assertEquals("active", consumerData.path("status").asText());
        assertEquals("consumer", consumerData.path("delivery").asText());
        assertEquals(List.of("deploying", "pending"), statuses(consumerData.path("targets")));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_release_batches
                WHERE project_id=? AND environment='test' AND service='orders' AND status='active'
                """, Integer.class, PROJECT));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_releases
                WHERE project_id=? AND environment='test' AND service='orders' AND status='queued'
                """, Integer.class, PROJECT));
    }

    @Test
    void idempotentReplayReturnsSameBatchAndChangedParametersConflict() throws Exception {
        var artifact = upload("static-tar", "orders-replay");
        var otherArtifact = upload("static-tar", "orders-replay-other");
        UUID requestId = UUID.randomUUID();
        MvcResult first = create(body(requestId, artifact, "orders", List.of(11L, 12L), null, null), "test");
        String batchId = createdBatchId(first);

        MvcResult replay = create(new ReleaseBatchService.Create(requestId, UUID.fromString(artifact.id()),
                "orders", List.of(11L, 12L), "none", null, "http"), "test");
        assertEquals(200, replay.getResponse().getStatus());
        assertEquals(batchId, response(replay).path("data").path("id").asText());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_release_batches WHERE project_id=? AND request_id=?",
                Integer.class, PROJECT, requestId.toString()));

        assertEquals(409, create(body(requestId, artifact, "orders", List.of(12L, 11L), null, null), "test")
                .getResponse().getStatus());
        assertEquals(409, create(body(requestId, artifact, "billing", List.of(11L, 12L), null, null), "test")
                .getResponse().getStatus());
        assertEquals(409, create(body(requestId, otherArtifact, "orders", List.of(11L, 12L), null, null), "test")
                .getResponse().getStatus());
        assertEquals(409, create(new ReleaseBatchService.Create(requestId, UUID.fromString(artifact.id()),
                "orders", List.of(11L, 12L), null, null, "consumer"), "test").getResponse().getStatus());
        assertEquals(1, count("project_release_batches"));
    }

    @Test
    void invalidParametersAreRejectedWith400() throws Exception {
        var artifact = upload("static-tar", "orders-invalid");
        List<Long> tooMany = LongStream.rangeClosed(1, 33).boxed().toList();
        List<ReleaseBatchService.Create> invalid = List.of(
                body(UUID.randomUUID(), artifact, "orders", List.of(), null, null),
                body(UUID.randomUUID(), artifact, "orders", List.of(11L, 11L), null, null),
                body(UUID.randomUUID(), artifact, "orders", List.of(0L), null, null),
                body(UUID.randomUUID(), artifact, "orders", tooMany, null, null),
                body(UUID.randomUUID(), artifact, "Bad_Name", List.of(11L), null, null),
                body(UUID.randomUUID(), artifact, "orders", List.of(11L), "weird", null),
                body(UUID.randomUUID(), artifact, "orders", List.of(11L), null, "grpc"),
                new ReleaseBatchService.Create(null, UUID.fromString(artifact.id()), "orders", List.of(11L),
                        null, null, null));
        for (var request : invalid) {
            MvcResult result = create(request, "test");
            assertEquals(400, result.getResponse().getStatus(), request.toString());
            assertEquals(40002, response(result).path("code").asInt());
        }
        MvcResult badEnv = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L), null, null),
                "staging");
        assertEquals(400, badEnv.getResponse().getStatus());
        assertEquals(40002, response(badEnv).path("code").asInt());
        assertEquals(0, count("project_release_batches"));
    }

    @Test
    void unassignedTargetServerReturns403AndLeavesNoBatch() throws Exception {
        var artifact = upload("static-tar", "orders-unassigned");
        MvcResult denied = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L, 21L), null, null),
                "test");
        assertEquals(403, denied.getResponse().getStatus());
        assertEquals(40300, response(denied).path("code").asInt());
        assertEquals(0, count("project_release_batches"));
        assertEquals(0, count("project_release_batch_targets"));
        assertEquals(0, count("project_releases"));
        assertEquals(0, count("release_targets"));
    }

    @Test
    void cancelQueuedBatchCancelsUnderlyingReleaseAndStopsRemainingNodes() throws Exception {
        var artifact = upload("static-tar", "orders-cancel");
        MvcResult created = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L, 12L, 13L),
                null, null), "test");
        String batchId = createdBatchId(created);
        String firstRelease = response(created).path("data").path("targets").get(0).path("releaseId").asText();

        MvcResult cancelled = cancel(batchId);
        assertEquals(200, cancelled.getResponse().getStatus());
        var data = response(cancelled).path("data");
        assertEquals("cancelled", data.path("status").asText());
        assertTrue(data.path("haltReason").isNull());
        assertEquals(List.of("cancelled", "cancelled", "cancelled"), statuses(data.path("targets")));
        assertTrue(data.path("finishedAt").isTextual());
        for (JsonNode target : data.path("targets")) assertTrue(target.path("finishedAt").isTextual());
        assertEquals("cancelled", data.path("targets").get(0).path("releaseStatus").asText());
        assertEquals("cancelled", jdbc.queryForObject(
                "SELECT status FROM project_releases WHERE id=?", String.class, firstRelease));
        assertEquals(List.of("queued", "cancelled"), jdbc.queryForList(
                "SELECT status FROM release_events WHERE release_id=? ORDER BY seq", String.class, firstRelease));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND server_id IN (12,13)",
                Integer.class, PROJECT));

        MvcResult again = cancel(batchId);
        assertEquals(200, again.getResponse().getStatus());
        assertEquals(batchId, response(again).path("data").path("id").asText());
        assertEquals("cancelled", response(again).path("data").path("status").asText());
    }

    @Test
    void cancelApplyingBatchLeavesUnderlyingReleaseConverging() throws Exception {
        var artifact = upload("static-tar", "orders-cancel-applying");
        MvcResult created = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L, 12L),
                null, null), "test");
        String batchId = createdBatchId(created);
        var claimed = claim(11L, "test", "orders", "http");
        assertNotNull(claimed);

        MvcResult cancelled = cancel(batchId);
        assertEquals(200, cancelled.getResponse().getStatus());
        var data = response(cancelled).path("data");
        assertEquals("cancelled", data.path("status").asText());
        assertEquals(List.of("cancelled", "cancelled"), statuses(data.path("targets")));
        assertEquals("applying", data.path("targets").get(0).path("releaseStatus").asText());
        assertEquals("applying", jdbc.queryForObject(
                "SELECT status FROM project_releases WHERE id=?", String.class, claimed.id()));
        assertEquals(List.of("queued", "applying"), jdbc.queryForList(
                "SELECT status FROM release_events WHERE release_id=? ORDER BY seq", String.class, claimed.id()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND server_id=12",
                Integer.class, PROJECT));
    }

    @Test
    void cancelHealthyBatchPreservesHealthyTargetAndCancelsPending() throws Exception {
        var artifact = upload("static-tar", "orders-cancel-healthy");
        MvcResult created = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L, 12L),
                null, null), "test");
        String batchId = createdBatchId(created);
        var claimed = claim(11L, "test", "orders", "http");
        assertNotNull(claimed);
        report(claimed, 11L, "healthy");

        MvcResult cancelled = cancel(batchId);
        assertEquals(200, cancelled.getResponse().getStatus());
        var data = response(cancelled).path("data");
        assertEquals("cancelled", data.path("status").asText());
        assertEquals(List.of("healthy", "cancelled"), statuses(data.path("targets")));
        assertEquals("healthy", data.path("targets").get(0).path("releaseStatus").asText());
        assertTrue(data.path("targets").get(0).path("finishedAt").isTextual());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND server_id=12",
                Integer.class, PROJECT));
    }

    @Test
    void cancelUncertainBatchVoidsUncertainRelease() throws Exception {
        var artifact = upload("static-tar", "orders-cancel-uncertain");
        MvcResult created = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L, 12L),
                null, null), "test");
        String batchId = createdBatchId(created);
        var claimed = claim(11L, "test", "orders", "http");
        assertNotNull(claimed);
        var later = new ReleaseService(jdbc, new ProjectAccess(jdbc), artifacts,
                Clock.offset(CLOCK, Duration.ofMinutes(31)), properties);
        commit(() -> later.sweepStaleApplying());
        assertEquals("uncertain", jdbc.queryForObject(
                "SELECT status FROM project_releases WHERE id=?", String.class, claimed.id()));

        MvcResult cancelled = cancel(batchId);
        assertEquals(200, cancelled.getResponse().getStatus());
        var data = response(cancelled).path("data");
        assertEquals("cancelled", data.path("status").asText());
        assertEquals(List.of("cancelled", "cancelled"), statuses(data.path("targets")));
        assertEquals("cancelled", jdbc.queryForObject(
                "SELECT status FROM project_releases WHERE id=?", String.class, claimed.id()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND server_id=12",
                Integer.class, PROJECT));
    }

    @Test
    void listFiltersAndRoleChecksFollowReleasePermissions() throws Exception {
        var artifact = upload("static-tar", "orders-roles");
        String ordersBatchId = createdBatchId(create(body(UUID.randomUUID(), artifact, "orders",
                List.of(11L), null, null), "test"));
        String billingBatchId = createdBatchId(create(body(UUID.randomUUID(), artifact, "billing",
                List.of(12L), null, null), "test"));
        assertEquals(200, cancel(billingBatchId).getResponse().getStatus());

        assertEquals(200, getList(null, null).getResponse().getStatus());
        var all = response(getList(null, null)).path("data");
        assertEquals(2, all.size());

        var byService = response(getList("orders", null)).path("data");
        assertEquals(1, byService.size());
        assertEquals(ordersBatchId, byService.get(0).path("id").asText());

        var byStatus = response(getList(null, "cancelled")).path("data");
        assertEquals(1, byStatus.size());
        assertEquals(billingBatchId, byStatus.get(0).path("id").asText());

        var byBoth = response(getList("orders", "active")).path("data");
        assertEquals(1, byBoth.size());
        assertEquals(ordersBatchId, byBoth.get(0).path("id").asText());

        MvcResult badStatus = getList(null, "unknown");
        assertEquals(400, badStatus.getResponse().getStatus());
        assertEquals(40002, response(badStatus).path("code").asInt());
        MvcResult badService = getList("Bad_Name", null);
        assertEquals(400, badService.getResponse().getStatus());
        assertEquals(40002, response(badService).path("code").asInt());

        login(VIEWER);
        assertEquals(200, getList(null, null).getResponse().getStatus());
        assertEquals(200, getJson(BASE + "/{batchId}", PROJECT, "test", UUID.fromString(ordersBatchId))
                .getResponse().getStatus());
        MvcResult viewerCreate = create(body(UUID.randomUUID(), artifact, "orders", List.of(13L), null, null),
                "test");
        assertEquals(403, viewerCreate.getResponse().getStatus());
        assertEquals(40300, response(viewerCreate).path("code").asInt());

        login(DEVELOPER);
        assertEquals(200, getList(null, null).getResponse().getStatus());
        assertEquals(403, create(body(UUID.randomUUID(), artifact, "orders", List.of(13L), null, null), "test")
                .getResponse().getStatus());

        login(OUTSIDER);
        MvcResult outsiderRead = getList(null, null);
        assertEquals(404, outsiderRead.getResponse().getStatus());
        assertEquals(40400, response(outsiderRead).path("code").asInt());

        login(PENDING);
        MvcResult pendingRead = getList(null, null);
        assertEquals(403, pendingRead.getResponse().getStatus());
        assertEquals(40300, response(pendingRead).path("code").asInt());

        login(OWNER);
        MvcResult prodCreate = create(body(UUID.randomUUID(), artifact, "orders", List.of(21L), null, null),
                "prod");
        assertEquals(403, prodCreate.getResponse().getStatus());
        assertEquals(40300, response(prodCreate).path("code").asInt());
        MvcResult missing = getJson(BASE + "/{batchId}", PROJECT, "test", UUID.randomUUID());
        assertEquals(404, missing.getResponse().getStatus());
        assertEquals(40400, response(missing).path("code").asInt());
    }

    @Test
    void recoveryModeBlocksCreateAndAdvanceButStillAllowsCancelAndReads() throws Exception {
        var artifact = upload("static-tar", "orders-recovery");
        MvcResult created = create(body(UUID.randomUUID(), artifact, "orders", List.of(11L, 12L),
                null, null), "test");
        String batchId = createdBatchId(created);
        String firstRelease = response(created).path("data").path("targets").get(0).path("releaseId").asText();
        properties.getEngineering().setRecovery(true);

        MvcResult createDenied = create(body(UUID.randomUUID(), artifact, "billing", List.of(12L), null, null),
                "test");
        assertEquals(409, createDenied.getResponse().getStatus());
        assertEquals(40900, response(createDenied).path("code").asInt());
        MvcResult advanceDenied = advance(batchId);
        assertEquals(409, advanceDenied.getResponse().getStatus());
        assertEquals(40900, response(advanceDenied).path("code").asInt());
        assertEquals(200, getJson(BASE + "/{batchId}", PROJECT, "test", UUID.fromString(batchId))
                .getResponse().getStatus());
        assertEquals(200, getList(null, null).getResponse().getStatus());

        MvcResult cancelled = cancel(batchId);
        assertEquals(200, cancelled.getResponse().getStatus());
        var cancelledData = response(cancelled).path("data");
        assertEquals("cancelled", cancelledData.path("status").asText());
        assertEquals(List.of("cancelled", "cancelled"), statuses(cancelledData.path("targets")));
        assertEquals("cancelled", jdbc.queryForObject(
                "SELECT status FROM project_releases WHERE id=?", String.class, firstRelease));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_releases WHERE project_id=? AND server_id=12",
                Integer.class, PROJECT));
    }
}
