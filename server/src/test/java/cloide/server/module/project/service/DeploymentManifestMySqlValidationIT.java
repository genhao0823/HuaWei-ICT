package cloide.server.module.project.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/** 在显式隔离 MySQL 库中验证 V93 清单表结构、版本幂等和规范化 JSON 保存 SQL。 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = DeploymentManifestMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class DeploymentManifestMySqlValidationIT {
    private static final long PROJECT = 990100L, ACTOR = 990101L;
    private final ObjectMapper json = new ObjectMapper();
    @Autowired
    private JdbcTemplate jdbc;
    private DeploymentManifestService manifests;

    @BeforeEach
    void open() {
        cleanup();
        var access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(new AuthenticatedUser(ACTOR, "developer", "user", "approved", null, null));
        manifests = new DeploymentManifestService(jdbc, access, json,
                Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC));
        jdbc.update("INSERT INTO projects(id,name) VALUES (?,?)", PROJECT, "manifest-it");
    }

    @AfterEach
    void close() {
        cleanup();
    }

    private void cleanup() {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM project_deployment_manifests WHERE project_id=?", PROJECT);
        jdbc.update("DELETE FROM projects WHERE id=?", PROJECT);
    }

    @Test
    void v93CreatesDeploymentManifestTableOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '93' AND success = 1", Integer.class));
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_deployment_manifests'
                ORDER BY ordinal_position
                """, String.class);
        assertEquals(List.of("id", "project_id", "version", "request_id", "confirmed_by", "manifest_sha256",
                "manifest_json", "created_at"), columns);
    }

    @Test
    void manifestVersionsAndReplayUseMySqlDialect() {
        var valid = manifest();
        var request = UUID.randomUUID();
        var first = manifests.confirm(PROJECT, request, null, valid);
        assertEquals(1, first.version());
        assertEquals(first, manifests.confirm(PROJECT, request, null, valid));
        assertEquals(first, manifests.latest(PROJECT));

        var changed = manifest();
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("release")).put("retainVersions", 4);
        var second = manifests.confirm(PROJECT, UUID.randomUUID(), 1, changed);
        assertEquals(2, second.version());
        assertEquals(2, manifests.latest(PROJECT).version());
        assertEquals(64, second.sha256().length());
    }

    private JsonNode manifest() {
        try {
            return json.readTree("""
                    {
                      "apiVersion":"cloide.dev/v1alpha1",
                      "project":"orders",
                      "services":{
                        "orders-api":{
                          "kind":"java-jar","source":"backend","build":["mvn","-B","package"],
                          "artifact":"target/orders.jar","health":"/actuator/health/readiness"
                        }
                      },
                      "release":{"order":["orders-api"],"migration":"manual-review","retainVersions":3}
                    }
                    """);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static final class TargetDatabaseGuard implements
            org.springframework.context.ApplicationContextInitializer<org.springframework.context.ConfigurableApplicationContext> {
        @Override
        public void initialize(org.springframework.context.ConfigurableApplicationContext context) {
            if (!"true".equalsIgnoreCase(System.getenv("RUN_MYSQL_VALIDATION_TESTS"))) {
                throw new IllegalStateException("MySQL validation requires RUN_MYSQL_VALIDATION_TESTS=true");
            }
            String host = System.getenv("DB_HOST");
            String database = System.getenv("DB_NAME");
            if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                throw new IllegalStateException("MySQL validation requires a local DB_HOST");
            }
            if (database == null || database.isBlank() || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException("MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
