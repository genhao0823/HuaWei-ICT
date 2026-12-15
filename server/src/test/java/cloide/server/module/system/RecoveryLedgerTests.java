package cloide.server.module.system;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.GlobalExceptionHandler;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;

@SpringJUnitConfig(RecoveryLedgerTests.Config.class)
@Transactional
class RecoveryLedgerTests {
    @Configuration
    @EnableTransactionManagement
    @Import({RecoveryLedgerController.class, ProjectAccess.class})
    static class Config {
        @Bean(destroyMethod = "shutdown")
        javax.sql.DataSource source() {
            var db = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
            var jdbc = new JdbcTemplate(db);
            jdbc.execute("SET MODE MySQL");
            jdbc.execute("""
                    CREATE TABLE servers(
                      id BIGINT PRIMARY KEY,
                      deleted INT NOT NULL,
                      agent_token_hash VARCHAR(255) NULL,
                      agent_token_revoked_at DATETIME NULL)
                    """);
            jdbc.execute("""
                    CREATE TABLE project_nodes(
                      server_id BIGINT PRIMARY KEY,
                      project_id BIGINT NOT NULL,
                      environment VARCHAR(20) NOT NULL)
                    """);
            jdbc.execute("""
                    CREATE TABLE flyway_schema_history(
                      installed_rank INT PRIMARY KEY,
                      version VARCHAR(50) NULL,
                      installed_on DATETIME NULL,
                      success INT NOT NULL)
                    """);
            var migrations = new ResourceDatabasePopulator();
            for (String file : List.of(
                    "V39__create_project_runs.sql",
                    "V47__node_connection_ownership.sql",
                    "V75__node_dispatch_leases.sql",
                    "V41__browser_workspaces.sql",
                    "V42__project_artifacts_and_releases.sql",
                    "V43__project_coding_tasks.sql", "V94__coding_approval_expiry.sql",
                    "V46__workspace_runtime.sql",
                    "V53__source_syncs.sql",
                    "V57__middleware_operations.sql",
                    "V58__merge_build_runs.sql",
                    "V79__project_connection_checks.sql",
                    "V87__server_drains.sql",
                    "V100__recovery_connection_check_index.sql",
                    "V104__project_connection_auth_checks.sql",
                    "V105__recovery_auth_check_index.sql",
                    "V84__release_delivery.sql",
                    "V107__cluster_instances.sql",
                    "V108__cluster_instance_evictions.sql",
                    "V114__workspace_cluster_routing.sql")) {
                migrations.addScript(new ClassPathResource("db/migration/" + file));
            }
            migrations.execute(db);
            return db;
        }

        @Bean JdbcTemplate jdbc(DataSource db) { return new JdbcTemplate(db); }
        @Bean DataSourceTransactionManager tx(DataSource db) { return new DataSourceTransactionManager(db); }
        @Bean RecoveryLedgerService ledger(JdbcTemplate jdbc, ProjectAccess access) {
            return new RecoveryLedgerService(jdbc, access, true,
                    Clock.fixed(Instant.ofEpochSecond(1_700_000_000), ZoneOffset.UTC));
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired RecoveryLedgerController controller;
    MockMvc mvc;
    static final String SHA = "a".repeat(40);
    static final String CURRENT_DIGEST = "c".repeat(64);
    static final String OLD_DIGEST = "d".repeat(64);
    static final long NOW = 1_700_000_000L;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler(60L)).build();
        jdbc.update("""
                INSERT INTO servers(id,deleted,agent_token_hash,agent_token_revoked_at) VALUES
                  (9,0,NULL,'2026-12-14 08:00:00'),
                  (10,0,?,NULL),
                  (11,1,NULL,'2026-12-14 08:00:00'),
                  (12,0,NULL,NULL)
                """, "ab".repeat(32));
        jdbc.update("""
                INSERT INTO project_nodes(server_id,project_id,environment) VALUES
                  (9,10,'prod'),(10,10,'test'),(11,10,'dev')
                """);
        jdbc.update("""
                INSERT INTO flyway_schema_history(installed_rank,version,installed_on,success) VALUES
                  (1,'65','2026-12-14 07:00:00',1),
                  (2,'66','2026-12-14 08:30:00',0)
                """);
        jdbc.update("""
                INSERT INTO project_runs(job_id,request_id,project_id,created_by,server_id,repository,commit_sha,status,created_at)
                VALUES ('job-done','req-done',10,2,10,'orders',?,'succeeded','2026-12-14 07:00:00')
                """, SHA);
        for (int i = 0; i < 33; i++) {
            String id = String.format("job-%02d", i);
            jdbc.update("""
                    INSERT INTO project_runs(job_id,request_id,project_id,created_by,server_id,repository,commit_sha,status,created_at)
                    VALUES (?,?,10,2,10,'orders',?,'uncertain',?)
                    """, id, "req-" + id, SHA, String.format("2026-12-14 08:00:%02d", i));
        }
        jdbc.update("""
                INSERT INTO project_artifacts(id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at)
                VALUES ('art-old',10,'job-done','orders',?,'java-jar',?,12,2,'2026-12-14 07:30:00'),
                       ('art-current',10,'job-done','orders',?,'java-jar',?,12,2,'2026-12-14 08:02:00')
                """, SHA, OLD_DIGEST, SHA, CURRENT_DIGEST);
        jdbc.update("""
                INSERT INTO project_releases(id,request_id,project_id,environment,service,server_id,generation,action,
                    artifact_id,status,requested_by,created_at)
                VALUES ('rel-old',?,10,'test','api',10,0,'deploy','art-old','healthy',2,'2026-12-14 07:30:00'),
                       ('rel-open',?,10,'test','api',10,1,'deploy','art-current','applying',2,'2026-12-14 08:01:00'),
                       ('rel-done',?,10,'test','api',10,2,'deploy','art-current','healthy',2,'2026-12-14 08:02:00')
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO workspaces(id,project_id,server_id,owner_id,name,hostname,active,created_at,desired_state)
                VALUES ('ws-run',10,10,2,'run','workspace-run.example.test',TRUE,'2026-12-14 08:00:00','running'),
                       ('ws-hold',10,10,2,'hold','workspace-hold.example.test',TRUE,'2026-12-14 08:01:00','sleeping'),
                       ('ws-stale',10,10,2,'stale','workspace-stale.example.test',TRUE,'2026-12-14 08:02:00','sleeping'),
                       ('ws-off',10,10,2,'off','workspace-off.example.test',FALSE,'2026-12-14 08:03:00','running')
                """);
        jdbc.update("""
                INSERT INTO workspace_credentials(token_hash,workspace_id,kind,expires_at)
                VALUES (?, 'ws-run', 'session', ?), (?, 'ws-hold', 'session', ?), (?, 'ws-stale', 'session', ?),
                       (?, 'ws-off', 'session', ?)
                """, "b".repeat(64), NOW + 3600, "e".repeat(64), NOW + 3600, "f".repeat(64), NOW - 3600,
                "1".repeat(64), NOW + 3600);
        jdbc.update("""
                INSERT INTO source_syncs(sync_id,project_id,repository_id,snapshot_id,server_id,created_by,binding_generation,
                    commit_sha,tree_sha,status,deadline,created_at,updated_at)
                VALUES ('sync-open',10,1,?,10,2,1,?,?,'transferring','2026-12-14 09:00:00','2026-12-14 08:01:00','2026-12-14 08:01:00'),
                       ('sync-done',10,1,?,10,2,1,?,?,'ready','2026-12-14 09:00:00','2026-12-14 08:02:00','2026-12-14 08:02:00')
                """, UUID.randomUUID().toString(), SHA, SHA, UUID.randomUUID().toString(), SHA, SHA);
        jdbc.update("""
                INSERT INTO project_middleware_operations(operation_id,request_id,project_id,actor_id,server_id,instance_id,
                    action,kind,mode,archive_path,status,deadline,created_at,updated_at)
                VALUES ('op-open',?,10,2,10,1,'restore','postgres','logical','/mnt/backup/orders','queued',
                        '2026-12-14 09:00:00','2026-12-14 08:01:00','2026-12-14 08:01:00'),
                       ('op-done',?,10,2,10,1,'backup','postgres','logical','/mnt/backup/orders','succeeded',
                        '2026-12-14 09:00:00','2026-12-14 08:02:00','2026-12-14 08:02:00')
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO project_merge_runs(id,project_id,remote_id,binding_generation,pull_number,policy_id,policy_version,
                    target_ref,server_id,service,executor_id,status,delivery_id,last_error,created_at,updated_at)
                VALUES ('merge-open',10,1,1,7,1,1,'refs/heads/main',10,'api',2,'paused',?,'ambiguous_merge_sha',
                        '2026-12-14 08:01:00','2026-12-14 08:01:00'),
                       ('merge-sync',10,1,1,8,1,1,'refs/heads/main',10,'api',2,'syncing',?,NULL,
                        '2026-12-14 08:02:00','2026-12-14 08:02:00'),
                       ('merge-done',10,1,1,9,1,1,'refs/heads/main',10,'api',2,'succeeded',?,NULL,
                        '2026-12-14 08:03:00','2026-12-14 08:03:00')
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO project_coding_tasks(task_id,project_id,server_id,created_by,request_id,repository,base_sha,
                    prompt,permission_mode,plan_only,status,created_at)
                VALUES ('task-open',10,10,2,?,'orders',?,'ship the order','guarded',0,'running','2026-12-14 08:01:00'),
                       ('task-done',10,10,2,?,'orders',?,'ship the order','guarded',0,'ready_for_review','2026-12-14 08:02:00')
                """, UUID.randomUUID().toString(), SHA, UUID.randomUUID().toString(), SHA);
        jdbc.update("""
                INSERT INTO project_connection_checks(check_id,project_id,dependency_id,request_id,actor_id,
                    app_server_id,listen_host,listen_port,status,deadline,created_at,finished_at)
                VALUES ('check-queued',10,7,'req-check-1',2,10,'10.0.0.4',5432,'queued',
                        '2026-12-14 09:00:00','2026-12-14 08:03:00',NULL),
                       ('check-open',10,7,'req-check-2',2,10,'10.0.0.4',5432,'accepted',
                        '2026-12-14 09:00:00','2026-12-14 08:04:00',NULL),
                       ('check-uncertain',10,8,'req-check-3',2,10,'10.0.0.4',5432,'uncertain',
                        '2026-12-14 09:00:00','2026-12-14 08:05:00','2026-12-14 08:15:00'),
                       ('check-done',10,7,'req-check-4',2,10,'10.0.0.4',5432,'succeeded',
                        '2026-12-14 09:00:00','2026-12-14 08:06:00','2026-12-14 08:06:30')
                """);
        jdbc.update("""
                INSERT INTO project_connection_auth_checks(check_id,project_id,dependency_id,request_id,actor_id,
                    middleware_server_id,instance_id,kind,status,deadline,created_at,accepted_at,finished_at)
                VALUES ('auth-queued',10,7,'req-auth-1',2,10,1,'postgres','queued',
                        '2026-12-14 09:00:00','2026-12-14 08:07:00',NULL,NULL),
                       ('auth-open',10,7,'req-auth-2',2,10,2,'redis-cache','accepted',
                        '2026-12-14 09:00:00','2026-12-14 08:08:00','2026-12-14 08:08:10',NULL),
                       ('auth-uncertain',10,8,'req-auth-3',2,10,3,'rabbitmq','uncertain',
                        '2026-12-14 09:00:00','2026-12-14 08:09:00',NULL,'2026-12-14 08:19:00'),
                       ('auth-done',10,7,'req-auth-4',2,10,1,'postgres','succeeded',
                        '2026-12-14 09:00:00','2026-12-14 08:10:00','2026-12-14 08:10:05','2026-12-14 08:10:30'),
                       ('auth-failed',10,7,'req-auth-5',2,10,1,'postgres','failed',
                        '2026-12-14 09:00:00','2026-12-14 08:11:00',NULL,'2026-12-14 08:11:30'),
                       ('auth-cancelled',10,7,'req-auth-6',2,10,1,'postgres','cancelled',
                        '2026-12-14 09:00:00','2026-12-14 08:12:00',NULL,'2026-12-14 08:12:05')
                """);
        jdbc.update("""
                INSERT INTO node_connection_owners(server_id,instance_id,session_id,claimed_at)
                VALUES (9,'instance-live','session-9','2026-12-14 08:04:00'),
                       (10,'instance-old','session-10','2026-12-14 08:07:00')
                """);
        jdbc.update("""
                INSERT INTO node_dispatch_leases(server_id,holder,leased_until)
                VALUES (9,'instance-live','2023-11-14 23:00:00'),
                       (10,'instance-old','2023-11-14 22:13:00')
                """);
        jdbc.update("""
                INSERT INTO server_drains(server_id,requested_by,requested_at)
                VALUES (10,2,'2026-12-14 08:06:00')
                """);
        jdbc.update("""
                INSERT INTO workspace_routes(workspace_id,hostname,project_id,server_id,instance_id,
                    revocation_epoch,routed_at,heartbeat_at)
                VALUES ('ws-run','workspace-run.example.test',10,10,'instance-live',2,
                    '2026-12-14 08:07:00','2026-12-14 08:08:00')
                """);
    }

    @AfterEach void logout() { SecurityContextHolder.clearContext(); }

    @Test void adminSeesOpenWorkAndNotFinishedRows() throws Exception {
        login("admin", "approved");
        mvc.perform(get("/api/system/recovery-ledger")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recoveryMode").value(true))
                .andExpect(jsonPath("$.data.coverage").value("database_only"))
                .andExpect(jsonPath("$.data.revokedAgentTokens.total").value(1))
                .andExpect(jsonPath("$.data.revokedAgentTokens.serverIds[0]").value(9))
                .andExpect(jsonPath("$.data.runs.total").value(33))
                .andExpect(jsonPath("$.data.runs.truncated").value(true))
                .andExpect(jsonPath("$.data.runs.items.length()").value(32))
                .andExpect(jsonPath("$.data.runs.items[0].id").value("job-00"))
                .andExpect(jsonPath("$.data.runs.items[0].detail").value(SHA))
                .andExpect(jsonPath("$.data.releases.total").value(1))
                .andExpect(jsonPath("$.data.releases.items[0].id").value("rel-open"))
                .andExpect(jsonPath("$.data.releases.items[0].status").value("applying"))
                .andExpect(jsonPath("$.data.releases.items[0].detail").value("test api http"))
                .andExpect(jsonPath("$.data.syncs.total").value(1))
                .andExpect(jsonPath("$.data.syncs.items[0].id").value("sync-open"))
                .andExpect(jsonPath("$.data.middlewareOperations.total").value(1))
                .andExpect(jsonPath("$.data.middlewareOperations.items[0].detail").value("restore"))
                .andExpect(jsonPath("$.data.mergeRuns.total").value(2))
                .andExpect(jsonPath("$.data.mergeRuns.items[0].status").value("paused"))
                .andExpect(jsonPath("$.data.mergeRuns.items[0].detail").value("ambiguous_merge_sha"))
                .andExpect(jsonPath("$.data.mergeRuns.items[1].status").value("syncing"))
                .andExpect(jsonPath("$.data.codingTasks.total").value(1))
                .andExpect(jsonPath("$.data.codingTasks.items[0].id").value("task-open"))
                .andExpect(jsonPath("$.data.connectionChecks.total").value(3))
                .andExpect(jsonPath("$.data.connectionChecks.truncated").value(false))
                .andExpect(jsonPath("$.data.connectionChecks.items[0].id").value("check-queued"))
                .andExpect(jsonPath("$.data.connectionChecks.items[0].detail").value("dependency 7"))
                .andExpect(jsonPath("$.data.connectionChecks.items[1].id").value("check-open"))
                .andExpect(jsonPath("$.data.connectionChecks.items[1].status").value("accepted"))
                .andExpect(jsonPath("$.data.connectionChecks.items[2].id").value("check-uncertain"))
                .andExpect(jsonPath("$.data.connectionChecks.items[2].detail").value("dependency 8"))
                .andExpect(jsonPath("$.data.authChecks.total").value(3))
                .andExpect(jsonPath("$.data.authChecks.truncated").value(false))
                .andExpect(jsonPath("$.data.authChecks.items[0].id").value("auth-queued"))
                .andExpect(jsonPath("$.data.authChecks.items[0].detail").value("dependency 7"))
                .andExpect(jsonPath("$.data.authChecks.items[1].id").value("auth-open"))
                .andExpect(jsonPath("$.data.authChecks.items[1].status").value("accepted"))
                .andExpect(jsonPath("$.data.authChecks.items[2].id").value("auth-uncertain"))
                .andExpect(jsonPath("$.data.authChecks.items[2].detail").value("dependency 8"))
                .andExpect(jsonPath("$.data.nodeDrains.total").value(1))
                .andExpect(jsonPath("$.data.nodeDrains.truncated").value(false))
                .andExpect(jsonPath("$.data.nodeDrains.items[0].serverId").value(10))
                .andExpect(jsonPath("$.data.nodeDrains.items[0].requestedBy").value(2))
                .andExpect(jsonPath("$.data.nodeDrains.items[0].requestedAt").value("2026-12-14T08:06:00Z"))
                .andExpect(jsonPath("$.data.connectionOwners.total").value(2))
                .andExpect(jsonPath("$.data.connectionOwners.truncated").value(false))
                .andExpect(jsonPath("$.data.connectionOwners.items[0].serverId").value(9))
                .andExpect(jsonPath("$.data.connectionOwners.items[0].instanceId").value("instance-live"))
                .andExpect(jsonPath("$.data.connectionOwners.items[0].claimedAt").value("2026-12-14T08:04:00Z"))
                .andExpect(jsonPath("$.data.connectionOwners.items[1].serverId").value(10))
                .andExpect(jsonPath("$.data.connectionOwners.items[1].instanceId").value("instance-old"))
                .andExpect(jsonPath("$.data.dispatchLeases.total").value(2))
                .andExpect(jsonPath("$.data.dispatchLeases.truncated").value(false))
                .andExpect(jsonPath("$.data.dispatchLeases.items[0].serverId").value(9))
                .andExpect(jsonPath("$.data.dispatchLeases.items[0].holder").value("instance-live"))
                .andExpect(jsonPath("$.data.dispatchLeases.items[0].leasedUntil").value("2023-11-14T23:00:00Z"))
                .andExpect(jsonPath("$.data.dispatchLeases.items[0].expired").value(false))
                .andExpect(jsonPath("$.data.dispatchLeases.items[1].serverId").value(10))
                .andExpect(jsonPath("$.data.dispatchLeases.items[1].holder").value("instance-old"))
                .andExpect(jsonPath("$.data.dispatchLeases.items[1].expired").value(true))
                .andExpect(jsonPath("$.data.deployments.total").value(1))
                .andExpect(jsonPath("$.data.deployments.items[0].releaseId").value("rel-done"))
                .andExpect(jsonPath("$.data.deployments.items[0].sha256").value(CURRENT_DIGEST))
                .andExpect(jsonPath("$.data.deployments.items[0].generation").value(2))
                .andExpect(jsonPath("$.data.deployments.items[0].delivery").value("http"))
                .andExpect(jsonPath("$.data.workspaceHolds.total").value(2))
                .andExpect(jsonPath("$.data.workspaceHolds.items[0].id").value("ws-run"))
                .andExpect(jsonPath("$.data.workspaceHolds.items[0].desiredState").value("running"))
                .andExpect(jsonPath("$.data.workspaceHolds.items[0].openCredentials").value(1))
                .andExpect(jsonPath("$.data.workspaceHolds.items[1].id").value("ws-hold"))
                .andExpect(jsonPath("$.data.workspaceHolds.items[1].desiredState").value("sleeping"))
                .andExpect(jsonPath("$.data.workspaceRoutes.total").value(1))
                .andExpect(jsonPath("$.data.workspaceRoutes.truncated").value(false))
                .andExpect(jsonPath("$.data.workspaceRoutes.items.length()").value(1))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].workspaceId").value("ws-run"))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].projectId").value(10))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].serverId").value(10))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].instanceId").value("instance-live"))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].revocationEpoch").value(2))
                .andExpect(jsonPath("$.data.workspaceRoutes.items[0].heartbeatAt")
                        .value("2026-12-14T08:08:00Z"))
                .andExpect(jsonPath("$.data.footprint.schemaVersion").value("65"))
                .andExpect(jsonPath("$.data.footprint.schemaInstalledAt").value("2026-12-14T07:00:00Z"))
                .andExpect(jsonPath("$.data.footprint.volume.servers").value(3))
                .andExpect(jsonPath("$.data.footprint.volume.assignments").value(2))
                .andExpect(jsonPath("$.data.footprint.volume.releases").value(3))
                .andExpect(jsonPath("$.data.footprint.volume.artifacts").value(2))
                .andExpect(jsonPath("$.data.footprint.volume.activeWorkspaces").value(3))
                .andExpect(jsonPath("$.data.footprint.assignments.total").value(2))
                .andExpect(jsonPath("$.data.footprint.assignments.truncated").value(false))
                .andExpect(jsonPath("$.data.footprint.assignments.items[0].serverId").value(9))
                .andExpect(jsonPath("$.data.footprint.assignments.items[0].environment").value("prod"))
                .andExpect(jsonPath("$.data.footprint.assignments.items[1].serverId").value(10))
                .andExpect(jsonPath("$.data.footprint.assignments.items[1].projectId").value(10))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.total").value(3))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.items[0].serverId").value(9))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.items[0].claim").value("revoked"))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.items[1].claim").value("claimed"))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.items[2].serverId").value(12))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.items[2].claim").value("unclaimed"))
                .andExpect(content().string(not(containsString("ab".repeat(32)))));
    }

    @Test void openConsumerStaysBesideTheOpenHttpRelease() throws Exception {
        jdbc.update("""
                INSERT INTO project_releases(id,request_id,project_id,environment,service,server_id,generation,action,
                    artifact_id,status,requested_by,created_at,delivery)
                VALUES ('rel-consumer-open',?,10,'test','api',10,4,'deploy','art-current','applying',2,
                        '2026-12-14 08:04:00','consumer')
                """, UUID.randomUUID().toString());
        login("admin", "approved");
        mvc.perform(get("/api/system/recovery-ledger")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.releases.total").value(2))
                .andExpect(jsonPath("$.data.releases.items[?(@.id=='rel-open')].detail",
                        contains("test api http")))
                .andExpect(jsonPath("$.data.releases.items[?(@.id=='rel-consumer-open')].detail",
                        contains("test api consumer")))
                .andExpect(jsonPath("$.data.deployments.total").value(1));
    }

    @Test void consumerHealthyLeavesTheHttpReleaseInTheLedger() throws Exception {
        jdbc.update("""
                INSERT INTO project_releases(id,request_id,project_id,environment,service,server_id,generation,action,
                    artifact_id,status,requested_by,created_at,delivery)
                VALUES ('rel-consumer',?,10,'test','api',10,3,'deploy','art-current','healthy',2,
                        '2026-12-14 08:03:00','consumer')
                """, UUID.randomUUID().toString());
        login("admin", "approved");
        mvc.perform(get("/api/system/recovery-ledger")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deployments.total").value(2))
                .andExpect(jsonPath("$.data.deployments.items[?(@.delivery=='http')].releaseId",
                        contains("rel-done")))
                .andExpect(jsonPath("$.data.deployments.items[?(@.delivery=='consumer')].releaseId",
                        contains("rel-consumer")))
                .andExpect(jsonPath("$.data.deployments.items[?(@.releaseId=='rel-old')]").isEmpty());
    }

    @Test void footprintTruncatesClaimsAndAssignments() throws Exception {
        login("admin", "approved");
        for (int i = 0; i < 33; i++) {
            long id = 100 + i;
            jdbc.update("INSERT INTO servers(id,deleted,agent_token_hash,agent_token_revoked_at) VALUES (?,?,NULL,NULL)",
                    id, 0);
            jdbc.update("INSERT INTO project_nodes(server_id,project_id,environment) VALUES (?,?,?)",
                    id, 10, "dev");
        }
        mvc.perform(get("/api/system/recovery-ledger")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.footprint.nodeClaims.total").value(36))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.truncated").value(true))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.items.length()").value(32))
                .andExpect(jsonPath("$.data.footprint.nodeClaims.items[0].serverId").value(9))
                .andExpect(jsonPath("$.data.footprint.assignments.total").value(35))
                .andExpect(jsonPath("$.data.footprint.assignments.truncated").value(true))
                .andExpect(jsonPath("$.data.footprint.assignments.items.length()").value(32))
                .andExpect(jsonPath("$.data.footprint.assignments.items[0].serverId").value(9))
                .andExpect(jsonPath("$.data.footprint.volume.servers").value(36))
                .andExpect(jsonPath("$.data.footprint.volume.assignments").value(35));
    }

    @Test void memberAndAnonymousCannotReadTheLedger() throws Exception {
        mvc.perform(get("/api/system/recovery-ledger")).andExpect(status().isUnauthorized());
        login("user", "approved");
        mvc.perform(get("/api/system/recovery-ledger")).andExpect(status().isForbidden());
        login("admin", "pending");
        mvc.perform(get("/api/system/recovery-ledger")).andExpect(status().isForbidden());
    }

    private void login(String role, String review) {
        var principal = new AuthenticatedUser(1L, "u", role, review, null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }
}
