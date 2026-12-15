package cloide.server.module.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.GlobalExceptionHandler;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.project.service.ProjectService;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.module.system.AdminAuditService;
import cloide.server.module.system.ClusterInstanceController;
import cloide.server.module.system.ClusterInstanceIdentity;
import cloide.server.module.system.ClusterInstanceRegistry;
import cloide.server.module.system.RecoveryLedgerController;
import cloide.server.module.system.RecoveryLedgerService;
import cloide.server.module.workspace.controller.WorkspaceController;
import cloide.server.module.workspace.controller.WorkspaceGatewayController;
import cloide.server.module.workspace.service.WorkspaceService;
import cloide.server.security.AuthenticatedUser;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;

@SpringJUnitConfig(WorkspaceClusterRoutingTests.Config.class)
@Transactional
class WorkspaceClusterRoutingTests {
    private static final String KEY = "01234567890123456789012345678901";
    private static final String DOMAIN = "ide.example.test";
    private static final String CONSOLE = "https://console.example.test";
    private static final String HOST = "orders." + DOMAIN;
    private static final long PROJECT = 50L;
    private static final long NODE = 13L;
    private static final long OWNER = 2L;
    private static final long PROJECT_OWNER = 3L;
    private static final Instant BASE = Instant.parse("2026-12-16T10:00:00Z");
    private static final String WORKSPACES = "/api/projects/50/workspaces";

    @Configuration
    @EnableTransactionManagement
    @Import({ProjectAccess.class, ProjectService.class, SourceBaselineService.class, SourceSyncStore.class})
    static class Config {
        static final ClusterInstanceIdentity IDENTITY_A = new ClusterInstanceIdentity();
        static final ClusterInstanceIdentity IDENTITY_B = new ClusterInstanceIdentity();

        @Bean(destroyMethod = "shutdown")
        DataSource dataSource() {
            EmbeddedDatabase db = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2)
                    .generateUniqueName(true).build();
            var jdbc = new JdbcTemplate(db);
            jdbc.execute("SET MODE MySQL");
            jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20))");
            jdbc.execute("""
                    CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT, agent_token_hash VARCHAR(255),
                        agent_token_revoked_at DATETIME)
                    """);
            jdbc.execute("""
                    CREATE TABLE flyway_schema_history(installed_rank INT PRIMARY KEY, version VARCHAR(50),
                        installed_on DATETIME, success INT NOT NULL)
                    """);
            new ResourceDatabasePopulator(
                    new ClassPathResource("db/migration/V38__project_members_environments_and_nodes.sql"),
                    new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                    new ClassPathResource("db/migration/V41__browser_workspaces.sql"),
                    new ClassPathResource("db/migration/V42__project_artifacts_and_releases.sql"),
                    new ClassPathResource("db/migration/V43__project_coding_tasks.sql"),
                    new ClassPathResource("db/migration/V94__coding_approval_expiry.sql"),
                    new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                    new ClassPathResource("db/migration/V46__workspace_runtime.sql"),
                    new ClassPathResource("db/migration/V47__node_connection_ownership.sql"),
                    new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                    new ClassPathResource("db/migration/V53__source_syncs.sql"),
                    new ClassPathResource("db/migration/V56__workspace_snapshot_baselines.sql"),
                    new ClassPathResource("db/migration/V57__middleware_operations.sql"),
                    new ClassPathResource("db/migration/V58__merge_build_runs.sql"),
                    new ClassPathResource("db/migration/V65__workspace_tracked_diff.sql"),
                    new ClassPathResource("db/migration/V67__workspace_untracked_sizes.sql"),
                    new ClassPathResource("db/migration/V75__node_dispatch_leases.sql"),
                    new ClassPathResource("db/migration/V79__project_connection_checks.sql"),
                    new ClassPathResource("db/migration/V84__release_delivery.sql"),
                    new ClassPathResource("db/migration/V87__server_drains.sql"),
                    new ClassPathResource("db/migration/V91__project_member_audit.sql"),
                    new ClassPathResource("db/migration/V100__recovery_connection_check_index.sql"),
                    new ClassPathResource("db/migration/V104__project_connection_auth_checks.sql"),
                    new ClassPathResource("db/migration/V105__recovery_auth_check_index.sql"),
                    new ClassPathResource("db/migration/V107__cluster_instances.sql"),
                    new ClassPathResource("db/migration/V108__cluster_instance_evictions.sql"),
                    new ClassPathResource("db/migration/V114__workspace_cluster_routing.sql")).execute(db);
            return db;
        }

        @Bean JdbcTemplate jdbcTemplate(DataSource db) { return new JdbcTemplate(db); }
        @Bean DataSourceTransactionManager transactionManager(DataSource db) {
            return new DataSourceTransactionManager(db);
        }
        @Bean MutableClock clock() { return new MutableClock(BASE); }
        @Bean WorkspaceService workspaces(JdbcTemplate jdbc, ProjectAccess access, MutableClock clock,
                SourceBaselineService baselines) {
            return new WorkspaceService(jdbc, access, clock, DOMAIN, CONSOLE, KEY, false, baselines,
                    IDENTITY_A);
        }
        @Bean WorkspaceController workspaceController(WorkspaceService workspaces) {
            return new WorkspaceController(workspaces);
        }
        @Bean WorkspaceGatewayController gatewayController(WorkspaceService workspaces) {
            return new WorkspaceGatewayController(workspaces);
        }
        @Bean ClusterInstanceRegistry clusterRegistry(JdbcTemplate jdbc, MutableClock clock,
                ProjectAccess access) {
            return new ClusterInstanceRegistry(IDENTITY_B, jdbc, clock, access);
        }
        @Bean ClusterInstanceController clusterController(ClusterInstanceRegistry registry,
                WorkspaceService workspaces) {
            return new ClusterInstanceController(registry, workspaces);
        }
        @Bean RecoveryLedgerService ledger(JdbcTemplate jdbc, ProjectAccess access, MutableClock clock) {
            return new RecoveryLedgerService(jdbc, access, false, clock);
        }
        @Bean RecoveryLedgerController ledgerController(RecoveryLedgerService ledger) {
            return new RecoveryLedgerController(ledger);
        }
        @Bean AdminAuditService audit(JdbcTemplate jdbc, ProjectAccess access, MutableClock clock) {
            return new AdminAuditService(jdbc, access, clock);
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClock clock;
    @Autowired ProjectAccess access;
    @Autowired ProjectService projects;
    @Autowired WorkspaceService workspaces;
    @Autowired WorkspaceController workspaceController;
    @Autowired WorkspaceGatewayController gatewayController;
    @Autowired ClusterInstanceController clusterController;
    @Autowired RecoveryLedgerController ledgerController;
    @Autowired AdminAuditService auditService;
    MockMvc mvc;
    WorkspaceService instanceB;

    @BeforeEach
    void open() {
        clock.set(BASE);
        mvc = MockMvcBuilders.standaloneSetup(workspaceController, gatewayController, clusterController,
                ledgerController).setControllerAdvice(new GlobalExceptionHandler(60L)).build();
        instanceB = new WorkspaceService(jdbc, access, clock, DOMAIN, CONSOLE, KEY, false,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), Config.IDENTITY_B);
        jdbc.update("""
                INSERT INTO users VALUES (1,'admin','approved'),(2,'user','approved'),
                  (3,'user','approved'),(4,'user','approved')
                """);
        jdbc.update("INSERT INTO servers(id,deleted) VALUES (13,0)");
        jdbc.update("INSERT INTO projects(id,name) VALUES (50,'orders')");
        jdbc.update("INSERT INTO project_environments(project_id,environment) VALUES (50,'dev'),(50,'test'),(50,'prod')");
        jdbc.update("INSERT INTO project_members VALUES (50,2,'developer'),(50,3,'owner')");
        jdbc.update("INSERT INTO project_nodes VALUES (13,50,'dev')");
        // 注册表 Bean 的 @PostConstruct 会在测试事务外登记本机实例；先清掉再按场景插入心跳。
        jdbc.update("DELETE FROM cluster_instances WHERE instance_id IN (?,?)",
                Config.IDENTITY_A.id(), Config.IDENTITY_B.id());
        jdbc.update("""
                INSERT INTO flyway_schema_history(installed_rank,version,installed_on,success)
                VALUES (1,'114','2026-12-16 09:00:00',1)
                """);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void routeOwnershipExpiresWithInstanceAndEvictionCleansRouteBeforeTakeover() throws Exception {
        String id = registerWorkspace("orders");
        registerInstance(Config.IDENTITY_A.id(), BASE);
        login(OWNER);
        String ticket = issueTicket(id);
        Cookie cookie = exchange(ticket, Config.IDENTITY_A.id());
        String session = cookie.getValue();
        assertEquals(Config.IDENTITY_A.id(), routeInstance(id));
        assertEquals(0L, revocationEpoch(id));

        var route = workspaces.resolveRoute(HOST);
        assertEquals(Config.IDENTITY_A.id(), route.instanceId());
        assertTrue(route.ownerLive());
        assertEquals(0L, route.revocationEpoch());
        assertThat(route.routedAt()).isEqualTo("2026-12-16T10:00:00Z");
        assertThat(route.heartbeatAt()).isEqualTo("2026-12-16T10:00:00Z");

        MvcResult routeResponse = mvc.perform(get("/api/workspace-gateway/route")
                        .header("X-Cloide-Gateway-Key", KEY).header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.workspaceId").value(id))
                .andExpect(jsonPath("$.data.instanceId").value(Config.IDENTITY_A.id()))
                .andExpect(jsonPath("$.data.ownerLive").value(true))
                .andReturn();
        String routeBody = routeResponse.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertNoSecrets(routeBody, ticket, session);

        login(1);
        MvcResult adminRoutes = mvc.perform(get("/api/admin/cluster/workspace-routes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].instanceId").value(Config.IDENTITY_A.id()))
                .andExpect(jsonPath("$.data[0].ownerLive").value(true))
                .andReturn();
        String adminRoutesBody = adminRoutes.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertNoSecrets(adminRoutesBody, ticket, session);

        clock.set(BASE.plusSeconds(60));
        route = workspaces.resolveRoute(HOST);
        assertEquals(Config.IDENTITY_A.id(), route.instanceId());
        assertFalse(route.ownerLive());
        MvcResult expiredRoute = mvc.perform(get("/api/workspace-gateway/route")
                        .header("X-Cloide-Gateway-Key", KEY).header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ownerLive").value(false))
                .andReturn();
        assertNoSecrets(expiredRoute.getResponse().getContentAsString(StandardCharsets.UTF_8), ticket, session);

        MvcResult evicted = mvc.perform(post("/api/admin/cluster/instances/" + Config.IDENTITY_A.id() + "/evict")
                        .contentType("application/json")
                        .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.instanceId").value(Config.IDENTITY_A.id()))
                .andExpect(jsonPath("$.data.removedOwners").value(0))
                .andExpect(jsonPath("$.data.removedLeases").value(0))
                .andExpect(jsonPath("$.data.removedWorkspaceRoutes").value(1))
                .andReturn();
        String evictionBody = evicted.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertNoSecrets(evictionBody, ticket, session);
        assertEquals(0, routeCount(id));
        var audit = auditService.search("cluster_eviction", null, null, null, null, null, 50, null);
        assertEquals(1, audit.items().size());
        assertThat(audit.items().getFirst().summary())
                .isEqualTo("removedOwners=0 removedLeases=0 removedWorkspaceRoutes=1");
        assertNoSecrets(audit.items().getFirst().summary(), ticket, session);

        Instant takeover = clock.instant();
        registerInstance(Config.IDENTITY_B.id(), takeover);
        login(OWNER);
        String takeoverTicket = issueTicket(id);
        String takeoverSession = instanceB.exchange(HOST, CONSOLE, takeoverTicket);
        instanceB.authorize(HOST, takeoverSession);
        assertEquals(Config.IDENTITY_B.id(), routeInstance(id));
        assertEquals(0L, revocationEpoch(id));
        assertTrue(instanceB.resolveRoute(HOST).ownerLive());
        MvcResult takeoverRoute = mvc.perform(get("/api/workspace-gateway/route")
                        .header("X-Cloide-Gateway-Key", KEY).header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.instanceId").value(Config.IDENTITY_B.id()))
                .andExpect(jsonPath("$.data.ownerLive").value(true))
                .andReturn();
        assertNoSecrets(takeoverRoute.getResponse().getContentAsString(StandardCharsets.UTF_8),
                takeoverTicket, takeoverSession);
    }

    @Test
    void memberRevocationOnInstanceAImmediatelyStopsInstanceB() throws Exception {
        Bound bound = bindOnInstanceB();
        login(PROJECT_OWNER);
        projects.removeMember(PROJECT, OWNER);
        assertRevoked(bound.id(), 1L);
        assertUnauthorized(() -> instanceB.authorize(HOST, bound.session()));
        assertBusinessError(ErrorCode.FORBIDDEN, () -> instanceB.resolveRoute(HOST));
        mvc.perform(get("/api/workspace-gateway/route")
                        .header("X-Cloide-Gateway-Key", KEY).header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isForbidden());
    }

    @Test
    void nodeUnassignmentOnInstanceAImmediatelyStopsInstanceB() throws Exception {
        Bound bound = bindOnInstanceB();
        login(1);
        projects.unassign(PROJECT, "dev", NODE);
        assertRevoked(bound.id(), 1L);
        assertUnauthorized(() -> instanceB.authorize(HOST, bound.session()));
        assertBusinessError(ErrorCode.FORBIDDEN, () -> instanceB.resolveRoute(HOST));
        login(1);
        mvc.perform(get("/api/workspace-gateway/route")
                        .header("X-Cloide-Gateway-Key", KEY).header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isForbidden());
    }

    @Test
    void disableOnInstanceAImmediatelyStopsInstanceB() throws Exception {
        Bound bound = bindOnInstanceB();
        login(1);
        mvc.perform(delete(WORKSPACES + "/" + bound.id())).andExpect(status().isOk());
        assertRevoked(bound.id(), 1L);
        assertUnauthorized(() -> instanceB.authorize(HOST, bound.session()));
        assertBusinessError(ErrorCode.RESOURCE_NOT_FOUND, () -> instanceB.resolveRoute(HOST));
        mvc.perform(get("/api/workspace-gateway/route")
                        .header("X-Cloide-Gateway-Key", KEY).header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isNotFound());
    }

    @Test
    void sleepOnInstanceAImmediatelyStopsInstanceB() throws Exception {
        Bound bound = bindOnInstanceB();
        jdbc.update("UPDATE workspaces SET managed=TRUE,desired_state='running' WHERE id=?", bound.id());
        login(OWNER);
        mvc.perform(post(WORKSPACES + "/" + bound.id() + "/sleep")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.desired").value("sleeping"));
        assertRevoked(bound.id(), 1L);
        assertUnauthorized(() -> instanceB.authorize(HOST, bound.session()));
        var route = instanceB.resolveRoute(HOST);
        assertNull(route.instanceId());
        assertFalse(route.ownerLive());
        assertEquals(1L, route.revocationEpoch());
    }

    @Test
    void gatewayRouteKeyAdminRoleAndRecoveryLedgerExposeOnlyNonSensitiveViews() throws Exception {
        Bound bound = bindOnInstanceB();
        login(1);
        mvc.perform(get("/api/workspace-gateway/route").header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/workspace-gateway/route")
                        .header("X-Cloide-Gateway-Key", "wrong-key").header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isUnauthorized());
        MvcResult routeResponse = mvc.perform(get("/api/workspace-gateway/route")
                        .header("X-Cloide-Gateway-Key", KEY).header("X-Cloide-Workspace-Host", HOST))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.workspaceId").value(bound.id()))
                .andExpect(jsonPath("$.data.instanceId").value(Config.IDENTITY_B.id()))
                .andExpect(jsonPath("$.data.ownerLive").value(true))
                .andExpect(jsonPath("$.data.hostname").value(HOST))
                .andReturn();
        String routeBody = routeResponse.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertNoSecrets(routeBody, bound.ticket(), bound.session());
        assertFalse(routeBody.contains("tokenHash"));
        assertFalse(routeBody.contains("session"));

        login(OWNER);
        mvc.perform(get("/api/admin/cluster/workspace-routes")).andExpect(status().isForbidden());
        login(1);
        MvcResult adminRoutes = mvc.perform(get("/api/admin/cluster/workspace-routes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].workspaceId").value(bound.id()))
                .andExpect(jsonPath("$.data[0].instanceId").value(Config.IDENTITY_B.id()))
                .andExpect(jsonPath("$.data[0].ownerLive").value(true))
                .andReturn();
        assertNoSecrets(adminRoutes.getResponse().getContentAsString(StandardCharsets.UTF_8),
                bound.ticket(), bound.session());

        MvcResult ledger = mvc.perform(get("/api/system/recovery-ledger"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workspaceRoutes.total").value(1))
                .andExpect(jsonPath("$.data.workspaceRoutes.truncated").value(false))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].workspaceId").value(bound.id()))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].projectId").value(PROJECT))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].serverId").value(NODE))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].instanceId").value(Config.IDENTITY_B.id()))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].revocationEpoch").value(0))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].heartbeatAt")
                        .value("2026-12-16T10:00:00Z"))
                .andReturn();
        String ledgerBody = ledger.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertNoSecrets(ledgerBody, bound.ticket(), bound.session());
        assertFalse(ledgerBody.contains(HOST));
        assertFalse(ledgerBody.contains("hostname"));
    }

    private Bound bindOnInstanceB() throws Exception {
        String id = registerWorkspace("orders");
        registerInstance(Config.IDENTITY_A.id(), BASE);
        registerInstance(Config.IDENTITY_B.id(), BASE);
        login(OWNER);
        String ticket = issueTicket(id);
        String session = instanceB.exchange(HOST, CONSOLE, ticket);
        instanceB.authorize(HOST, session);
        assertEquals(Config.IDENTITY_B.id(), routeInstance(id));
        assertEquals(0L, revocationEpoch(id));
        assertEquals(1, credentialCount(id));
        assertTrue(instanceB.resolveRoute(HOST).ownerLive());
        return new Bound(id, ticket, session);
    }

    private void assertRevoked(String workspaceId, long expectedEpoch) {
        assertEquals(expectedEpoch, revocationEpoch(workspaceId));
        assertEquals(0, routeCount(workspaceId));
        assertEquals(0, credentialCount(workspaceId));
    }

    private static void assertUnauthorized(org.junit.jupiter.api.function.Executable action) {
        assertBusinessError(ErrorCode.UNAUTHORIZED, action);
    }

    private static void assertBusinessError(ErrorCode expected, org.junit.jupiter.api.function.Executable action) {
        BusinessException error = assertThrows(BusinessException.class, action);
        assertEquals(expected, error.getErrorCode());
    }

    private String registerWorkspace(String slug) {
        login(1);
        return workspaces.register(PROJECT, NODE, OWNER, "Orders", slug, false, null).id();
    }

    private void registerInstance(String instanceId, Instant heartbeat) {
        LocalDateTime time = LocalDateTime.ofInstant(heartbeat, ZoneOffset.UTC);
        jdbc.update("INSERT INTO cluster_instances(instance_id,started_at,heartbeat_at) VALUES (?,?,?)",
                instanceId, time, time);
    }

    private String issueTicket(String workspaceId) throws Exception {
        return JsonPath.read(mvc.perform(post(WORKSPACES + "/" + workspaceId + "/tickets"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString(), "$.data.ticket");
    }

    private Cookie exchange(String ticket, String expectedInstance) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/workspace-gateway/session")
                        .header("X-Cloide-Workspace-Host", HOST)
                        .header("X-Cloide-Browser-Origin", CONSOLE)
                        .header("X-Cloide-Gateway-Key", KEY)
                        .contentType("text/plain").content("ticket=" + ticket))
                .andExpect(status().isOk()).andReturn().getResponse();
        String pair = response.getHeader("Set-Cookie").split(";")[0];
        Cookie cookie = new Cookie(WorkspaceGatewayController.COOKIE,
                pair.substring(pair.indexOf('=') + 1));
        String routeInstance = routeInstanceFromWorkspace();
        if (expectedInstance != null) {
            assertEquals(expectedInstance, routeInstance);
        }
        return cookie;
    }

    private String routeInstanceFromWorkspace() {
        return jdbc.queryForObject("SELECT instance_id FROM workspace_routes LIMIT 1", String.class);
    }

    private String routeInstance(String workspaceId) {
        return jdbc.queryForObject("SELECT instance_id FROM workspace_routes WHERE workspace_id=?",
                String.class, workspaceId);
    }

    private long revocationEpoch(String workspaceId) {
        return jdbc.queryForObject("SELECT revocation_epoch FROM workspaces WHERE id=?", Long.class, workspaceId);
    }

    private int routeCount(String workspaceId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM workspace_routes WHERE workspace_id=?",
                Integer.class, workspaceId);
    }

    private int credentialCount(String workspaceId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM workspace_credentials WHERE workspace_id=?",
                Integer.class, workspaceId);
    }

    private static void assertNoSecrets(String body, String ticket, String session) {
        if (ticket != null) {
            assertFalse(body.contains(ticket), "ticket leaked");
            assertFalse(body.contains(digest(ticket)), "ticket digest leaked");
        }
        if (session != null) {
            assertFalse(body.contains(session), "session leaked");
            assertFalse(body.contains(digest(session)), "session digest leaked");
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void login(long id) {
        var principal = new AuthenticatedUser(id, "user-" + id, id == 1 ? "admin" : "user",
                "approved", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }

    private record Bound(String id, String ticket, String session) {}

    private static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant instant) {
            this.instant = instant;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
