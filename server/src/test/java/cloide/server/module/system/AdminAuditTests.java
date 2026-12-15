package cloide.server.module.system;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.GlobalExceptionHandler;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * H2 加载九张审计表的真实 V* 迁移脚本，经 MockMvc 验证统一检索、游标分页与三种导出。
 */
class AdminAuditTests {

    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-12-16T00:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ACTOR = "7";
    private static final String TIE_TIME = "2026-12-15T10:00:00.123456";

    private static final String SENSITIVE_SHA = "f1e2d3c4b5a697887766554433221100"
            + "f1e2d3c4b5a697887766554433221100";
    private static final String EVIDENCE_JSON = "{\"secret\":\"EVIDENCE_SECRET_JSON_TOKEN\"}";
    private static final String REQUIREMENT_DETAIL = "REQUIREMENT_SECRET_DETAIL";
    private static final String SIGN_COMMENT = "SIGN_SECRET_COMMENT";
    private static final String MANUAL = "MANUAL_SECRET_INTERVENTION";
    private static final List<String> FORBIDDEN_VALUES = List.of(
            SENSITIVE_SHA, "EVIDENCE_SECRET_JSON_TOKEN", REQUIREMENT_DETAIL, SIGN_COMMENT, MANUAL,
            "api_key_sha256", "evidence_json", "requirement_detail", "sign_comment");

    private static final String AGENT_REGISTER = "11111111-1111-1111-1111-111111111101";
    private static final String AGENT_ROTATE = "11111111-1111-1111-1111-111111111102";
    private static final String GITHUB_CHECK = "22222222-2222-2222-2222-222222222201";
    private static final String DB_ROTATION = "22222222-2222-2222-2222-222222222202";
    private static final String CREDENTIAL_REENC = "22222222-2222-2222-2222-222222222203";
    private static final String CLUSTER_EVENT = "22222222-2222-2222-2222-222222222204";
    private static final String CLUSTER_INSTANCE = "22222222-2222-2222-2222-222222222222";
    private static final String RELEASE_ID = "22222222-2222-2222-2222-222222222205";
    private static final String ACCEPT_OPEN = "22222222-2222-2222-2222-222222222206";
    private static final String ACCEPT_ACCEPTED = "22222222-2222-2222-2222-222222222207";

    private JdbcTemplate jdbc;
    private AdminAuditService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V60__project_acceptance_records.sql"),
                new ClassPathResource("db/migration/V86__release_authorizations.sql"),
                new ClassPathResource("db/migration/V91__project_member_audit.sql"),
                new ClassPathResource("db/migration/V96__model_gateway_key_rotations.sql"),
                new ClassPathResource("db/migration/V98__github_app_credential_checks.sql"),
                new ClassPathResource("db/migration/V102__database_credential_rotations.sql"),
                new ClassPathResource("db/migration/V106__agent_token_audit_events.sql"),
                new ClassPathResource("db/migration/V41__browser_workspaces.sql"),
                new ClassPathResource("db/migration/V107__cluster_instances.sql"),
                new ClassPathResource("db/migration/V108__cluster_instance_evictions.sql"),
                new ClassPathResource("db/migration/V114__workspace_cluster_routing.sql"),
                new ClassPathResource("db/migration/V110__credential_key_reencryptions.sql"))
                .execute(db);
        service = new AdminAuditService(jdbc, new ProjectAccess(jdbc), CLOCK);
        mvc = MockMvcBuilders.standaloneSetup(new AdminAuditController(service))
                .setControllerAdvice(new GlobalExceptionHandler(60L))
                .build();
    }

    @AfterEach
    void close() {
        SecurityContextHolder.clearContext();
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void aggregatesAllNineTablesInDeterministicOrderWithoutSensitiveFields() throws Exception {
        seedNineTables();
        loginAdmin();

        MvcResult result = mvc.perform(get("/api/admin/audit-events"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items", hasSize(11)))
                .andExpect(jsonPath("$.data.hasMore").value(false))
                .andExpect(jsonPath("$.data.nextCursor").value(nullValue()))
                .andExpect(jsonPath("$.data.categories", contains(
                        "acceptance", "agent_token", "cluster_eviction", "credential_key",
                        "database_credential", "github_app_credential", "model_gateway_key",
                        "project_member", "release_authorization")))
                .andExpect(jsonPath("$.data.items[*].category", contains(
                        "acceptance", "acceptance", "release_authorization", "cluster_eviction",
                        "credential_key", "database_credential", "github_app_credential",
                        "model_gateway_key", "agent_token", "agent_token", "project_member")))
                .andExpect(jsonPath("$.data.items[0].eventId").value(ACCEPT_OPEN))
                .andExpect(jsonPath("$.data.items[0].action").value("open"))
                .andExpect(jsonPath("$.data.items[0].actorId").value(7))
                .andExpect(jsonPath("$.data.items[0].summary")
                        .value("status=open evidenceSha256=none"))
                .andExpect(jsonPath("$.data.items[0].occurredAt")
                        .value("2026-12-15T10:00:08Z"))
                .andExpect(jsonPath("$.data.items[1].eventId").value(ACCEPT_ACCEPTED))
                .andExpect(jsonPath("$.data.items[1].action").value("accepted"))
                .andExpect(jsonPath("$.data.items[1].actorId").value(9))
                .andExpect(jsonPath("$.data.items[1].targetType").value("acceptance_record"))
                .andExpect(jsonPath("$.data.items[1].targetId").value("merge-run-accepted"))
                .andExpect(jsonPath("$.data.items[1].summary")
                        .value("status=accepted evidenceSha256=" + "e".repeat(64)))
                .andExpect(jsonPath("$.data.items[1].occurredAt")
                        .value("2026-12-15T10:00:07Z"))
                .andExpect(jsonPath("$.data.items[2].eventId").value(RELEASE_ID))
                .andExpect(jsonPath("$.data.items[2].action").value("authorize"))
                .andExpect(jsonPath("$.data.items[2].projectId").value(100))
                .andExpect(jsonPath("$.data.items[2].serverId").value(200))
                .andExpect(jsonPath("$.data.items[2].targetType").value("release"))
                .andExpect(jsonPath("$.data.items[2].targetId").value("art-1"))
                .andExpect(jsonPath("$.data.items[2].summary")
                        .value("env=prod service=api delivery=http migration=none"))
                .andExpect(jsonPath("$.data.items[3].eventId").value(CLUSTER_EVENT))
                .andExpect(jsonPath("$.data.items[3].summary")
                        .value("removedOwners=2 removedLeases=3 removedWorkspaceRoutes=4"))
                .andExpect(jsonPath("$.data.items[3].targetId").value(CLUSTER_INSTANCE))
                .andExpect(jsonPath("$.data.items[4].eventId").value(CREDENTIAL_REENC))
                .andExpect(jsonPath("$.data.items[4].targetType").value("credential_key_ring"))
                .andExpect(jsonPath("$.data.items[4].targetId").value("v2"))
                .andExpect(jsonPath("$.data.items[4].summary")
                        .value("activeKeyId=v2 servers=2 ai=1 gateways=3 bootstrap=4 "
                                + "alreadyCurrent=5"))
                .andExpect(jsonPath("$.data.items[5].eventId").value(DB_ROTATION))
                .andExpect(jsonPath("$.data.items[5].targetType").value("database_pool"))
                .andExpect(jsonPath("$.data.items[5].targetId").value("platform_db"))
                .andExpect(jsonPath("$.data.items[5].summary").value("changed=true"))
                .andExpect(jsonPath("$.data.items[6].eventId").value(GITHUB_CHECK))
                .andExpect(jsonPath("$.data.items[6].targetType").value("github_app"))
                .andExpect(jsonPath("$.data.items[6].targetId").value("github_app"))
                .andExpect(jsonPath("$.data.items[6].summary").value(
                        "configured=true keyReadable=true webhookReady=true sources=config,file "
                                + "fingerprint=none"))
                .andExpect(jsonPath("$.data.items[7].eventId")
                        .value("mg-00000000000000000020"))
                .andExpect(jsonPath("$.data.items[7].targetType").value("model_gateway"))
                .andExpect(jsonPath("$.data.items[7].targetId").value("100"))
                .andExpect(jsonPath("$.data.items[7].summary")
                        .value("version=1->2 masked=sk-test-1234"))
                .andExpect(jsonPath("$.data.items[8].eventId").value(AGENT_ROTATE))
                .andExpect(jsonPath("$.data.items[8].actorType").value("user"))
                .andExpect(jsonPath("$.data.items[8].serverId").value(200))
                .andExpect(jsonPath("$.data.items[8].summary")
                        .value("action=rotate server=200"))
                .andExpect(jsonPath("$.data.items[9].eventId").value(AGENT_REGISTER))
                .andExpect(jsonPath("$.data.items[9].actorId").value(0))
                .andExpect(jsonPath("$.data.items[9].actorType").value("system"))
                .andExpect(jsonPath("$.data.items[10].eventId")
                        .value("pm-00000000000000000010"))
                .andExpect(jsonPath("$.data.items[10].actorId").value(7))
                .andExpect(jsonPath("$.data.items[10].actorType").value("user"))
                .andExpect(jsonPath("$.data.items[10].projectId").value(100))
                .andExpect(jsonPath("$.data.items[10].targetType").value("project_member"))
                .andExpect(jsonPath("$.data.items[10].targetId").value("501"))
                .andExpect(jsonPath("$.data.items[10].summary")
                        .value("from=none to=owner detail=team-core note"))
                .andReturn();
        assertNoSensitiveLeak(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void ordersSameMicrosecondRowsByCategoryDescendingThenEventIdDescending() throws Exception {
        seedTieDataset();
        loginAdmin();
        String expectedIds = String.join("|",
                "88888888-8888-8888-8888-888888880001",
                "pm-00000000000000000003",
                "pm-00000000000000000002",
                "pm-00000000000000000001",
                "mg-00000000000000000002",
                "mg-00000000000000000001",
                "77777777-7777-7777-7777-777777770001",
                "66666666-6666-6666-6666-666666660001",
                "55555555-5555-5555-5555-555555550001",
                "44444444-4444-4444-4444-444444440001",
                "11111111-1111-1111-1111-111111111222",
                "11111111-1111-1111-1111-111111111111",
                "33333333-3333-3333-3333-333333330001");
        MvcResult result = mvc.perform(get("/api/admin/audit-events").param("limit", "200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(13)))
                .andExpect(jsonPath("$.data.hasMore").value(false))
                .andExpect(jsonPath("$.data.items[*].eventId", contains(expectedIds.split("\\|"))))
                .andReturn();
        JsonNode items = JSON.readTree(result.getResponse().getContentAsString()).at("/data/items");
        for (JsonNode item : items) {
            assertEquals("2026-12-15T10:00:00.123456Z", item.get("occurredAt").asText());
        }
    }

    @Test
    void filtersByCategoryActorProjectServerTimeAndRejectsInvalidParameters() throws Exception {
        seedNineTables();
        loginAdmin();

        mvc.perform(get("/api/admin/audit-events").param("category", "release_authorization"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.categories", contains("release_authorization")));
        mvc.perform(get("/api/admin/audit-events")
                        .param("category", "project_member, agent_token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(3)))
                .andExpect(jsonPath("$.data.categories",
                        contains("agent_token", "project_member")));
        mvc.perform(get("/api/admin/audit-events").param("category", " , , "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(11)));

        mvc.perform(get("/api/admin/audit-events").param("actorId", ACTOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(8)));
        mvc.perform(get("/api/admin/audit-events").param("actorId", "9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].eventId").value(ACCEPT_ACCEPTED));

        mvc.perform(get("/api/admin/audit-events").param("projectId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(5)))
                .andExpect(jsonPath("$.data.categories", contains(
                        "acceptance", "model_gateway_key", "project_member",
                        "release_authorization")));
        mvc.perform(get("/api/admin/audit-events").param("serverId", "200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(3)))
                .andExpect(jsonPath("$.data.categories",
                        contains("agent_token", "release_authorization")));
        mvc.perform(get("/api/admin/audit-events")
                        .param("projectId", "100").param("serverId", "200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.categories", contains("release_authorization")));
        mvc.perform(get("/api/admin/audit-events")
                        .param("category", "agent_token").param("projectId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(0)))
                .andExpect(jsonPath("$.data.categories", hasSize(0)))
                .andExpect(jsonPath("$.data.hasMore").value(false))
                .andExpect(jsonPath("$.data.nextCursor").value(nullValue()));

        mvc.perform(get("/api/admin/audit-events")
                        .param("from", "2026-12-15T18:00:03+08:00")
                        .param("to", "2026-12-15T10:00:05.000000Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(3)))
                .andExpect(jsonPath("$.data.items[*].category", contains(
                        "cluster_eviction", "credential_key", "database_credential")));

        expectBadRequest(get("/api/admin/audit-events").param("category", "unknown"));
        expectBadRequest(get("/api/admin/audit-events").param("from", "not-a-date"));
        expectBadRequest(get("/api/admin/audit-events")
                .param("from", "2026-12-15T10:00:05Z")
                .param("to", "2026-12-15T10:00:03Z"));
        expectBadRequest(get("/api/admin/audit-events").param("actorId", "0"));
        expectBadRequest(get("/api/admin/audit-events").param("projectId", "-1"));
        expectBadRequest(get("/api/admin/audit-events").param("serverId", "0"));
        expectBadRequest(get("/api/admin/audit-events").param("limit", "0"));
        expectBadRequest(get("/api/admin/audit-events").param("limit", "201"));
        expectBadRequest(get("/api/admin/audit-events/export").param("limit", "0"));
        expectBadRequest(get("/api/admin/audit-events/export").param("limit", "2001"));
    }

    @Test
    void keysetCursorPaginatesSameMicrosecondRowsWithoutDuplicatesOrGaps() throws Exception {
        seedTieDataset();
        loginAdmin();
        String expectedIds = String.join("|",
                "88888888-8888-8888-8888-888888880001",
                "pm-00000000000000000003",
                "pm-00000000000000000002",
                "pm-00000000000000000001",
                "mg-00000000000000000002",
                "mg-00000000000000000001",
                "77777777-7777-7777-7777-777777770001",
                "66666666-6666-6666-6666-666666660001",
                "55555555-5555-5555-5555-555555550001",
                "44444444-4444-4444-4444-444444440001",
                "11111111-1111-1111-1111-111111111222",
                "11111111-1111-1111-1111-111111111111",
                "33333333-3333-3333-3333-333333330001");
        List<String> expected = List.of(expectedIds.split("\\|"));
        List<String> collected = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String cursor = null;
        int pages = 0;
        boolean hasMore;
        do {
            var request = get("/api/admin/audit-events").param("limit", "2");
            if (cursor != null) {
                request.param("cursor", cursor);
            }
            MvcResult result = mvc.perform(request)
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode data = JSON.readTree(result.getResponse().getContentAsString()).get("data");
            List<String> pageIds = new ArrayList<>();
            for (JsonNode item : data.get("items")) {
                String eventId = item.get("eventId").asText();
                pageIds.add(eventId);
                assertTrue(seen.add(eventId), "duplicate event across pages: " + eventId);
                collected.add(eventId);
            }
            hasMore = data.get("hasMore").asBoolean();
            JsonNode next = data.get("nextCursor");
            if (hasMore) {
                assertTrue(pageIds.size() == 2);
                assertFalse(next.isNull());
                cursor = next.asText();
            } else {
                assertTrue(next.isNull());
                cursor = null;
            }
            pages++;
            assertTrue(pages <= 10, "cursor pagination did not converge");
        } while (hasMore);
        assertEquals(expected, collected);
        assertEquals(7, pages);

        expectBadRequest(get("/api/admin/audit-events")
                .param("cursor", encodeRaw("0")));
        expectBadRequest(get("/api/admin/audit-events").param("cursor", "not-base64!"));
        expectBadRequest(get("/api/admin/audit-events").param("cursor", ""));
        expectBadRequest(get("/api/admin/audit-events").param("cursor", "abc="));
        expectBadRequest(get("/api/admin/audit-events")
                .param("cursor", encodeRaw("123|unknown|abc")));
        expectBadRequest(get("/api/admin/audit-events")
                .param("cursor", encodeRaw("123|project_member|not-pm")));
        expectBadRequest(get("/api/admin/audit-events")
                .param("cursor", encodeRaw("123|agent_token|not-a-uuid")));
    }

    @Test
    void defaultLimitIsFiftyForSearchAndFiveHundredForExport() throws Exception {
        for (int i = 0; i < 55; i++) {
            insertProjectMember(1000L + i, 300L, 400L + i, 7L, "user", "grant",
                    null, "viewer", null,
                    LocalDateTime.of(2026, 12, 15, 9, 0, 0).plusSeconds(i).toString());
        }
        loginAdmin();
        mvc.perform(get("/api/admin/audit-events"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(50)))
                .andExpect(jsonPath("$.data.hasMore").value(true))
                .andExpect(jsonPath("$.data.nextCursor").isNotEmpty());
        mvc.perform(get("/api/admin/audit-events/export"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Audit-Export-Count", "55"))
                .andExpect(header().string("X-Audit-Export-Truncated", "false"));
    }

    @Test
    void exportsNdjsonJsonAndCsvWithHeadersFormulaProtectionAndNoSensitiveLeak()
            throws Exception {
        seedNineTables();
        seedFormulaAndQuotingRows();
        loginAdmin();

        MvcResult ndjson = mvc.perform(get("/api/admin/audit-events/export")
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type",
                        "application/x-ndjson;charset=UTF-8"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"cloide-audit-events.ndjson\""))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Audit-Export-Count", "2"))
                .andExpect(header().string("X-Audit-Export-Truncated", "true"))
                .andReturn();
        String ndjsonBody = ndjson.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(ndjsonBody.endsWith("\n"));
        String[] lines = ndjsonBody.split("\n");
        assertEquals(2, lines.length);
        for (String line : lines) {
            JsonNode node = JSON.readTree(line);
            assertTrue(node.has("eventId"));
            assertTrue(node.has("occurredAt"));
        }
        assertNoSensitiveLeak(ndjsonBody);

        MvcResult emptyNdjson = mvc.perform(get("/api/admin/audit-events/export")
                        .param("actorId", "999999"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Audit-Export-Count", "0"))
                .andExpect(header().string("X-Audit-Export-Truncated", "false"))
                .andReturn();
        assertEquals(0, emptyNdjson.getResponse().getContentAsByteArray().length);

        MvcResult json = mvc.perform(get("/api/admin/audit-events/export")
                        .param("format", "json").param("limit", "3"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type",
                        "application/json;charset=UTF-8"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"cloide-audit-events.json\""))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Audit-Export-Count", "3"))
                .andExpect(header().string("X-Audit-Export-Truncated", "true"))
                .andReturn();
        String jsonBody = json.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode jsonNode = JSON.readTree(jsonBody);
        assertEquals("2026-12-16T00:00:00Z", jsonNode.get("exportedAt").asText());
        assertEquals(3, jsonNode.get("count").asInt());
        assertTrue(jsonNode.get("truncated").asBoolean());
        assertEquals(9, jsonNode.get("categories").size());
        assertEquals(3, jsonNode.get("items").size());
        assertNoSensitiveLeak(jsonBody);

        MvcResult csv = mvc.perform(get("/api/admin/audit-events/export")
                        .param("format", "csv"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type",
                        "text/csv;charset=UTF-8"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"cloide-audit-events.csv\""))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Audit-Export-Count", "17"))
                .andExpect(header().string("X-Audit-Export-Truncated", "false"))
                .andReturn();
        String csvBody = csv.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String[] csvLines = csvBody.split("\n");
        assertEquals(18, csvLines.length);
        assertEquals("event_id,category,action,actor_id,actor_type,project_id,server_id,"
                + "target_type,target_id,summary,occurred_at", csvLines[0]);
        assertTrue(csvBody.contains("'=cmd"));
        assertTrue(csvBody.contains("'+SUM(A1)"));
        assertTrue(csvBody.contains("'@evil"));
        assertTrue(csvBody.contains("'-1"));
        assertTrue(csvBody.contains(
                "\"env=test service=api, \"\"core\"\" delivery=http migration=none\""));
        assertTrue(csvBody.contains("env=test service=line1 line2 delivery=http migration=none"));
        assertNoSensitiveLeak(csvBody);

        mvc.perform(get("/api/admin/audit-events/export")
                        .param("format", "csv").param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Audit-Export-Count", "2"))
                .andExpect(header().string("X-Audit-Export-Truncated", "true"));
        expectBadRequest(get("/api/admin/audit-events/export").param("format", "xml"));
        expectBadRequest(get("/api/admin/audit-events/export").param("category", "unknown"));
    }

    @Test
    void unauthenticatedAndNonAdminRequestsAreRejectedOnBothEndpoints() throws Exception {
        seedNineTables();

        mvc.perform(get("/api/admin/audit-events"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
        mvc.perform(get("/api/admin/audit-events/export"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));

        login("user", "approved");
        mvc.perform(get("/api/admin/audit-events"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
        mvc.perform(get("/api/admin/audit-events/export"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
    }

    private void expectBadRequest(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request)
            throws Exception {
        mvc.perform(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40002));
    }

    private void assertNoSensitiveLeak(String body) {
        for (String forbidden : FORBIDDEN_VALUES) {
            assertFalse(body.contains(forbidden), "sensitive value leaked: " + forbidden);
        }
    }

    private void loginAdmin() {
        login("admin", "approved");
    }

    private void login(String role, String review) {
        var principal = new AuthenticatedUser(1L, "auditor", role, review, null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }

    private static String encodeRaw(String payload) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    private void seedNineTables() {
        insertProjectMember(10L, 100L, 501L, 7L, "user", "grant", null, "owner",
                "team-core\nnote", "2026-12-15T10:00:00.000100");
        insertAgentToken(AGENT_REGISTER, 200L, "register", 0L,
                "2026-12-15T10:00:00.000101");
        insertAgentToken(AGENT_ROTATE, 200L, "rotate", 7L,
                "2026-12-15T10:00:00.000102");
        insertGateway(20L, 100L, 7L, 1, 2, SENSITIVE_SHA, "sk-test-1234",
                "2026-12-15T10:00:01");
        insertGithub(GITHUB_CHECK, 8L, true, true, null, true, "config,file",
                "2026-12-15T10:00:02");
        insertDatabase(DB_ROTATION, 7L, true, "2026-12-15T10:00:03");
        insertCredential(CREDENTIAL_REENC, 7L, "v2", 2, 1, 3, 4, 5,
                "2026-12-15T10:00:04");
        insertCluster(CLUSTER_EVENT, CLUSTER_INSTANCE, 7L, 2, 3, 4,
                "2026-12-15T10:00:05");
        insertRelease(RELEASE_ID, 100L, "prod", "api", 200L, "art-1", "none",
                "http", 7L, "2026-12-15T10:00:06");
        insertAcceptance(ACCEPT_OPEN, 100L, 7L, "merge-run-open", "open", null, null,
                EVIDENCE_JSON, null, REQUIREMENT_DETAIL, SIGN_COMMENT, MANUAL,
                "2026-12-15T10:00:08");
        insertAcceptance(ACCEPT_ACCEPTED, 100L, 7L, "merge-run-accepted", "accepted", 9L,
                "2026-12-15T10:00:07", EVIDENCE_JSON, "e".repeat(64), REQUIREMENT_DETAIL,
                SIGN_COMMENT, MANUAL, "2026-12-15T10:00:00.000200");
    }

    private void seedTieDataset() {
        LocalDateTime tie = LocalDateTime.parse(TIE_TIME);
        insertAcceptance("33333333-3333-3333-3333-333333330001", 100L, 7L, "merge-tie",
                "open", null, null, null, null, "detail", "comment", "manual", tie.toString());
        insertAgentToken("11111111-1111-1111-1111-111111111111", 200L, "register", 0L,
                tie.toString());
        insertAgentToken("11111111-1111-1111-1111-111111111222", 200L, "rotate", 7L,
                tie.toString());
        insertCluster("44444444-4444-4444-4444-444444440001", "ins-tie", 7L, 1, 1, 1,
                tie.toString());
        insertCredential("55555555-5555-5555-5555-555555550001", 7L, "v2", 1, 1, 1, 1, 1,
                tie.toString());
        insertDatabase("66666666-6666-6666-6666-666666660001", 7L, false, tie.toString());
        insertGithub("77777777-7777-7777-7777-777777770001", 7L, true, true, "fp-tie",
                true, "config", tie.toString());
        insertGateway(1L, 100L, 7L, 1, 2, SENSITIVE_SHA, "sk-a", tie.toString());
        insertGateway(2L, 100L, 7L, 2, 3, SENSITIVE_SHA, "sk-b", tie.toString());
        insertProjectMember(1L, 100L, 401L, 7L, "user", "grant", null, "viewer", null,
                tie.toString());
        insertProjectMember(2L, 100L, 402L, 7L, "user", "change_role", "viewer",
                "developer", null, tie.toString());
        insertProjectMember(3L, 100L, 403L, null, "oidc", "revoke", "developer", null,
                null, tie.toString());
        insertRelease("88888888-8888-8888-8888-888888880001", 100L, "test", "api", 200L,
                "art-tie", "none", "http", 7L, tie.toString());
    }

    private void seedFormulaAndQuotingRows() {
        insertRelease(UUID.randomUUID().toString(), 100L, "test", "api", 200L, "=cmd",
                "none", "http", 7L, "2026-12-15T10:00:10");
        insertRelease(UUID.randomUUID().toString(), 100L, "test", "api", 200L,
                "+SUM(A1)", "none", "http", 7L, "2026-12-15T10:00:11");
        insertRelease(UUID.randomUUID().toString(), 100L, "test", "api, \"core\"", 200L,
                "art-quote", "none", "http", 7L, "2026-12-15T10:00:12");
        insertRelease(UUID.randomUUID().toString(), 100L, "test", "line1\nline2", 200L,
                "art-newline", "none", "http", 7L, "2026-12-15T10:00:13");
        insertRelease(UUID.randomUUID().toString(), 100L, "test", "api", 200L, "@evil",
                "none", "http", 7L, "2026-12-15T10:00:14");
        insertCluster(UUID.randomUUID().toString(), "-1", 7L, 0, 0, 0,
                "2026-12-15T10:00:15");
    }

    private void insertProjectMember(long id, long projectId, long userId, Long actorId,
            String actorType, String action, String fromRole, String toRole, String detail,
            String at) {
        jdbc.update("""
                INSERT INTO project_member_audit
                  (id, project_id, user_id, actor_id, actor_type, action, from_role, to_role,
                   detail, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, id, projectId, userId, actorId, actorType, action, fromRole, toRole,
                detail, LocalDateTime.parse(at));
    }

    private void insertAgentToken(String eventId, long serverId, String action, Long actorId,
            String at) {
        jdbc.update("""
                INSERT INTO agent_token_audit_events
                  (event_id, server_id, action, actor_id, created_at)
                VALUES (?,?,?,?,?)
                """, eventId, serverId, action, actorId, LocalDateTime.parse(at));
    }

    private void insertGateway(long id, long projectId, long rotatedBy, int previousVersion,
            int version, String sha, String masked, String at) {
        jdbc.update("""
                INSERT INTO project_model_gateway_key_rotations
                  (id, project_id, request_id, rotated_by, previous_version, version,
                   api_key_sha256, api_key_masked, rotated_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, id, projectId, UUID.randomUUID().toString(), rotatedBy, previousVersion,
                version, sha, masked, LocalDateTime.parse(at));
    }

    private void insertGithub(String checkId, long actorId, boolean configured,
            boolean readable, String fingerprint, boolean ready, String sources, String at) {
        jdbc.update("""
                INSERT INTO github_app_credential_checks
                  (check_id, actor_id, request_id, app_configured, private_key_readable,
                   private_key_fingerprint, webhook_secret_ready, webhook_secret_sources,
                   checked_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, checkId, actorId, UUID.randomUUID().toString(), configured ? 1 : 0,
                readable ? 1 : 0, fingerprint, ready ? 1 : 0, sources, LocalDateTime.parse(at));
    }

    private void insertDatabase(String rotationId, long actorId, boolean changed, String at) {
        jdbc.update("""
                INSERT INTO database_credential_rotations
                  (rotation_id, actor_id, request_id, changed, rotated_at)
                VALUES (?,?,?,?,?)
                """, rotationId, actorId, UUID.randomUUID().toString(), changed ? 1 : 0,
                LocalDateTime.parse(at));
    }

    private void insertCredential(String reencId, long actorId, String targetKeyId,
            long servers, long ai, long gateways, long bootstrap, long alreadyCurrent,
            String at) {
        jdbc.update("""
                INSERT INTO credential_key_reencryptions
                  (reencryption_id, actor_id, request_id, target_key_id, servers_reencrypted,
                   ai_configs_reencrypted, model_gateways_reencrypted, bootstrap_reencrypted,
                   already_current, executed_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, reencId, actorId, UUID.randomUUID().toString(), targetKeyId, servers, ai,
                gateways, bootstrap, alreadyCurrent, LocalDateTime.parse(at));
    }

    private void insertCluster(String eventId, String instanceId, long actorId,
            long removedOwners, long removedLeases, long removedWorkspaceRoutes, String at) {
        jdbc.update("""
                INSERT INTO cluster_instance_evictions
                  (event_id, instance_id, actor_id, request_id, removed_owners, removed_leases,
                   removed_workspace_routes, created_at)
                VALUES (?,?,?,?,?,?,?,?)
                """, eventId, instanceId, actorId, UUID.randomUUID().toString(), removedOwners,
                removedLeases, removedWorkspaceRoutes, LocalDateTime.parse(at));
    }

    private void insertRelease(String id, long projectId, String environment, String service,
            long serverId, String artifactId, String migrationPhase, String delivery,
            long approvedBy, String at) {
        jdbc.update("""
                INSERT INTO release_authorizations
                  (id, request_id, project_id, environment, service, server_id, artifact_id,
                   config_version_id, migration_phase, delivery, expires_at, approved_by,
                   created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, UUID.randomUUID().toString(), projectId, environment, service, serverId,
                artifactId, null, migrationPhase, delivery,
                LocalDateTime.of(2026, 12, 16, 23, 59, 59), approvedBy, LocalDateTime.parse(at));
    }

    private void insertAcceptance(String id, long projectId, long createdBy, String mergeRunId,
            String status, Long signedBy, String signedAt, String evidenceJson,
            String evidenceSha, String requirementDetail, String signComment,
            String manualInterventions, String createdAt) {
        jdbc.update("""
                INSERT INTO project_acceptance_records
                  (id, project_id, request_id, request_sha, created_by, merge_run_id,
                   requirement_title, requirement_detail, manual_interventions, status,
                   signed_by, signed_at, sign_comment, evidence_json, evidence_sha256,
                   created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, projectId, UUID.randomUUID().toString(), "b".repeat(64), createdBy,
                mergeRunId, "Order acceptance", requirementDetail, manualInterventions, status,
                signedBy, signedAt == null ? null : LocalDateTime.parse(signedAt), signComment,
                evidenceJson, evidenceSha, LocalDateTime.parse(createdAt));
    }
}
