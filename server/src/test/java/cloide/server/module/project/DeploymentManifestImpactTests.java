package cloide.server.module.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.DeploymentManifestImpactAnalyzer.ActiveDeployment;
import cloide.server.module.project.service.DeploymentManifestImpactAnalyzer.ServiceChange;
import cloide.server.module.project.service.DeploymentManifestService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class DeploymentManifestImpactTests {
    private static final long PROJECT = 50L;
    private static final long OTHER_PROJECT = 60L;
    private static final long DENIED_PROJECT = 70L;
    private static final long ACTOR = 5L;

    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-16T10:00:00Z"), ZoneOffset.UTC);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private DeploymentManifestService manifests;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE projects(id BIGINT PRIMARY KEY, name VARCHAR(100))");
        jdbc.update("INSERT INTO projects VALUES (50,'orders'),(60,'other'),(70,'denied')");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V93__project_deployment_manifests.sql")).execute(db);
        jdbc.execute("""
                CREATE TABLE project_releases(
                    id VARCHAR(36) PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    environment VARCHAR(20) NOT NULL,
                    service VARCHAR(64) NOT NULL,
                    server_id BIGINT NOT NULL,
                    generation BIGINT NOT NULL,
                    status VARCHAR(20) NOT NULL,
                    delivery VARCHAR(20) NOT NULL DEFAULT 'http'
                )
                """);
        manifests = new DeploymentManifestService(jdbc, access, json, clock);
        when(access.principal()).thenReturn(new AuthenticatedUser(ACTOR, "developer", "user", "approved", null, null));
        doThrow(new BusinessException(ErrorCode.RESOURCE_NOT_FOUND)).when(access).requireRead(DENIED_PROJECT);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void emptyBaseTreatsFirstImportAsAdditionsWithoutInventingReleaseModifications() {
        JsonNode candidate = chainManifest();

        var explicit = manifests.analyzeImpact(PROJECT, 0, null, candidate);
        var implicit = manifests.analyzeImpact(PROJECT, null, null, candidate);

        assertEquals(explicit, implicit);
        assertEquals(0, explicit.baseVersion());
        assertNull(explicit.baseSha256());
        assertNull(explicit.targetVersion());
        assertEquals(64, explicit.targetSha256().length());
        assertTrue(explicit.hasChanges());
        assertEquals("medium", explicit.breakingRisk());
        assertEquals(List.of("orders-api", "orders-gateway", "postgres"),
                explicit.serviceChanges().stream().map(ServiceChange::service).toList());
        assertTrue(explicit.downstreamAffectedServices().isEmpty());
        assertEquals(List.of("postgres"), change(explicit, "orders-api").addedDependencies());
        assertEquals(List.of("orders-api"), change(explicit, "orders-gateway").addedDependencies());
        assertTrue(change(explicit, "postgres").actions().contains("middleware_recovery_review"));
        assertFalse(explicit.releaseChanges().orderChanged());
        assertFalse(explicit.releaseChanges().migrationChanged());
        assertEquals(List.of(), explicit.releaseChanges().previousOrder());
        assertEquals(List.of("postgres", "orders-api", "orders-gateway"), explicit.releaseChanges().nextOrder());
        assertTrue(explicit.riskReasons().contains("middleware_added"));
        assertFalse(explicit.riskReasons().contains("release_order_changed"));
        assertTrue(explicit.requiredChecks().contains("review_middleware_recovery"));
    }

    @Test
    void semanticallyIdenticalCandidateHasNoChanges() {
        manifests.confirm(PROJECT, UUID.randomUUID(), null, chainManifest());

        var report = manifests.analyzeImpact(PROJECT, null, null, chainManifest());

        assertEquals(1, report.baseVersion());
        assertFalse(report.hasChanges());
        assertEquals("none", report.breakingRisk());
        assertTrue(report.serviceChanges().isEmpty());
        assertTrue(report.downstreamAffectedServices().isEmpty());
        assertTrue(report.activeDeployments().isEmpty());
        assertTrue(report.riskReasons().isEmpty());
        assertTrue(report.requiredChecks().isEmpty());
        assertFalse(report.releaseChanges().orderChanged());
        assertFalse(report.releaseChanges().migrationChanged());
        assertFalse(report.releaseChanges().retainVersionsChanged());
    }

    @Test
    void riskLevelsDistinguishLowMediumAndServiceKindChanges() {
        manifests.confirm(PROJECT, UUID.randomUUID(), null, chainManifest());
        JsonNode retained = chainManifest();
        ((ObjectNode) retained.path("release")).put("retainVersions", 4);

        var low = manifests.analyzeImpact(PROJECT, null, null, retained);

        assertEquals("low", low.breakingRisk());
        assertTrue(low.releaseChanges().retainVersionsChanged());
        assertTrue(low.serviceChanges().isEmpty());

        JsonNode health = chainManifest();
        ((ObjectNode) health.path("services").path("orders-api")).put("health", "/new-health");
        var medium = manifests.analyzeImpact(PROJECT, null, null, health);
        assertEquals("medium", medium.breakingRisk());
        assertTrue(medium.riskReasons().contains("port_or_health_changed"));

        JsonNode kind = chainManifest();
        ((ObjectNode) kind.path("services").path("orders-api")).put("kind", "static-tar");
        var high = manifests.analyzeImpact(PROJECT, null, null, kind);
        assertEquals("high", high.breakingRisk());
        assertTrue(high.riskReasons().contains("service_kind_changed"));
        assertEquals("java-jar", change(high, "orders-api").previousKind());
        assertEquals("static-tar", change(high, "orders-api").nextKind());
    }

    @Test
    void pullRequestCandidateReportsServiceAndReleaseChanges() {
        JsonNode base = manifestWithLegacy();
        manifests.confirm(PROJECT, UUID.randomUUID(), null, base);
        JsonNode candidate = manifestWithLegacy();
        ObjectNode services = (ObjectNode) candidate.path("services");
        ObjectNode api = (ObjectNode) services.path("orders-api");
        api.put("source", "backend-v2");
        api.putArray("build").add("mvn").add("-B").add("-DskipTests=false").add("package");
        api.put("port", 9090);
        api.put("health", "/ready");
        api.putArray("secretRefs").add("DB_PASSWORD").add("API_TOKEN");
        api.putArray("dependencies").add("postgres").add("orders-cache");
        services.remove("legacy");
        services.set("orders-cache", node("""
                {"kind":"redis","storage":"cache-data","recoveryCheck":"cache-restore"}
                """));
        services.set("portal", node("""
                {"kind":"static-tar","source":"web","build":["npm","run","build"],
                 "artifact":"web/dist","port":8081,"health":"/"}
                """));
        ((ObjectNode) services.path("postgres")).put("storage", "postgres-data-v2");
        ObjectNode release = (ObjectNode) candidate.path("release");
        release.putArray("order").add("postgres").add("orders-cache").add("portal").add("orders-api");
        release.put("migration", "manual-review");
        release.put("retainVersions", 5);

        var report = manifests.analyzeImpact(PROJECT, null, null, candidate);

        assertEquals("high", report.breakingRisk());
        assertEquals(List.of("legacy", "orders-api", "orders-cache", "portal", "postgres"),
                report.serviceChanges().stream().map(ServiceChange::service).toList());
        assertEquals("removed", change(report, "legacy").changeType());
        assertTrue(change(report, "legacy").actions().contains("decommission_service"));
        assertEquals("added", change(report, "orders-cache").changeType());
        assertEquals("redis", change(report, "orders-cache").nextKind());
        assertEquals("added", change(report, "portal").changeType());
        assertEquals(List.of("storage"), change(report, "postgres").changedFields());
        assertEquals(List.of("build", "dependencies", "health", "port", "secretRefs", "source"),
                change(report, "orders-api").changedFields());
        assertEquals(List.of("orders-cache"), change(report, "orders-api").addedDependencies());
        assertEquals(List.of("API_TOKEN"), change(report, "orders-api").addedSecretRefs());
        assertTrue(change(report, "orders-api").actions().containsAll(
                List.of("rebuild", "retest", "redeploy", "update_secret_bindings", "verify_dependency_connectivity")));
        assertTrue(report.releaseChanges().orderChanged());
        assertEquals(List.of("postgres", "legacy", "orders-api"), report.releaseChanges().previousOrder());
        assertEquals(List.of("postgres", "orders-cache", "portal", "orders-api"), report.releaseChanges().nextOrder());
        assertTrue(report.releaseChanges().migrationChanged());
        assertEquals("expand-contract", report.releaseChanges().previousMigration());
        assertEquals("manual-review", report.releaseChanges().nextMigration());
        assertTrue(report.releaseChanges().retainVersionsChanged());
        assertEquals(3, report.releaseChanges().previousRetainVersions());
        assertEquals(5, report.releaseChanges().nextRetainVersions());
        assertTrue(report.riskReasons().containsAll(List.of("service_removed", "middleware_storage_changed",
                "port_or_health_changed", "secret_refs_changed", "release_order_changed",
                "migration_policy_changed", "dependency_graph_changed")));
        assertTrue(report.requiredChecks().containsAll(List.of("rebuild_artifacts", "run_project_tests",
                "verify_secret_bindings", "verify_dependency_checks", "review_migration_window",
                "review_middleware_recovery", "review_service_removal")));
    }

    @Test
    void downstreamImpactTraversesMultipleHopsAndUsesChangedRootCauses() {
        manifests.confirm(PROJECT, UUID.randomUUID(), null, chainManifest());
        JsonNode candidate = chainManifest();
        ((ObjectNode) candidate.path("services").path("postgres")).put("storage", "postgres-data-v2");

        var first = manifests.analyzeImpact(PROJECT, null, null, candidate);
        var second = manifests.analyzeImpact(PROJECT, null, null, candidate);

        assertEquals(first, second);
        assertEquals(List.of("postgres"), first.serviceChanges().stream().map(ServiceChange::service).toList());
        assertEquals(2, first.downstreamAffectedServices().size());
        assertEquals("orders-api", first.downstreamAffectedServices().get(0).service());
        assertEquals(List.of("postgres"), first.downstreamAffectedServices().get(0).affectedBy());
        assertEquals("orders-gateway", first.downstreamAffectedServices().get(1).service());
        assertEquals(List.of("postgres"), first.downstreamAffectedServices().get(1).affectedBy());
        assertTrue(first.requiredChecks().contains("verify_dependency_checks"));
    }

    @Test
    void activeDeploymentsKeepCurrentHealthyGenerationPerDeliveryAndRaiseProductionRisk() {
        manifests.confirm(PROJECT, UUID.randomUUID(), null, chainManifest());
        JsonNode candidate = chainManifest();
        ((ObjectNode) candidate.path("services").path("orders-api")).putArray("build")
                .add("mvn").add("-B").add("-Pimpact").add("package");

        release("dev-api-http-old", "dev", "orders-api", 101, 1, "healthy", "http");
        release("dev-api-consumer-old", "dev", "orders-api", 101, 2, "healthy", "consumer");
        release("dev-api-http-current", "dev", "orders-api", 101, 3, "healthy", "http");
        release("dev-api-consumer-current", "dev", "orders-api", 101, 4, "healthy", "consumer");
        release("prod-api-http-old", "prod", "orders-api", 201, 1, "healthy", "http");
        release("prod-api-consumer-old", "prod", "orders-api", 201, 2, "healthy", "consumer");
        release("prod-api-http-current", "prod", "orders-api", 201, 3, "healthy", "http");
        release("prod-api-consumer-current", "prod", "orders-api", 201, 4, "healthy", "consumer");
        release("prod-api-http-failed-newer", "prod", "orders-api", 201, 5, "failed", "http");
        release("prod-gateway-old", "prod", "orders-gateway", 202, 1, "healthy", "http");
        release("prod-gateway-current", "prod", "orders-gateway", 202, 2, "healthy", "http");
        release("prod-postgres-unrelated", "prod", "postgres", 203, 1, "healthy", "http");
        int releaseRows = countReleases();
        int manifestRows = countManifests();

        var directProd = manifests.analyzeImpact(PROJECT, null, null, candidate);

        assertEquals(5, directProd.activeDeployments().size());
        assertEquals(List.of("dev-api-consumer-current", "dev-api-http-current", "prod-api-consumer-current",
                "prod-api-http-current", "prod-gateway-current"),
                directProd.activeDeployments().stream().map(ActiveDeployment::activeReleaseId).toList());
        assertEquals(List.of(4L, 3L, 4L, 3L, 2L),
                directProd.activeDeployments().stream().map(ActiveDeployment::activeGeneration).toList());
        assertEquals(List.of("direct", "direct", "direct", "direct", "downstream"),
                directProd.activeDeployments().stream().map(ActiveDeployment::impactType).toList());
        assertEquals("high", directProd.breakingRisk());
        assertTrue(directProd.riskReasons().contains("production_direct_impact"));
        assertTrue(directProd.riskReasons().contains("production_downstream_impact"));
        assertTrue(directProd.requiredChecks().contains("review_production_impact"));

        jdbc.update("DELETE FROM project_releases WHERE project_id=? AND environment='prod' AND service='orders-api'",
                PROJECT);
        int downstreamFixtureRows = countReleases();
        var downstreamOnly = manifests.analyzeImpact(PROJECT, null, null, candidate);

        assertEquals("medium", downstreamOnly.breakingRisk());
        assertEquals(3, downstreamOnly.activeDeployments().size());
        assertFalse(downstreamOnly.riskReasons().contains("production_direct_impact"));
        assertTrue(downstreamOnly.riskReasons().contains("production_downstream_impact"));
        assertEquals(downstreamFixtureRows, countReleases());
        assertEquals(releaseRows - 5, downstreamFixtureRows);
        assertEquals(manifestRows, countManifests());
    }

    @Test
    void historySummariesFullVersionAndTwoVersionImpactAreConsistent() {
        JsonNode first = manifests.confirm(PROJECT, UUID.randomUUID(), null, chainManifest()).manifest();
        JsonNode changed = chainManifest();
        ((ObjectNode) changed.path("services").path("orders-api")).put("source", "backend-v2");
        var second = manifests.confirm(PROJECT, UUID.randomUUID(), 1, changed);

        var versions = manifests.versions(PROJECT);
        var versionOne = manifests.version(PROJECT, 1);
        var report = manifests.analyzeImpact(PROJECT, 1, 2, null);

        assertEquals(2, versions.size());
        assertEquals(2, versions.get(0).version());
        assertEquals(1, versions.get(1).version());
        assertEquals(3, versions.get(0).serviceCount());
        assertEquals("expand-contract", versions.get(0).migration());
        assertEquals(ACTOR, versions.get(0).confirmedBy());
        assertEquals(64, versions.get(0).sha256().length());
        assertEquals(first, versionOne.manifest());
        assertEquals(1, report.baseVersion());
        assertEquals(2, report.targetVersion());
        assertEquals(second.sha256(), report.targetSha256());
        assertEquals(List.of("orders-api"), report.serviceChanges().stream().map(ServiceChange::service).toList());
        assertEquals(List.of("source"), change(report, "orders-api").changedFields());
        assertEquals(List.of(), manifests.versions(OTHER_PROJECT));
    }

    @Test
    void invalidRequestsMissingVersionsAndCrossProjectReadsAreRejected() {
        assertError(ErrorCode.INVALID_REQUEST_PARAMETER,
                () -> manifests.analyzeImpact(PROJECT, null, 1, chainManifest()));
        assertError(ErrorCode.INVALID_REQUEST_PARAMETER,
                () -> manifests.analyzeImpact(PROJECT, null, null, null));
        assertError(ErrorCode.INVALID_REQUEST_PARAMETER,
                () -> manifests.analyzeImpact(PROJECT, -1, null, chainManifest()));
        assertError(ErrorCode.INVALID_REQUEST_PARAMETER,
                () -> manifests.analyzeImpact(PROJECT, null, 0, null));
        JsonNode invalid = chainManifest();
        ((ObjectNode) invalid.path("services").path("orders-api")).remove("build");
        assertError(ErrorCode.INVALID_REQUEST_PARAMETER,
                () -> manifests.analyzeImpact(PROJECT, null, null, invalid));

        manifests.confirm(OTHER_PROJECT, UUID.randomUUID(), null, chainManifest());
        assertError(ErrorCode.RESOURCE_NOT_FOUND, () -> manifests.version(PROJECT, 1));
        assertError(ErrorCode.RESOURCE_NOT_FOUND,
                () -> manifests.analyzeImpact(PROJECT, 1, null, chainManifest()));
        assertError(ErrorCode.RESOURCE_NOT_FOUND, () -> manifests.analyzeImpact(PROJECT, null, 1, null));
        assertError(ErrorCode.RESOURCE_NOT_FOUND, () -> manifests.versions(DENIED_PROJECT));
        assertError(ErrorCode.RESOURCE_NOT_FOUND,
                () -> manifests.analyzeImpact(DENIED_PROJECT, null, null, chainManifest()));
    }

    private ServiceChange change(DeploymentManifestService.ImpactReport report, String service) {
        return report.serviceChanges().stream().filter(item -> service.equals(item.service())).findFirst()
                .orElseThrow(() -> new AssertionError("missing service change: " + service));
    }

    private void release(String id, String environment, String service, long server, long generation,
            String status, String delivery) {
        jdbc.update("""
                INSERT INTO project_releases(id,project_id,environment,service,server_id,generation,status,delivery)
                VALUES (?,?,?,?,?,?,?,?)
                """, id, PROJECT, environment, service, server, generation, status, delivery);
    }

    private int countReleases() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM project_releases", Integer.class);
        return count == null ? 0 : count;
    }

    private int countManifests() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM project_deployment_manifests", Integer.class);
        return count == null ? 0 : count;
    }

    private void assertError(ErrorCode expected, Runnable action) {
        assertEquals(expected, assertThrows(BusinessException.class, action::run).getErrorCode());
    }

    private JsonNode chainManifest() {
        return node("""
                {
                  "apiVersion":"cloide.dev/v1alpha1",
                  "project":"orders",
                  "services":{
                    "postgres":{
                      "kind":"postgresql","storage":"postgres-data","recoveryCheck":"postgres-restore"
                    },
                    "orders-api":{
                      "kind":"java-jar","source":"backend","build":["mvn","-B","package"],
                      "test":["mvn","-B","test"],"artifact":"target/orders.jar","port":8080,
                      "health":"/actuator/health/readiness","dependencies":["postgres"],
                      "secretRefs":["DB_PASSWORD"]
                    },
                    "orders-gateway":{
                      "kind":"static-tar","source":"gateway","build":["npm","run","build"],
                      "test":["npm","test"],"artifact":"gateway/dist","port":8081,"health":"/",
                      "dependencies":["orders-api"]
                    }
                  },
                  "release":{
                    "order":["postgres","orders-api","orders-gateway"],
                    "migration":"expand-contract","retainVersions":3
                  }
                }
                """);
    }

    private JsonNode manifestWithLegacy() {
        return node("""
                {
                  "apiVersion":"cloide.dev/v1alpha1",
                  "project":"orders",
                  "services":{
                    "postgres":{
                      "kind":"postgresql","storage":"postgres-data","recoveryCheck":"postgres-restore"
                    },
                    "legacy":{
                      "kind":"static-tar","source":"legacy-web","build":["npm","run","build"],
                      "artifact":"legacy-web/dist","port":8082,"health":"/"
                    },
                    "orders-api":{
                      "kind":"java-jar","source":"backend","build":["mvn","-B","package"],
                      "test":["mvn","-B","test"],"artifact":"target/orders.jar","port":8080,
                      "health":"/actuator/health/readiness","dependencies":["postgres"],
                      "secretRefs":["DB_PASSWORD"]
                    }
                  },
                  "release":{
                    "order":["postgres","legacy","orders-api"],
                    "migration":"expand-contract","retainVersions":3
                  }
                }
                """);
    }

    private JsonNode node(String raw) {
        try {
            return json.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
