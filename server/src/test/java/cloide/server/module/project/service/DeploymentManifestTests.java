package cloide.server.module.project.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

class DeploymentManifestTests {
    private static final long PROJECT = 50L, ACTOR = 5L;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private DeploymentManifestService manifests;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE projects(id BIGINT PRIMARY KEY, name VARCHAR(100))");
        jdbc.update("INSERT INTO projects VALUES (50,'orders')");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V93__project_deployment_manifests.sql")).execute(db);
        manifests = new DeploymentManifestService(jdbc, access, json, clock);
        when(access.principal()).thenReturn(new AuthenticatedUser(ACTOR, "developer", "user", "approved", null, null));
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void confirmedManifestIsVersionedIdempotentAndReadable() {
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> manifests.latest(PROJECT)).getErrorCode());
        var first = manifests.confirm(PROJECT, UUID.randomUUID(), null, valid());
        assertEquals(1, first.version());
        assertEquals(64, first.sha256().length());
        assertEquals(ACTOR, first.confirmedBy());
        assertEquals(LocalDateTime.of(2026, 12, 15, 10, 0), first.confirmedAt());
        assertEquals("orders", first.manifest().path("project").textValue());
        assertEquals(first.sha256(), sha(first.manifest()));
        assertEquals(first, manifests.latest(PROJECT));

        var request = UUID.randomUUID();
        var replayTarget = valid();
        var saved = manifests.confirm(PROJECT, request, 1, replayTarget);
        assertEquals(2, saved.version());
        assertEquals(saved, manifests.confirm(PROJECT, request, 1, replayTarget));
        assertEquals(saved.version(), manifests.latest(PROJECT).version());

        var changed = valid();
        ((ObjectNode) changed.path("release")).put("retainVersions", 4);
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> manifests.confirm(PROJECT, request, 1, changed)).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> manifests.confirm(PROJECT, UUID.randomUUID(), null, valid())).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> manifests.confirm(PROJECT, UUID.randomUUID(), 1, valid())).getErrorCode());

        var third = manifests.confirm(PROJECT, UUID.randomUUID(), 2, changed);
        assertEquals(3, third.version());
        assertEquals(3, manifests.latest(PROJECT).version());
        verify(access, atLeastOnce()).requireRead(PROJECT);
        verify(access, atLeastOnce()).requireDeveloper(PROJECT);
    }

    @Test
    void manifestValidationRejectsMalformedOrUnsafeDocuments() {
        var cases = new java.util.ArrayList<JsonNode>();
        var top = valid();
        ((ObjectNode) top).put("extra", true);
        cases.add(top);
        var version = valid();
        ((ObjectNode) version).put("apiVersion", "cloide.dev/v2");
        cases.add(version);
        var project = valid();
        ((ObjectNode) project).put("project", "Bad_Name");
        cases.add(project);
        var kind = valid();
        ((ObjectNode) kind.path("services").path("orders-api")).put("kind", "unknown");
        cases.add(kind);
        var missingBuild = valid();
        ((ObjectNode) missingBuild.path("services").path("orders-api")).remove("build");
        cases.add(missingBuild);
        var unsafe = valid();
        ((ObjectNode) unsafe.path("services").path("orders-api")).put("source", "../outside");
        cases.add(unsafe);
        var health = valid();
        ((ObjectNode) health.path("services").path("orders-api")).put("health", "actuator/health");
        cases.add(health);
        var middleware = valid();
        ((ObjectNode) middleware.path("services").path("orders-db")).remove("storage");
        cases.add(middleware);
        var secret = valid();
        ((ObjectNode) secret.path("services").path("orders-api")).putArray("secretRefs").add("db-password");
        cases.add(secret);
        var readonly = valid();
        ((ObjectNode) readonly.path("release")).put("retainVersions", 1);
        cases.add(readonly);
        var order = valid();
        ((ObjectNode) order.path("release")).putArray("order").add("orders-api").add("orders-db");
        cases.add(order);
        var unknownDependency = valid();
        ((ObjectNode) unknownDependency.path("services").path("orders-api")).putArray("dependencies")
                .add("missing-db");
        cases.add(unknownDependency);
        var extraServiceField = valid();
        ((ObjectNode) extraServiceField.path("services").path("orders-api")).put("foo", "bar");
        cases.add(extraServiceField);

        for (JsonNode bad : cases) {
            assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                    () -> manifests.confirm(PROJECT, UUID.randomUUID(), null, bad)).getErrorCode(),
                    bad.toString());
        }
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> manifests.latest(PROJECT)).getErrorCode());
    }

    private JsonNode valid() {
        try {
            return json.readTree("""
                    {
                      "apiVersion":"cloide.dev/v1alpha1",
                      "project":"orders",
                      "services":{
                        "orders-api":{
                          "kind":"java-jar",
                          "source":"backend",
                          "build":["mvn","-B","package"],
                          "test":["mvn","-B","test"],
                          "artifact":"target/orders.jar",
                          "port":8080,
                          "health":"/actuator/health/readiness",
                          "dependencies":["orders-db"],
                          "secretRefs":["DB_PASSWORD"]
                        },
                        "orders-db":{
                          "kind":"postgresql",
                          "storage":"orders-data",
                          "recoveryCheck":"orders-restore"
                        }
                      },
                      "release":{
                        "order":["orders-db","orders-api"],
                        "migration":"expand-contract",
                        "retainVersions":3
                      }
                    }
                    """);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String sha(JsonNode node) {
        try {
            String canonical = json.writeValueAsString(node);
            var digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
