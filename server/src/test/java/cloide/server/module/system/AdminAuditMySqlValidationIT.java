package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = AdminAuditMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class AdminAuditMySqlValidationIT {

    private static final long ACTOR = 910050001L;
    private static final long PROJECT = 910050002L;
    private static final long SERVER = 910050003L;
    private static final long TARGET_USER = 910050004L;
    private static final long PM_ID_1 = 910050101L;
    private static final long PM_ID_2 = 910050102L;
    private static final long GATEWAY_ID_1 = 910050201L;
    private static final long GATEWAY_ID_2 = 910050202L;

    private static final String AGENT_EVENT_1 = "91005000-0000-0000-0000-000000000001";
    private static final String AGENT_EVENT_2 = "91005000-0000-0000-0000-000000000002";
    private static final String GITHUB_CHECK = "91005000-0000-0000-0000-000000000003";
    private static final String DB_ROTATION = "91005000-0000-0000-0000-000000000004";
    private static final String CREDENTIAL_REENC = "91005000-0000-0000-0000-000000000005";
    private static final String CLUSTER_EVENT = "91005000-0000-0000-0000-000000000006";
    private static final String CLUSTER_INSTANCE = "91005000-0000-0000-0000-000000000007";
    private static final String RELEASE_ID = "91005000-0000-0000-0000-000000000008";
    private static final String ACCEPT_1 = "91005000-0000-0000-0000-000000000009";
    private static final String ACCEPT_2 = "91005000-0000-0000-0000-00000000000a";
    private static final LocalDateTime TIE = LocalDateTime.of(2035, 1, 1, 0, 0, 0, 123_456_000);
    private static final String SENSITIVE_SHA =
            "abc123abc123abc123abc123abc123abc123abc123abc123abc123abc123abcd";
    private static final String EVIDENCE_JSON = "{\"secret\":\"MYSQL_EVIDENCE_SECRET\"}";
    private static final String REQUIREMENT_DETAIL = "MYSQL_REQUIREMENT_SECRET";
    private static final String SIGN_COMMENT = "MYSQL_SIGN_SECRET";
    private static final String MANUAL = "MYSQL_MANUAL_SECRET";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AdminAuditService service;

    @BeforeEach
    void setUp() {
        cleanup();
        seedAllNineTables();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        new AuthenticatedUser(ACTOR, "audit-admin", "admin", "approved", null, null),
                        null, List.of()));
    }

    @AfterEach
    void tearDown() {
        cleanup();
        SecurityContextHolder.clearContext();
    }

    /** 验证真实 MySQL 8.4 上九张表统一聚合、过滤与同微秒跨表游标翻页不漏不重。 */
    @Test
    void aggregatesAllNineTablesAndPaginatesSameMicrosecondRowsOnMySql() {
        AdminAuditService.AuditPage all = service.search(null, ACTOR, null, null,
                "2035-01-01T00:00:00Z", "2035-01-01T00:00:01Z", 200, null);
        assertEquals(13, all.items().size());
        assertFalse(all.hasMore());
        assertEquals(List.of("acceptance", "agent_token", "cluster_eviction", "credential_key",
                "database_credential", "github_app_credential", "model_gateway_key",
                "project_member", "release_authorization"), all.categories());
        assertEquals(Set.of("acceptance", "agent_token", "cluster_eviction", "credential_key",
                "database_credential", "github_app_credential", "model_gateway_key",
                "project_member", "release_authorization"),
                new HashSet<>(all.items().stream()
                        .map(AdminAuditService.AuditEvent::category).toList()));
        List<String> expectedIds = List.of(
                RELEASE_ID,
                String.format(Locale.ROOT, "pm-%020d", PM_ID_2),
                String.format(Locale.ROOT, "pm-%020d", PM_ID_1),
                String.format(Locale.ROOT, "mg-%020d", GATEWAY_ID_2),
                String.format(Locale.ROOT, "mg-%020d", GATEWAY_ID_1),
                GITHUB_CHECK,
                DB_ROTATION,
                CREDENTIAL_REENC,
                CLUSTER_EVENT,
                AGENT_EVENT_2,
                AGENT_EVENT_1,
                ACCEPT_2,
                ACCEPT_1);
        assertEquals(expectedIds, all.items().stream()
                .map(AdminAuditService.AuditEvent::eventId).toList());
        for (AdminAuditService.AuditEvent event : all.items()) {
            assertEquals("2035-01-01T00:00:00.123456Z", event.occurredAt());
        }
        assertNoLeak(all.items().toString());

        AdminAuditService.AuditPage byProject = service.search(null, ACTOR, PROJECT, null,
                null, null, 200, null);
        assertEquals(7, byProject.items().size());
        assertEquals(List.of("acceptance", "model_gateway_key", "project_member",
                "release_authorization"), byProject.categories());
        AdminAuditService.AuditPage byServer = service.search(null, ACTOR, null, SERVER,
                null, null, 200, null);
        assertEquals(3, byServer.items().size());
        assertEquals(List.of("agent_token", "release_authorization"), byServer.categories());

        List<String> collected = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String cursor = null;
        boolean hasMore;
        int pages = 0;
        do {
            AdminAuditService.AuditPage page = service.search(null, ACTOR, null, null,
                    "2035-01-01T00:00:00Z", "2035-01-01T00:00:01Z", 2, cursor);
            for (AdminAuditService.AuditEvent event : page.items()) {
                assertTrue(seen.add(event.eventId()), "duplicate row: " + event.eventId());
                collected.add(event.eventId());
            }
            hasMore = page.hasMore();
            if (hasMore) {
                assertEquals(2, page.items().size());
                assertTrue(page.nextCursor() != null && !page.nextCursor().isBlank());
                cursor = page.nextCursor();
            } else {
                assertTrue(page.nextCursor() == null);
                cursor = null;
            }
            pages++;
            assertTrue(pages <= 10, "cursor pagination did not converge");
        } while (hasMore);
        assertEquals(expectedIds, collected);
        assertEquals(7, pages);
    }

    /** 验证真实 MySQL 8.4 上 ndjson、json、csv 三种导出格式与敏感字段隔离。 */
    @Test
    void exportsThreeFormatsOnMySqlWithoutSensitiveFields() throws Exception {
        AdminAuditService.Export ndjson = service.export("ndjson", null, ACTOR, null, null,
                "2035-01-01T00:00:00Z", "2035-01-01T00:00:01Z", 3);
        assertEquals(3, ndjson.count());
        assertTrue(ndjson.truncated());
        assertEquals("application/x-ndjson;charset=UTF-8", ndjson.contentType());
        assertEquals("cloide-audit-events.ndjson", ndjson.filename());
        String ndjsonText = new String(ndjson.content(), StandardCharsets.UTF_8);
        assertTrue(ndjsonText.endsWith("\n"));
        String[] lines = ndjsonText.split("\n");
        assertEquals(3, lines.length);
        for (String line : lines) {
            assertTrue(JSON.readTree(line).has("eventId"));
        }
        assertNoLeak(ndjsonText);

        AdminAuditService.Export json = service.export("json", null, ACTOR, null, null,
                "2035-01-01T00:00:00Z", "2035-01-01T00:00:01Z", 100);
        assertEquals(13, json.count());
        assertFalse(json.truncated());
        assertEquals("application/json;charset=UTF-8", json.contentType());
        assertEquals("cloide-audit-events.json", json.filename());
        String jsonText = new String(json.content(), StandardCharsets.UTF_8);
        JsonNode parsed = JSON.readTree(jsonText);
        assertFalse(parsed.get("exportedAt").asText().isBlank());
        assertEquals(13, parsed.get("count").asInt());
        assertFalse(parsed.get("truncated").asBoolean());
        assertEquals(9, parsed.get("categories").size());
        assertEquals(13, parsed.get("items").size());
        assertNoLeak(jsonText);

        AdminAuditService.Export csv = service.export("csv", null, ACTOR, null, null,
                "2035-01-01T00:00:00Z", "2035-01-01T00:00:01Z", 100);
        assertEquals(13, csv.count());
        assertFalse(csv.truncated());
        assertEquals("text/csv;charset=UTF-8", csv.contentType());
        assertEquals("cloide-audit-events.csv", csv.filename());
        String csvText = new String(csv.content(), StandardCharsets.UTF_8);
        String[] csvLines = csvText.split("\n");
        assertEquals(14, csvLines.length);
        assertEquals("event_id,category,action,actor_id,actor_type,project_id,server_id,"
                + "target_type,target_id,summary,occurred_at", csvLines[0]);
        assertTrue(csvText.contains(RELEASE_ID));
        assertTrue(csvText.contains("2035-01-01T00:00:00.123456Z"));
        assertNoLeak(csvText);
    }

    private void assertNoLeak(String text) {
        for (String forbidden : List.of(SENSITIVE_SHA, "MYSQL_EVIDENCE_SECRET",
                REQUIREMENT_DETAIL, SIGN_COMMENT, MANUAL, "api_key_sha256", "evidence_json",
                "requirement_detail", "sign_comment")) {
            assertFalse(text.contains(forbidden), "sensitive value leaked: " + forbidden);
        }
    }

    private void cleanup() {
        if (jdbc == null) {
            return;
        }
        jdbc.update("DELETE FROM project_acceptance_records WHERE id IN (?,?)",
                ACCEPT_1, ACCEPT_2);
        jdbc.update("DELETE FROM release_authorizations WHERE id=?", RELEASE_ID);
        jdbc.update("DELETE FROM cluster_instance_evictions WHERE event_id=?", CLUSTER_EVENT);
        jdbc.update("DELETE FROM credential_key_reencryptions WHERE reencryption_id=?",
                CREDENTIAL_REENC);
        jdbc.update("DELETE FROM database_credential_rotations WHERE rotation_id=?", DB_ROTATION);
        jdbc.update("DELETE FROM github_app_credential_checks WHERE check_id=?", GITHUB_CHECK);
        jdbc.update("DELETE FROM project_model_gateway_key_rotations WHERE id IN (?,?)",
                GATEWAY_ID_1, GATEWAY_ID_2);
        jdbc.update("DELETE FROM agent_token_audit_events WHERE event_id IN (?,?)",
                AGENT_EVENT_1, AGENT_EVENT_2);
        jdbc.update("DELETE FROM project_member_audit WHERE id IN (?,?)", PM_ID_1, PM_ID_2);
    }

    private void seedAllNineTables() {
        jdbc.update("""
                INSERT INTO project_member_audit
                  (id, project_id, user_id, actor_id, actor_type, action, from_role, to_role,
                   detail, created_at)
                VALUES (?,?,?,?,'user','grant',NULL,'owner','mysql-team',?),
                       (?,?,?,?,'oidc','revoke','owner',NULL,NULL,?)
                """, PM_ID_1, PROJECT, TARGET_USER, ACTOR, TIE,
                PM_ID_2, PROJECT, TARGET_USER, ACTOR, TIE);
        jdbc.update("""
                INSERT INTO agent_token_audit_events
                  (event_id, server_id, action, actor_id, created_at)
                VALUES (?,?,?,?,?),(?,?,?,?,?)
                """, AGENT_EVENT_1, SERVER, "register", ACTOR, TIE,
                AGENT_EVENT_2, SERVER, "rotate", ACTOR, TIE);
        jdbc.update("""
                INSERT INTO project_model_gateway_key_rotations
                  (id, project_id, request_id, rotated_by, previous_version, version,
                   api_key_sha256, api_key_masked, rotated_at)
                VALUES (?,?,?,?,?,?,?,?,?),(?,?,?,?,?,?,?,?,?)
                """, GATEWAY_ID_1, PROJECT, "91005000-0000-0000-0000-000000000101", ACTOR,
                1, 2, SENSITIVE_SHA, "sk-mysql-1", TIE,
                GATEWAY_ID_2, PROJECT, "91005000-0000-0000-0000-000000000102", ACTOR,
                2, 3, SENSITIVE_SHA, "sk-mysql-2", TIE);
        jdbc.update("""
                INSERT INTO github_app_credential_checks
                  (check_id, actor_id, request_id, app_configured, private_key_readable,
                   private_key_fingerprint, webhook_secret_ready, webhook_secret_sources,
                   checked_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, GITHUB_CHECK, ACTOR, "91005000-0000-0000-0000-000000000103", 1, 1,
                "mysql-fingerprint", 1, "config,file", TIE);
        jdbc.update("""
                INSERT INTO database_credential_rotations
                  (rotation_id, actor_id, request_id, changed, rotated_at)
                VALUES (?,?,?,?,?)
                """, DB_ROTATION, ACTOR, "91005000-0000-0000-0000-000000000104", 1, TIE);
        jdbc.update("""
                INSERT INTO credential_key_reencryptions
                  (reencryption_id, actor_id, request_id, target_key_id, servers_reencrypted,
                   ai_configs_reencrypted, model_gateways_reencrypted, bootstrap_reencrypted,
                   already_current, executed_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, CREDENTIAL_REENC, ACTOR, "91005000-0000-0000-0000-000000000105",
                "v2", 1, 2, 3, 4, 5, TIE);
        jdbc.update("""
                INSERT INTO cluster_instance_evictions
                  (event_id, instance_id, actor_id, request_id, removed_owners, removed_leases,
                   created_at)
                VALUES (?,?,?,?,?,?,?)
                """, CLUSTER_EVENT, CLUSTER_INSTANCE, ACTOR,
                "91005000-0000-0000-0000-000000000106", 2, 3, TIE);
        jdbc.update("""
                INSERT INTO release_authorizations
                  (id, request_id, project_id, environment, service, server_id, artifact_id,
                   config_version_id, migration_phase, delivery, expires_at, approved_by,
                   created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, RELEASE_ID, "91005000-0000-0000-0000-000000000107", PROJECT, "prod",
                "api", SERVER, "art-mysql", null, "none", "http",
                LocalDateTime.of(2035, 1, 2, 0, 0), ACTOR, TIE);
        jdbc.update("""
                INSERT INTO project_acceptance_records
                  (id, project_id, request_id, request_sha, created_by, merge_run_id,
                   requirement_title, requirement_detail, manual_interventions, status,
                   signed_by, signed_at, sign_comment, evidence_json, evidence_sha256,
                   created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?),
                       (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, ACCEPT_1, PROJECT, "91005000-0000-0000-0000-000000000108",
                "c".repeat(64), ACTOR, "91005000-0000-0000-0000-000000000109",
                "MySQL acceptance", REQUIREMENT_DETAIL, MANUAL, "open",
                null, null, SIGN_COMMENT, EVIDENCE_JSON, null, TIE,
                ACCEPT_2, PROJECT, "91005000-0000-0000-0000-00000000010a",
                "d".repeat(64), ACTOR, "91005000-0000-0000-0000-00000000010b",
                "MySQL accepted", REQUIREMENT_DETAIL, MANUAL, "accepted",
                ACTOR, TIE, SIGN_COMMENT, EVIDENCE_JSON, "e".repeat(64), TIE);
    }

    static final class TargetDatabaseGuard
            implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            if (!"true".equalsIgnoreCase(System.getenv("RUN_MYSQL_VALIDATION_TESTS"))) {
                throw new IllegalStateException(
                        "MySQL validation requires RUN_MYSQL_VALIDATION_TESTS=true");
            }
            String host = System.getenv("DB_HOST");
            String database = System.getenv("DB_NAME");
            if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                throw new IllegalStateException("MySQL validation requires a local DB_HOST");
            }
            if (database == null || database.isBlank() || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException(
                        "MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
