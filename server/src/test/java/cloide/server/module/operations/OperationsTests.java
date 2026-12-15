package cloide.server.module.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.GlobalExceptionHandler;
import cloide.server.config.AppProperties;
import cloide.server.module.alert.service.AlertTriggeredEvent;
import cloide.server.module.alert.vo.AlertRecordVo;
import cloide.server.module.coding.CodingService;
import cloide.server.module.metrics.service.MetricsService;
import cloide.server.module.metrics.vo.DiskSampleVo;
import cloide.server.module.metrics.vo.ServerResourcesSnapshotVo;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.module.release.ArtifactService;
import cloide.server.module.release.ReleaseService;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.*;

@SpringJUnitConfig(OperationsTests.Config.class)
@Transactional
class OperationsTests {
    @Configuration
    @EnableTransactionManagement
    @Import({OperationsService.class,OperationsController.class,ConnectionCheckService.class,ConnectionAuthCheckService.class,AlertDiagnosisService.class,ReleaseService.class,CodingService.class,ProjectAccess.class,SourceBaselineService.class,SourceSyncStore.class})
    static class Config {
        @Bean(destroyMethod="shutdown") EmbeddedDatabase source() {
            var db = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
            var j = new JdbcTemplate(db);
            j.execute("SET MODE MySQL");
            j.execute("CREATE TABLE servers(id BIGINT PRIMARY KEY,name VARCHAR,deleted INT,agent_status VARCHAR)");
            j.execute("CREATE TABLE users(id BIGINT PRIMARY KEY,role VARCHAR,review_status VARCHAR)");
            var migrations = new ResourceDatabasePopulator();
            for (String file : List.of("V38__project_members_environments_and_nodes.sql","V42__project_artifacts_and_releases.sql",
                    "V50__artifact_build_origin.sql","V68__artifact_source_architecture.sql","V69__release_holds.sql",
                    "V70__release_migration_phase.sql","V71__service_config_versions.sql","V84__release_delivery.sql",
                    "V43__project_coding_tasks.sql","V94__coding_approval_expiry.sql","V49__project_alert_maintenance.sql","V55__coding_snapshot_baselines.sql",
                    "V111__coding_task_parent.sql",
                    "V57__middleware_operations.sql","V66__middleware_operation_alert.sql",
                    "V78__project_service_dependencies.sql","V79__project_connection_checks.sql",
                    "V97__connection_check_dns_hostname.sql",
                    "V87__server_drains.sql",
                    "V80__project_alert_diagnoses.sql","V81__alert_diagnosis_log_excerpt.sql",
                    "V82__alert_diagnosis_metric_excerpt.sql","V83__alert_diagnosis_recovery_excerpt.sql",
                    "V101__project_runtime_observations.sql","V104__project_connection_auth_checks.sql")) {
                migrations.addScript(new ClassPathResource("db/migration/"+file));
            }
            migrations.execute(db);
            j.execute("""
                    CREATE TABLE alert_records(id BIGINT PRIMARY KEY,server_id BIGINT,metric VARCHAR,level VARCHAR,
                    status VARCHAR,current_value DECIMAL,threshold_value DECIMAL,triggered_at DATETIME,resolved_at DATETIME)
                    """);
            j.execute("""
                    CREATE TABLE project_runs(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,job_id VARCHAR(36) NOT NULL,
                    project_id BIGINT NOT NULL,server_id BIGINT NOT NULL,environment VARCHAR(20),created_at DATETIME NOT NULL)
                    """);
            j.execute("""
                    CREATE TABLE project_run_logs(job_id VARCHAR(36) NOT NULL,seq INT NOT NULL,log_text VARCHAR(4000) NOT NULL,
                    PRIMARY KEY(job_id,seq))
                    """);
            j.execute("""
                    CREATE TABLE metrics(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,server_id BIGINT NOT NULL,
                    cpu_percent DECIMAL(5,2),memory_percent DECIMAL(5,2),disk_percent DECIMAL(5,2),load_avg DECIMAL(10,2),
                    collected_at DATETIME NOT NULL)
                    """);
            return db;
        }
        @Bean Clock clock() { return Clock.systemUTC(); }
        // ReleaseService 从这里读取 applying 超时扫描时限。
        @Bean AppProperties appProperties() { return new AppProperties(); }
        @Bean JdbcTemplate jdbc(DataSource db) { return new JdbcTemplate(db); }
        @Bean DataSourceTransactionManager tx(DataSource db) { return new DataSourceTransactionManager(db); }
        @Bean ObjectMapper json() { return new ObjectMapper(); }
        @Bean ArtifactService artifacts() { return org.mockito.Mockito.mock(ArtifactService.class); }
        @Bean MetricsService metrics() { return org.mockito.Mockito.mock(MetricsService.class); }
        @Bean AlertDiagnosisAdvisor advisor() {
            return (actor, detail, excerpt, metrics, recovery, runtime) -> {
                modelExcerpt.set(excerpt);
                modelMetrics.set(metrics);
                modelRecovery.set(recovery);
                modelRuntime.set(runtime);
                if (modelFails.get()) {
                    throw new IllegalStateException("model down");
                }
                AlertDiagnosisAdvisor.Choice choice = modelChoice.get();
                return choice == null ? Optional.empty() : Optional.of(choice);
            };
        }
    }

    static final AtomicReference<AlertDiagnosisAdvisor.Choice> modelChoice = new AtomicReference<>();
    static final AtomicBoolean modelFails = new AtomicBoolean();
    static final AtomicReference<String> modelExcerpt = new AtomicReference<>();
    static final AtomicReference<String> modelMetrics = new AtomicReference<>();
    static final AtomicReference<String> modelRecovery = new AtomicReference<>();
    static final AtomicReference<String> modelRuntime = new AtomicReference<>();

    @Autowired JdbcTemplate jdbc;
    @Autowired OperationsController controller;
    @Autowired OperationsService operations;
    @Autowired ConnectionCheckService checks;
    @Autowired ConnectionAuthCheckService authChecks;
    @Autowired MetricsService metrics;
    @Autowired ApplicationEventPublisher publisher;
    MockMvc mvc;
    String current, old, later;
    static final String OPS="/api/projects/10/operations";

    @BeforeEach void setup() {
        var json = new ObjectMapper().registerModule(new JavaTimeModule());
        json.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        // 与 Spring Boot 默认一致：多出来的字段被忽略。测试才能证明调用方写的动作不会被采用。
        json.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mvc=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler(60L))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json)).build();
        jdbc.update("INSERT INTO projects(id,name) VALUES(10,'A'),(20,'B')");
        jdbc.update("INSERT INTO users VALUES(1,'admin','approved'),(2,'user','approved'),(3,'user','approved'),(4,'user','approved')");
        jdbc.update("INSERT INTO project_members VALUES(10,2,'owner'),(10,3,'developer'),(20,4,'owner')");
        jdbc.update("INSERT INTO servers VALUES(11,'app',0,'online'),(12,'build',0,'online'),(30,'other',0,'offline')");
        jdbc.update("INSERT INTO project_nodes VALUES(11,10,'test'),(12,10,'dev'),(30,20,'dev')");
        jdbc.update("INSERT INTO release_targets VALUES(10,'test','api',3)");
        old=release(1,"healthy","2026-11-12 04:00:00", "2026-11-12 04:01:00",null);
        current=release(2,"healthy","2026-11-12 09:48:00","2026-11-12 09:49:00",old);
        later=release(3,"failed","2026-11-12 09:58:00","2026-11-12 10:06:00",current);
        jdbc.update("INSERT INTO alert_records VALUES(51,11,'cpu','warning','unread',95,90,'2026-11-12 10:00:00',NULL),(52,11,'cpu','warning','unread',95,90,'2026-11-12 10:00:00',NULL)");
        var captured = new AlertRecordVo();
        captured.setId(51L);
        publisher.publishEvent(new AlertTriggeredEvent(11L,captured));
        jdbc.update("""
                INSERT INTO project_middleware_operations
                  (operation_id,request_id,project_id,actor_id,server_id,instance_id,action,kind,mode,archive_path,
                   target_path,status,alert_id,last_error,deadline,created_at,updated_at,finished_at)
                VALUES ('44444444-4444-4444-4444-444444444444',?,10,2,11,1,'restore','postgres','logical',
                        '/mnt/backup/orders','/srv/cloide/orders-restored','succeeded',51,NULL,
                        CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6)),
                       ('55555555-5555-5555-5555-555555555555',?,10,2,11,1,'restore','postgres','logical',
                        '/mnt/backup/orders','/srv/cloide/orders-other','succeeded',NULL,NULL,
                        CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString());
        login(2);
        modelChoice.set(null);
        modelFails.set(false);
        modelExcerpt.set(null);
        modelMetrics.set(null);
        modelRecovery.set(null);
        modelRuntime.set(null);
        org.mockito.Mockito.when(metrics.latestResources(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.empty());
    }

    @AfterEach void logout() { SecurityContextHolder.clearContext(); }

    private String release(int generation,String status,String claimed,String reported,String previous) {
        return release(generation, status, claimed, reported, previous, "http");
    }

    private String release(int generation,String status,String claimed,String reported,String previous,String delivery) {
        String id=UUID.randomUUID().toString(), artifact=UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_artifacts(id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at)
                VALUES(?,10,?,'orders',?,'java_jar',?,200,1,CURRENT_TIMESTAMP)
                """,
                artifact,UUID.randomUUID().toString(),Integer.toString(generation).repeat(40),Integer.toString(generation).repeat(64));
        jdbc.update("""
                INSERT INTO project_releases(id,request_id,project_id,environment,service,server_id,generation,action,
                artifact_id,previous_healthy_id,status,requested_by,created_at,claimed_at,reported_at,delivery)
                VALUES(?,?,10,'test','api',11,?,'deploy',?,?,?,2,?,?,?,?)
                """,id,UUID.randomUUID().toString(),generation,artifact,previous,status,claimed,claimed,reported,delivery);
        return id;
    }
    private void login(long id) {
        var principal=new AuthenticatedUser(id,"u"+id,id==1?"admin":"user","approved",null,null);
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal,null,List.of()));
    }

    @Test void frozenAttributionAndEvidenceDistinguishCurrentHealthyFromDesiredAndTimeCorrelation() throws Exception {
        mvc.perform(get(OPS+"/topology")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].healthyRelease").value(current))
                .andExpect(jsonPath("$.data[1].desiredRelease").value(later))
                .andExpect(jsonPath("$.data[1].delivery").value("http"));
        mvc.perform(get(OPS+"/alerts/51")).andExpect(status().isOk()).andExpect(jsonPath("$.data.nearby.length()").value(2))
                .andExpect(jsonPath("$.data.nearby[0].id").value(later))
                .andExpect(jsonPath("$.data.healthyAtAlert[0].id").value(current))
                .andExpect(jsonPath("$.data.healthyAtAlert[0].delivery").value("http"))
                .andExpect(jsonPath("$.data.actions.length()").value(0))
                .andExpect(jsonPath("$.data.recoveries.length()").value(1))
                .andExpect(jsonPath("$.data.recoveries[0].operationId").value("44444444-4444-4444-4444-444444444444"))
                .andExpect(jsonPath("$.data.recoveries[0].outcome").value("restored_verified"))
                .andExpect(jsonPath("$.data.recoveries[0].status").value("succeeded"))
                .andExpect(jsonPath("$.data.middleware.length()").value(0));
        mvc.perform(get(OPS+"/alerts/52")).andExpect(status().isNotFound());
        jdbc.update("UPDATE project_nodes SET project_id=20 WHERE server_id=11");
        login(4);
        mvc.perform(get("/api/projects/20/operations/alerts/51")).andExpect(status().isNotFound());
        mvc.perform(get("/api/projects/20/operations/alerts")).andExpect(jsonPath("$.data.length()").value(0));
        mvc.perform(get(OPS+"/alerts")).andExpect(status().isNotFound());
    }

    @Test void consumerHealthyLeavesTheHttpReleaseInTheServingLists() throws Exception {
        String consumer = release(4, "healthy", "2026-11-12 09:50:00", "2026-11-12 09:50:00", current, "consumer");
        mvc.perform(get(OPS + "/alerts/51")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.healthyAtAlert[?(@.delivery=='http')].id",
                        org.hamcrest.Matchers.contains(current)))
                .andExpect(jsonPath("$.data.healthyAtAlert[?(@.delivery=='consumer')].id",
                        org.hamcrest.Matchers.contains(consumer)))
                .andExpect(jsonPath("$.data.nearby[?(@.id=='" + consumer + "')].delivery",
                        org.hamcrest.Matchers.contains("consumer")));
        mvc.perform(get(OPS + "/topology")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.serverId==11 && @.delivery=='http')].healthyRelease",
                        org.hamcrest.Matchers.contains(current)))
                .andExpect(jsonPath("$.data[?(@.serverId==11 && @.delivery=='http')].desiredRelease",
                        org.hamcrest.Matchers.contains(later)))
                .andExpect(jsonPath("$.data[?(@.serverId==11 && @.delivery=='consumer')].healthyRelease",
                        org.hamcrest.Matchers.contains(consumer)))
                .andExpect(jsonPath("$.data[?(@.serverId==11 && @.delivery=='consumer')].desiredRelease",
                        org.hamcrest.Matchers.contains(consumer)));
        login(3);
        mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                        .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suggestedAction").value("repair"))
                .andExpect(jsonPath("$.data.releaseId").value(current))
                .andExpect(jsonPath("$.data.summary", org.hamcrest.Matchers.containsString("投递方式 http")));
    }

    @Test void topologyListsRegisteredMiddlewareAndDiskAlertsNameThatNode() throws Exception {
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id,server_id,name,kind,instance_path,created_by,created_at)
                VALUES (10,11,'orders-pg','postgres','/srv/cloide/orders-pg',2,CURRENT_TIMESTAMP(6)),
                       (10,11,'orders-cache','redis-cache','/srv/cloide/orders-cache',2,CURRENT_TIMESTAMP(6)),
                       (10,11,'orders-mq','rabbitmq','/srv/cloide/orders-mq',2,CURRENT_TIMESTAMP(6)),
                       (10,12,'orders-store','redis-persistent','/srv/cloide/orders-store',2,CURRENT_TIMESTAMP(6)),
                       (20,11,'other-pg','postgres','/srv/other/pg',4,CURRENT_TIMESTAMP(6))
                """);
        Long postgres = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE project_id=10 AND name='orders-pg'", Long.class);
        Long rabbit = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE project_id=10 AND name='orders-mq'", Long.class);
        backup(postgres, "{\"sha256\":\"aa\",\"bytes\":1,\"productImage\":\"postgres:9.6\"}");
        backup(postgres, "{\"sha256\":\"bb\",\"bytes\":11,\"productImage\":\"postgres:18.6-alpine3.23\"}");
        backup(rabbit, "not-json");
        jdbc.update("""
                INSERT INTO alert_records VALUES(53,11,'disk','warning','unread',91,85,'2026-11-12 10:05:00',NULL)
                """);
        var disk = new AlertRecordVo();
        disk.setId(53L);
        publisher.publishEvent(new AlertTriggeredEvent(11L, disk));
        mvc.perform(get(OPS + "/topology")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].desiredRelease").value(later))
                .andExpect(jsonPath("$.data[1].role").value("release"))
                .andExpect(jsonPath("$.data[1].directoryFreeBytes").value(nullValue()))
                .andExpect(jsonPath("$.data[3].directoryFreeBytes").value(nullValue()))
                .andExpect(jsonPath("$.data.length()").value(6))
                .andExpect(jsonPath("$.data[2].service").value("redis-persistent"))
                .andExpect(jsonPath("$.data[2].environment").value("dev"))
                .andExpect(jsonPath("$.data[2].desiredStatus").value("registered"))
                .andExpect(jsonPath("$.data[3].service").value("postgres"))
                .andExpect(jsonPath("$.data[3].instancePath").value("/srv/cloide/orders-pg"))
                .andExpect(jsonPath("$.data[3].productImage").value("postgres:18.6-alpine3.23"))
                .andExpect(jsonPath("$.data[3].role").value("middleware"))
                .andExpect(jsonPath("$.data[4].service").value("rabbitmq"))
                .andExpect(jsonPath("$.data[4].productImage").value(nullValue()))
                .andExpect(jsonPath("$.data[5].service").value("redis-cache"));
        mvc.perform(get(OPS + "/alerts/51")).andExpect(jsonPath("$.data.middleware.length()").value(0));
        mvc.perform(get(OPS + "/alerts/53")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.middleware.length()").value(3))
                .andExpect(jsonPath("$.data.middleware[0].kind").value("postgres"))
                .andExpect(jsonPath("$.data.middleware[0].name").value("orders-pg"))
                .andExpect(jsonPath("$.data.middleware[0].productImage").value("postgres:18.6-alpine3.23"))
                .andExpect(jsonPath("$.data.middleware[0].directoryFreeBytes").value(nullValue()))
                .andExpect(jsonPath("$.data.middleware[1].kind").value("rabbitmq"))
                .andExpect(jsonPath("$.data.middleware[1].productImage").value(nullValue()))
                .andExpect(jsonPath("$.data.middleware[2].kind").value("redis-cache"));
        login(4);
        mvc.perform(get(OPS + "/topology")).andExpect(status().isNotFound());
    }

    @Test void directoryFreeBytesUsesTheLongestMountThatContainsTheInstance() throws Exception {
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id,server_id,name,kind,instance_path,created_by,created_at)
                VALUES (10,11,'orders-pg','postgres','/srv/cloide/orders-pg',2,CURRENT_TIMESTAMP(6)),
                       (10,11,'other','redis-cache','/srv/other',2,CURRENT_TIMESTAMP(6)),
                       (10,11,'scratch','redis-persistent','/var/lib/redis',2,CURRENT_TIMESTAMP(6))
                """);
        var sampled = OffsetDateTime.of(2026, 12, 15, 1, 40, 0, 0, ZoneOffset.UTC);
        org.mockito.Mockito.when(metrics.latestResources(11L)).thenReturn(Optional.of(new ServerResourcesSnapshotVo(
                11L, sampled, List.of(
                        new DiskSampleVo("/", "root", 100L, 1L),
                        new DiskSampleVo("/srv/", "srv", 100L, 20L),
                        new DiskSampleVo("/srv2", "srv2", 100L, 99L),
                        new DiskSampleVo("/srv/cloide", "data", 100L, 7L)),
                List.of())));
        mvc.perform(get(OPS + "/topology")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].directoryFreeBytes").value(nullValue()))
                .andExpect(jsonPath("$.data[2].instancePath").value("/srv/cloide/orders-pg"))
                .andExpect(jsonPath("$.data[2].directoryFreeBytes").value(7))
                .andExpect(jsonPath("$.data[2].directorySampledAt").value("2026-12-15T01:40:00"))
                .andExpect(jsonPath("$.data[3].instancePath").value("/srv/other"))
                .andExpect(jsonPath("$.data[3].directoryFreeBytes").value(20))
                .andExpect(jsonPath("$.data[4].instancePath").value("/var/lib/redis"))
                .andExpect(jsonPath("$.data[4].directoryFreeBytes").value(1));
        jdbc.update("""
                INSERT INTO alert_records VALUES(54,11,'disk','warning','unread',91,85,'2026-11-12 10:05:00',NULL)
                """);
        var disk = new AlertRecordVo();
        disk.setId(54L);
        publisher.publishEvent(new AlertTriggeredEvent(11L, disk));
        mvc.perform(get(OPS + "/alerts/54"))
                .andExpect(jsonPath("$.data.middleware[0].directoryFreeBytes").value(7))
                .andExpect(jsonPath("$.data.middleware[1].directoryFreeBytes").value(20))
                .andExpect(jsonPath("$.data.middleware[2].directoryFreeBytes").value(1));
        mvc.perform(get(OPS + "/alerts/51")).andExpect(jsonPath("$.data.middleware.length()").value(0));
    }

    @Test void drainingNodeDoesNotHandOutAQueuedConnectionCheck() {
        jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (11,1,CURRENT_TIMESTAMP(6))");
        jdbc.update("""
                INSERT INTO project_connection_checks
                  (check_id,project_id,dependency_id,request_id,actor_id,app_server_id,listen_host,listen_port,
                   status,deadline,created_at)
                VALUES ('check-drain',10,1,?,2,11,'10.8.0.4',5432,'queued',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString());
        assertThat(checks.next(11L)).isEmpty();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM project_connection_checks WHERE check_id='check-drain'", String.class))
                .isEqualTo("cancelled");
        jdbc.update("""
                UPDATE project_connection_checks SET status='accepted', detail=NULL
                WHERE check_id='check-drain'
                """);
        var dispatched = checks.next(11L).orElseThrow();
        assertThat(dispatched.payload().get("check_id")).isEqualTo("check-drain");
    }

    private void backup(long instanceId, String evidence) {
        jdbc.update("""
                INSERT INTO project_middleware_operations
                  (operation_id,request_id,project_id,actor_id,server_id,instance_id,action,kind,mode,archive_path,
                   status,evidence_json,deadline,created_at,updated_at,finished_at)
                VALUES (?,?,10,2,11,?,'backup','postgres','logical','/mnt/backup/orders','succeeded',?,
                        CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), instanceId, evidence);
    }

    @Test void dependencyStaysInsideTheEnvironmentAndCanBeRemoved() throws Exception {
        jdbc.update("INSERT INTO users VALUES(5,'user','approved')");
        jdbc.update("INSERT INTO project_members VALUES(10,5,'viewer')");
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id,server_id,name,kind,instance_path,created_by,created_at)
                VALUES (10,11,'orders-pg','postgres','/srv/cloide/orders-pg',2,CURRENT_TIMESTAMP(6)),
                       (10,12,'orders-store','redis-persistent','/srv/cloide/orders-store',2,CURRENT_TIMESTAMP(6)),
                       (20,11,'other-pg','postgres','/srv/other/pg',4,CURRENT_TIMESTAMP(6))
                """);
        long postgres = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE project_id=10 AND name='orders-pg'", Long.class);
        long store = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE project_id=10 AND name='orders-store'", Long.class);
        long other = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE project_id=20 AND name='other-pg'", Long.class);
        login(3);
        var created = mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "api"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.environment").value("test"))
                .andExpect(jsonPath("$.data.service").value("api"))
                .andExpect(jsonPath("$.data.kind").value("postgres"))
                .andExpect(jsonPath("$.data.serverId").value(11))
                .andExpect(jsonPath("$.data.instancePath").value("/srv/cloide/orders-pg"))
                .andReturn();
        int id = com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");
        mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "api"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(id));
        mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(store, "test", "api"))).andExpect(status().isConflict());
        mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(other, "test", "api"))).andExpect(status().isNotFound());
        mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "missing"))).andExpect(status().isNotFound());
        mvc.perform(get(OPS + "/dependencies")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
        login(5);
        mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "api"))).andExpect(status().isForbidden());
        mvc.perform(get(OPS + "/dependencies")).andExpect(jsonPath("$.data.length()").value(1));
        login(4);
        mvc.perform(get(OPS + "/dependencies")).andExpect(status().isNotFound());
        login(3);
        mvc.perform(delete(OPS + "/dependencies/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(id));
        mvc.perform(delete(OPS + "/dependencies/" + id)).andExpect(status().isNotFound());
        mvc.perform(get(OPS + "/dependencies")).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test void releaseNodeDialsTheListenAddressReportedByTheBackup() throws Exception {
        jdbc.update("INSERT INTO users VALUES(5,'user','approved')");
        jdbc.update("INSERT INTO project_members VALUES(10,5,'viewer')");
        jdbc.update("INSERT INTO servers VALUES(13,'api',0,'online')");
        jdbc.update("INSERT INTO project_nodes VALUES(13,10,'test')");
        jdbc.update("""
                INSERT INTO project_releases(id,request_id,project_id,environment,service,server_id,generation,action,
                artifact_id,status,requested_by,created_at)
                VALUES ('rel-4',?,10,'test','api',13,4,'deploy',?,?,2,CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), jdbc.queryForObject(
                "SELECT artifact_id FROM project_releases WHERE id=?", String.class, later), "healthy");
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id,server_id,name,kind,instance_path,created_by,created_at)
                VALUES (10,11,'orders-pg','postgres','/srv/cloide/orders-pg',2,CURRENT_TIMESTAMP(6)),
                       (10,11,'bare','redis-cache','/srv/cloide/bare',2,CURRENT_TIMESTAMP(6))
                """);
        long postgres = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE name='orders-pg'", Long.class);
        long bare = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE name='bare'", Long.class);
        backup(postgres, "{\"sha256\":\"" + "ab".repeat(32) + "\",\"bytes\":4,\"listenHost\":\"10.8.0.4\",\"listenPort\":5432}");
        backup(bare, "{\"sha256\":\"" + "cd".repeat(32) + "\",\"bytes\":4}");
        login(3);
        long edge = dependencyId(mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "api"))).andExpect(status().isOk()));
        long missingListen = dependencyId(mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(bare, "test", "api"))).andExpect(status().isOk()));
        String request = UUID.randomUUID().toString();
        var created = mvc.perform(post(OPS + "/dependencies/" + edge + "/connection-checks")
                .contentType("application/json").content("{\"requestId\":\"" + request + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.appServerId").value(13))
                .andExpect(jsonPath("$.data.listenHost").value("10.8.0.4"))
                .andExpect(jsonPath("$.data.listenPort").value(5432))
                .andExpect(jsonPath("$.data.status").value("queued"))
                .andExpect(jsonPath("$.data.reachable").value(nullValue()));
        String checkId = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.checkId");
        mvc.perform(post(OPS + "/dependencies/" + edge + "/connection-checks")
                .contentType("application/json").content("{\"requestId\":\"" + request + "\"}"))
                .andExpect(jsonPath("$.data.checkId").value(checkId));
        var dispatched = checks.next(13L).orElseThrow();
        assertThat(dispatched.payload().get("host")).isEqualTo("10.8.0.4");
        assertThat(dispatched.payload().get("port")).isEqualTo(5432);
        assertThat(checks.next(11L)).isEmpty();
        assertThatThrownBy(() -> checks.finish(11L, checkId, true, null))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
        checks.finish(13L, checkId, false, "connection refused");
        assertThatThrownBy(() -> checks.finish(13L, checkId, true, null))
                .isInstanceOf(BusinessException.class);
        mvc.perform(get(OPS + "/dependencies/" + edge + "/connection-checks"))
                .andExpect(jsonPath("$.data[0].status").value("failed"))
                .andExpect(jsonPath("$.data[0].reachable").value(false))
                .andExpect(jsonPath("$.data[0].detail").value("connection refused"));
        mvc.perform(post(OPS + "/dependencies/" + missingListen + "/connection-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isConflict());
        login(5);
        mvc.perform(post(OPS + "/dependencies/" + edge + "/connection-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get(OPS + "/dependencies/" + edge + "/connection-checks"))
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test void releaseNodeCanDialAHostnameReportedByTheBackup() throws Exception {
        String hostname = "orders-db-" + "a".repeat(52) + ".test.internal";
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id,server_id,name,kind,instance_path,created_by,created_at)
                VALUES (10,11,'orders-dns','postgres','/srv/cloide/orders-dns',2,CURRENT_TIMESTAMP(6))
                """);
        long postgres = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE name='orders-dns'", Long.class);
        backup(postgres, "{\"sha256\":\"" + "ab".repeat(32) + "\",\"bytes\":4,\"listenHost\":\""
                + hostname + "\",\"listenPort\":5432}");
        login(3);
        long edge = dependencyId(mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "api"))).andExpect(status().isOk()));
        mvc.perform(post(OPS + "/dependencies/" + edge + "/connection-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.appServerId").value(11))
                .andExpect(jsonPath("$.data.listenHost").value(hostname))
                .andExpect(jsonPath("$.data.listenPort").value(5432));
        var dispatched = checks.next(11L).orElseThrow();
        assertThat(dispatched.payload().get("host")).isEqualTo(hostname);
        assertThat(dispatched.payload().get("port")).isEqualTo(5432);
    }

    @Test void consumerReleaseLeavesTheHttpNodeOnTheConnectionCheck() throws Exception {
        jdbc.update("INSERT INTO servers VALUES(13,'api',0,'online'),(14,'worker',0,'online')");
        jdbc.update("INSERT INTO project_nodes VALUES(13,10,'test'),(14,10,'test')");
        String artifact = jdbc.queryForObject(
                "SELECT artifact_id FROM project_releases WHERE id=?", String.class, later);
        jdbc.update("""
                INSERT INTO project_releases(id,request_id,project_id,environment,service,server_id,generation,action,
                artifact_id,status,requested_by,created_at,delivery)
                VALUES ('rel-http',?,10,'test','api',13,4,'deploy',?,'healthy',2,CURRENT_TIMESTAMP(6),'http'),
                       ('rel-consumer',?,10,'test','api',14,5,'deploy',?,'healthy',2,CURRENT_TIMESTAMP(6),'consumer')
                """, UUID.randomUUID().toString(), artifact, UUID.randomUUID().toString(), artifact);
        jdbc.update("INSERT INTO release_targets VALUES(10,'test','worker',1)");
        jdbc.update("""
                INSERT INTO project_releases(id,request_id,project_id,environment,service,server_id,generation,action,
                artifact_id,status,requested_by,created_at,delivery)
                VALUES ('rel-only-consumer',?,10,'test','worker',14,1,'deploy',?,'healthy',2,CURRENT_TIMESTAMP(6),'consumer')
                """, UUID.randomUUID().toString(), artifact);
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id,server_id,name,kind,instance_path,created_by,created_at)
                VALUES (10,11,'orders-pg','postgres','/srv/cloide/orders-pg',2,CURRENT_TIMESTAMP(6))
                """);
        long postgres = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE name='orders-pg'", Long.class);
        backup(postgres, "{\"sha256\":\"" + "ab".repeat(32) + "\",\"bytes\":4,\"listenHost\":\"10.8.0.4\",\"listenPort\":5432}");
        login(3);
        long api = dependencyId(mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "api"))).andExpect(status().isOk()));
        long worker = dependencyId(mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "worker"))).andExpect(status().isOk()));
        mvc.perform(post(OPS + "/dependencies/" + api + "/connection-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.appServerId").value(13));
        mvc.perform(post(OPS + "/dependencies/" + worker + "/connection-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.appServerId").value(14));
    }

    @Test void middlewareNodeAuthenticatesApplicationAccountWithoutAcceptingCallerResult() throws Exception {
        jdbc.update("INSERT INTO users VALUES(5,'user','approved')");
        jdbc.update("INSERT INTO project_members VALUES(10,5,'viewer')");
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id,server_id,name,kind,instance_path,created_by,created_at)
                VALUES (10,11,'orders-pg','postgres','/srv/cloide/orders-pg',2,CURRENT_TIMESTAMP(6))
                """);
        long postgres = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE name='orders-pg'", Long.class);
        login(3);
        long edge = dependencyId(mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(postgres, "test", "api"))).andExpect(status().isOk()));
        String request = UUID.randomUUID().toString();
        var created = mvc.perform(post(OPS + "/dependencies/" + edge + "/auth-checks")
                .contentType("application/json").content("{\"requestId\":\"" + request + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dependencyId").value(edge))
                .andExpect(jsonPath("$.data.middlewareServerId").value(11))
                .andExpect(jsonPath("$.data.instanceId").value(postgres))
                .andExpect(jsonPath("$.data.kind").value("postgres"))
                .andExpect(jsonPath("$.data.status").value("queued"))
                .andExpect(jsonPath("$.data.authenticated").value(nullValue()));
        String checkId = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.checkId");
        mvc.perform(post(OPS + "/dependencies/" + edge + "/auth-checks")
                .contentType("application/json").content("{\"requestId\":\"" + request + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkId").value(checkId));

        var dispatched = authChecks.next(11L).orElseThrow();
        assertThat(dispatched.type()).isEqualTo("middleware.auth_check");
        assertThat(dispatched.payload().get("check_id")).isEqualTo(checkId);
        assertThat(dispatched.payload().get("project_id")).isEqualTo(10L);
        assertThat(dispatched.payload().get("kind")).isEqualTo("postgres");
        assertThat(dispatched.payload().get("instance_path")).isEqualTo("/srv/cloide/orders-pg");
        assertThat((String) dispatched.payload().get("deadline")).endsWith("Z");
        assertThat(authChecks.next(12L)).isEmpty();

        authChecks.accepted(11L, checkId);
        assertThatThrownBy(() -> authChecks.finish(12L, checkId, true, null))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
        authChecks.finish(11L, checkId, false, "password authentication failed");
        authChecks.finish(11L, checkId, false, "password authentication failed");
        assertThatThrownBy(() -> authChecks.finish(11L, checkId, true, null))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.RESOURCE_CONFLICT);
        mvc.perform(get(OPS + "/dependencies/" + edge + "/auth-checks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].status").value("failed"))
                .andExpect(jsonPath("$.data[0].authenticated").value(false))
                .andExpect(jsonPath("$.data[0].detail").value("password authentication failed"));

        String successRequest = UUID.randomUUID().toString();
        var second = mvc.perform(post(OPS + "/dependencies/" + edge + "/auth-checks")
                .contentType("application/json").content("{\"requestId\":\"" + successRequest + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("queued"));
        String secondId = com.jayway.jsonpath.JsonPath.read(second.andReturn().getResponse().getContentAsString(),
                "$.data.checkId");
        authChecks.next(11L).orElseThrow();
        authChecks.accepted(11L, secondId);
        authChecks.finish(11L, secondId, true, "caller supplied detail is cleared");
        mvc.perform(get(OPS + "/dependencies/" + edge + "/auth-checks"))
                .andExpect(jsonPath("$.data[0].status").value("succeeded"))
                .andExpect(jsonPath("$.data[0].authenticated").value(true))
                .andExpect(jsonPath("$.data[0].detail").value(nullValue()));

        String latestRequest = UUID.randomUUID().toString();
        var latest = mvc.perform(post(OPS + "/dependencies/" + edge + "/auth-checks")
                .contentType("application/json").content("{\"requestId\":\"" + latestRequest + "\"}"))
                .andExpect(status().isOk());
        String latestId = com.jayway.jsonpath.JsonPath.read(latest.andReturn().getResponse().getContentAsString(),
                "$.data.checkId");
        jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (11,5,CURRENT_TIMESTAMP(6))");
        assertThat(authChecks.next(11L)).isEmpty();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM project_connection_auth_checks WHERE check_id=?", String.class, latestId))
                .isEqualTo("cancelled");
        assertThat(jdbc.queryForObject(
                "SELECT detail FROM project_connection_auth_checks WHERE check_id=?", String.class, latestId))
                .isEqualTo("node_draining");
        jdbc.update("DELETE FROM server_drains WHERE server_id=11");

        login(5);
        mvc.perform(post(OPS + "/dependencies/" + edge + "/auth-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get(OPS + "/dependencies/" + edge + "/auth-checks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));
        login(4);
        mvc.perform(get(OPS + "/dependencies/" + edge + "/auth-checks")).andExpect(status().isNotFound());
        mvc.perform(post(OPS + "/dependencies/" + edge + "/auth-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound());
    }

    @Test void missingInstanceAndDeadlineExpiryAreRecordedWithoutInventingACredentialResult() throws Exception {
        jdbc.update("INSERT INTO release_targets VALUES(10,'test','worker',3)");
        jdbc.update("""
                INSERT INTO project_middleware_instances
                  (project_id,server_id,name,kind,instance_path,created_by,created_at)
                VALUES (10,11,'orders-redis','redis-cache','/srv/cloide/orders-redis',2,CURRENT_TIMESTAMP(6)),
                       (10,11,'orders-mq','rabbitmq','/srv/cloide/orders-mq',2,CURRENT_TIMESTAMP(6))
                """);
        long redis = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE name='orders-redis'", Long.class);
        long mq = jdbc.queryForObject(
                "SELECT id FROM project_middleware_instances WHERE name='orders-mq'", Long.class);
        login(3);
        long missingEdge = dependencyId(mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(redis, "test", "api"))).andExpect(status().isOk()));
        long staleEdge = dependencyId(mvc.perform(post(OPS + "/dependencies").contentType("application/json")
                .content(dependency(mq, "test", "worker"))).andExpect(status().isOk()));
        var missing = mvc.perform(post(OPS + "/dependencies/" + missingEdge + "/auth-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());
        String missingId = com.jayway.jsonpath.JsonPath.read(missing.andReturn().getResponse().getContentAsString(),
                "$.data.checkId");
        mvc.perform(post(OPS + "/dependencies/" + staleEdge + "/auth-checks")
                .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());
        // 登记之后实例被移除：节点派发阶段只能明确失败，不能把未执行的检查当作成功。
        jdbc.update("DELETE FROM project_middleware_instances WHERE id=?", redis);
        assertThat(authChecks.next(11L).orElseThrow().payload().get("check_id")).isNotEqualTo(missingId);
        assertThat(jdbc.queryForObject(
                "SELECT status FROM project_connection_auth_checks WHERE check_id=?", String.class, missingId))
                .isEqualTo("failed");
        assertThat(jdbc.queryForObject(
                "SELECT detail FROM project_connection_auth_checks WHERE check_id=?", String.class, missingId))
                .isEqualTo("instance_not_found");
        assertThat(jdbc.queryForObject(
                "SELECT authenticated FROM project_connection_auth_checks WHERE check_id=?", Integer.class,
                missingId)).isZero();
        // 实例登记被移除后项目拓扑也不再认可这条依赖，因此列表返回不存在。
        mvc.perform(get(OPS + "/dependencies/" + missingEdge + "/auth-checks"))
                .andExpect(status().isNotFound());
        jdbc.update("""
                UPDATE project_connection_auth_checks SET deadline=?
                WHERE dependency_id=? AND status='queued'
                """, java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(10), staleEdge);
        authChecks.expireStale();
        mvc.perform(get(OPS + "/dependencies/" + staleEdge + "/auth-checks"))
                .andExpect(jsonPath("$.data[0].status").value("uncertain"))
                .andExpect(jsonPath("$.data[0].authenticated").value(nullValue()))
                .andExpect(jsonPath("$.data[0].detail").value("deadline_exceeded"));
    }

    private long dependencyId(ResultActions result) throws Exception {
        Number id = com.jayway.jsonpath.JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.data.id");
        return id.longValue();
    }

    private static String dependency(long instanceId, String environment, String service) {
        return """
                {"environment":"%s","service":"%s","instanceId":%d}
                """.formatted(environment, service, instanceId);
    }

    @Test void recordedReleasesBecomeAReviewableRepairAndDoNotRunUntilAccepted() throws Exception {
        jdbc.update("INSERT INTO users VALUES(5,'user','approved')");
        jdbc.update("INSERT INTO project_members VALUES(10,5,'viewer')");
        login(3);
        String request = UUID.randomUUID().toString();
        String body = "{\"requestId\":\"" + request + "\",\"suggestedAction\":\"rollback\",\"releaseId\":\"" + later + "\"}";
        var created = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json").content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suggestedAction").value("repair"))
                .andExpect(jsonPath("$.data.releaseId").value(current))
                .andExpect(jsonPath("$.data.commitSha").value("2".repeat(40)))
                .andExpect(jsonPath("$.data.source").value("rules"))
                .andExpect(jsonPath("$.data.logExcerpt").value(nullValue()))
                .andExpect(jsonPath("$.data.metricExcerpt").value(nullValue()))
                .andExpect(jsonPath("$.data.recoveryExcerpt").value(nullValue()))
                .andExpect(jsonPath("$.data.runtimeExcerpt").value(nullValue()))
                .andExpect(jsonPath("$.data.status").value("drafted"))
                .andExpect(jsonPath("$.data.actionId").value(nullValue()))
                .andExpect(jsonPath("$.data.summary", org.hamcrest.Matchers.containsString(later)));
        String diagnosisId = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.diagnosisId");
        mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + request + "\"}"))
                .andExpect(jsonPath("$.data.diagnosisId").value(diagnosisId));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isZero();
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isBadRequest());
        String accept = UUID.randomUUID().toString();
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + accept + "\",\"buildNode\":12}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("accepted"))
                .andExpect(jsonPath("$.data.releaseId").value(current));
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + accept + "\",\"buildNode\":12}"))
                .andExpect(jsonPath("$.data.status").value("accepted"));
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\",\"buildNode\":12}"))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT base_sha FROM project_coding_tasks", String.class)).isEqualTo("2".repeat(40));
        assertThat(jdbc.queryForObject("SELECT prompt FROM project_coding_tasks", String.class))
                .contains("没有调用模型").contains("投递方式 http").contains(current);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_alert_actions", Integer.class)).isOne();
        login(5);
        mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isForbidden());
        mvc.perform(get(OPS + "/alerts/51/diagnoses")).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].status").value("accepted"));
        login(4);
        mvc.perform(get(OPS + "/alerts/51/diagnoses")).andExpect(status().isNotFound());
    }

    @Test void rollbackDraftWaitsForAnOwnerAndAnUnrelatedAlertStaysObservable() throws Exception {
        jdbc.update("DELETE FROM project_releases WHERE id=?", later);
        login(3);
        var created = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suggestedAction").value("rollback"))
                .andExpect(jsonPath("$.data.releaseId").value(current));
        String diagnosisId = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.diagnosisId");
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isForbidden());
        login(2);
        String accept = UUID.randomUUID().toString();
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + accept + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("accepted"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_releases WHERE action='rollback' AND rollback_of=?",
                Integer.class, current)).isOne();
        jdbc.update("""
                INSERT INTO alert_records VALUES(54,12,'memory','warning','unread',91,90,'2026-11-12 10:00:00',NULL)
                """);
        var memory = new AlertRecordVo();
        memory.setId(54L);
        publisher.publishEvent(new AlertTriggeredEvent(12L, memory));
        var observed = mvc.perform(post(OPS + "/alerts/54/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(jsonPath("$.data.suggestedAction").value("observe"))
                .andExpect(jsonPath("$.data.releaseId").value(nullValue()));
        String observedId = com.jayway.jsonpath.JsonPath.read(observed.andReturn().getResponse().getContentAsString(),
                "$.data.diagnosisId");
        mvc.perform(post(OPS + "/alerts/54/diagnoses/" + observedId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isConflict());
        String reject = UUID.randomUUID().toString();
        mvc.perform(post(OPS + "/alerts/54/diagnoses/" + observedId + "/reject").contentType("application/json")
                .content("{\"requestId\":\"" + reject + "\"}"))
                .andExpect(jsonPath("$.data.status").value("rejected"));
        mvc.perform(post(OPS + "/alerts/54/diagnoses/" + observedId + "/reject").contentType("application/json")
                .content("{\"requestId\":\"" + reject + "\"}"))
                .andExpect(jsonPath("$.data.status").value("rejected"));
        mvc.perform(post(OPS + "/alerts/54/diagnoses/" + observedId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isConflict());
        login(3);
        mvc.perform(post(OPS + "/alerts/54/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + createdRequest(diagnosisId) + "\"}")).andExpect(status().isConflict());
    }

    private String createdRequest(String diagnosisId) {
        return jdbc.queryForObject("SELECT request_id FROM project_alert_diagnoses WHERE diagnosis_id=?",
                String.class, diagnosisId);
    }

    @Test void recordedHostSamplesInTheAlertWindowAreFrozenAndOtherNodesStayOut() throws Exception {
        jdbc.update("""
                INSERT INTO metrics(server_id,cpu_percent,memory_percent,disk_percent,load_avg,collected_at) VALUES
                (11,40,55,70,1.2,'2026-11-12 09:40:00'),
                (11,80,NULL,NULL,NULL,'2026-11-12 09:55:00'),
                (11,95,62,71,2,'2026-11-12 10:00:00'),
                (11,1,NULL,NULL,NULL,'2026-11-12 09:00:00'),
                (12,99,NULL,NULL,NULL,'2026-11-12 09:50:00')
                """);
        login(3);
        var created = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("rules"))
                .andExpect(jsonPath("$.data.metricExcerpt", org.hamcrest.Matchers.containsString("cpu 40")))
                .andExpect(jsonPath("$.data.metricExcerpt", org.hamcrest.Matchers.containsString("memory 55")))
                .andExpect(jsonPath("$.data.metricExcerpt", org.hamcrest.Matchers.containsString("cpu 80")))
                .andExpect(jsonPath("$.data.metricExcerpt", org.hamcrest.Matchers.containsString("cpu 95")))
                .andExpect(jsonPath("$.data.metricExcerpt", org.hamcrest.Matchers.containsString("load 1.2")));
        String excerpt = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.metricExcerpt");
        assertThat(excerpt).doesNotContain("cpu 1").doesNotContain("cpu 99");
        assertThat(excerpt.indexOf("cpu 40")).isLessThan(excerpt.indexOf("cpu 80"));
        assertThat(excerpt.indexOf("cpu 80")).isLessThan(excerpt.indexOf("cpu 95"));
        assertThat(modelMetrics.get()).isEqualTo(excerpt);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isZero();
    }

    @Test void recordedRuntimeObservationsInAlertWindowAreFrozenAndOtherNodesStayOut() throws Exception {
        jdbc.update("""
                INSERT INTO project_runtime_observations
                  (observation_id,project_id,server_id,environment,service,kind,numeric_value,log_excerpt,observed_at,created_at)
                VALUES
                  ('rr-error',10,11,'test','api','error_rate',12.5,NULL,'2026-11-12 09:45:00','2026-11-12 09:45:00'),
                  ('rr-backlog',10,11,'test','api','backlog',42,NULL,'2026-11-12 09:50:00','2026-11-12 09:50:00'),
                  ('rr-log',10,11,'test','api','node_log',NULL,
                   '2026-11-12 09:55:00 ERROR payment failed password=[secret]',
                   '2026-11-12 09:55:00','2026-11-12 09:55:00'),
                  ('rr-other-node',10,12,'test','api','error_rate',99,NULL,'2026-11-12 09:50:00','2026-11-12 09:50:00'),
                  ('rr-other-project',20,11,'prod','api','error_rate',88,NULL,'2026-11-12 09:50:00','2026-11-12 09:50:00'),
                  ('rr-old',10,11,'test','api','error_rate',77,NULL,'2026-11-12 09:00:00','2026-11-12 09:00:00')
                """);
        login(3);
        var created = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("rules"))
                .andExpect(jsonPath("$.data.runtimeExcerpt", org.hamcrest.Matchers.containsString(
                        "error_rate api 12.5%")))
                .andExpect(jsonPath("$.data.runtimeExcerpt", org.hamcrest.Matchers.containsString(
                        "backlog api 42")))
                .andExpect(jsonPath("$.data.runtimeExcerpt", org.hamcrest.Matchers.containsString(
                        "node_log api")))
                .andExpect(jsonPath("$.data.runtimeExcerpt", org.hamcrest.Matchers.containsString(
                        "password=[secret]")));
        String excerpt = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.runtimeExcerpt");
        assertThat(excerpt).doesNotContain("99").doesNotContain("88").doesNotContain("77")
                .doesNotContain("hunter2");
        assertThat(excerpt.indexOf("error_rate api 12.5%")).isLessThan(excerpt.indexOf("backlog api 42"));
        assertThat(excerpt.indexOf("backlog api 42")).isLessThan(excerpt.indexOf("node_log api"));
        assertThat(modelRuntime.get()).isEqualTo(excerpt);
    }

    @Test void recordedRestoreChecksForThisAlertAreFrozenWithoutPathsOrBusinessIds() throws Exception {
        String includedKey = "password=hunter2";
        jdbc.update("""
                INSERT INTO project_middleware_operations
                  (operation_id,request_id,project_id,actor_id,server_id,instance_id,action,kind,mode,archive_path,
                   target_path,status,evidence_json,alert_id,deadline,created_at,updated_at,finished_at)
                VALUES
                ('66666666-6666-6666-6666-666666666666',?,10,2,11,1,'restore','postgres','pitr','/mnt/backup/orders',
                 '/srv/cloide/orders-restored','succeeded',?,51,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),
                 CURRENT_TIMESTAMP(6),'2026-11-12 10:05:00'),
                ('77777777-7777-7777-7777-777777777777',?,10,2,11,1,'restore','rabbitmq','logical','/mnt/backup/mq',
                 '/srv/cloide/mq-restored','succeeded',?,51,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),
                 CURRENT_TIMESTAMP(6),'2026-11-12 10:06:00'),
                ('88888888-8888-8888-8888-888888888888',?,10,2,11,1,'restore','redis-persistent','logical',
                 '/mnt/backup/redis','/srv/cloide/redis-restored','succeeded',?,51,CURRENT_TIMESTAMP(6),
                 CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),'2026-11-12 10:07:00'),
                ('99999999-9999-9999-9999-999999999999',?,10,2,12,1,'restore','rabbitmq','logical','/mnt/other',
                 '/srv/other','succeeded','{"topologyVerified":true,"messageIds":["other-node"]}',51,
                 CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),'2026-11-12 10:08:00'),
                ('aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee',?,20,4,11,1,'restore','postgres','logical','/mnt/other-project',
                 '/srv/other','succeeded','{"sourceWritable":true,"restoredOrders":[9]}',51,CURRENT_TIMESTAMP(6),
                 CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),'2026-11-12 10:04:00'),
                ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',?,10,2,11,1,'backup','postgres','logical','/mnt/backup/secret',
                 NULL,'succeeded','{"sha256":"ab","bytes":1,"archiveLeak":"/mnt/backup/secret"}',51,
                 CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),'2026-11-12 10:03:00'),
                ('cccccccc-cccc-cccc-cccc-cccccccccccc',?,10,2,11,1,'restore','postgres','logical','/mnt/failed',
                 '/srv/failed','failed','{"sourceWritable":true,"restoredOrders":[4],"marker":"failed-only"}',51,
                 CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),'2026-11-12 10:02:00')
                """, UUID.randomUUID().toString(),
                "{\"sourceWritable\":true,\"sourceOrders\":[1,2,3],\"restoredOrders\":[1,2],\"excludedOrders\":[3],"
                        + "\"pointName\":\"cut\",\"replayedLsn\":\"0/ABCDEF\"}",
                UUID.randomUUID().toString(),
                "{\"topologyVerified\":true,\"messageIds\":[\"m-1\",\"m-2\"]}",
                UUID.randomUUID().toString(),
                "{\"keys\":[\"" + includedKey + "\"],\"ttlSeconds\":{\"" + includedKey + "\":30}}",
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                UUID.randomUUID().toString());
        login(3);
        String request = UUID.randomUUID().toString();
        var created = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + request + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("rules"))
                .andExpect(jsonPath("$.data.recoveryExcerpt", org.hamcrest.Matchers.containsString(
                        "postgres pitr restored 2 excluded 1 sourceWritable")))
                .andExpect(jsonPath("$.data.recoveryExcerpt", org.hamcrest.Matchers.containsString(
                        "rabbitmq topology messages 2")))
                .andExpect(jsonPath("$.data.recoveryExcerpt", org.hamcrest.Matchers.containsString(
                        "redis-persistent keys 1")));
        String excerpt = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.recoveryExcerpt");
        assertThat(excerpt).doesNotContain(includedKey).doesNotContain("m-1").doesNotContain("0/ABCDEF")
                .doesNotContain("/mnt/").doesNotContain("other-node").doesNotContain("archiveLeak")
                .doesNotContain("failed-only").doesNotContain("66666666");
        assertThat(excerpt.indexOf("restored 2")).isLessThan(excerpt.indexOf("messages 2"));
        assertThat(excerpt.indexOf("messages 2")).isLessThan(excerpt.indexOf("keys 1"));
        assertThat(modelRecovery.get()).isEqualTo(excerpt);
        jdbc.update("DELETE FROM project_middleware_operations WHERE operation_id='66666666-6666-6666-6666-666666666666'");
        mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + request + "\"}"))
                .andExpect(jsonPath("$.data.recoveryExcerpt").value(excerpt));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isZero();
    }

    @Test void redactedJobLogIsFrozenOnTheDraftAndOtherNodesStayOut() throws Exception {
        String job = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
        String laterJob = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
        jdbc.update("""
                INSERT INTO project_runs(job_id,project_id,server_id,environment,created_at)
                VALUES(?,10,11,'test','2026-11-12 09:50:00'),(?,10,11,'test','2026-11-12 09:55:00')
                """, job, laterJob);
        String unsafe = "磁盘写满 password=s3cret token:abc Bearer super-token "
                + "https://user:s3cret-url@example.test/path 11111111-1111-1111-1111-111111111111 " + "f".repeat(40);
        jdbc.update("INSERT INTO project_run_logs(job_id,seq,log_text) VALUES(?,1,?),(?,2,'随后恢复')", job, unsafe, job);
        jdbc.update("INSERT INTO project_run_logs(job_id,seq,log_text) VALUES(?,1,'尾部')", laterJob);
        jdbc.update("""
                INSERT INTO project_runs(job_id,project_id,server_id,environment,created_at) VALUES
                ('cccccccc-cccc-cccc-cccc-cccccccccccc',10,12,'dev','2026-11-12 09:50:00'),
                ('dddddddd-dddd-dddd-dddd-dddddddddddd',10,11,'prod','2026-11-12 09:50:00'),
                ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee',10,11,'test','2026-11-12 09:00:00'),
                ('ffffffff-ffff-ffff-ffff-ffffffffffff',20,11,'test','2026-11-12 09:50:00')
                """);
        jdbc.update("""
                INSERT INTO project_run_logs(job_id,seq,log_text) VALUES
                ('cccccccc-cccc-cccc-cccc-cccccccccccc',1,'别的节点'),
                ('dddddddd-dddd-dddd-dddd-dddddddddddd',1,'别的环境'),
                ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee',1,'太早'),
                ('ffffffff-ffff-ffff-ffff-ffffffffffff',1,'别的项目')
                """);
        login(3);
        var created = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("rules"))
                .andExpect(jsonPath("$.data.logExcerpt", org.hamcrest.Matchers.containsString("磁盘写满")))
                .andExpect(jsonPath("$.data.logExcerpt", org.hamcrest.Matchers.containsString("随后恢复")))
                .andExpect(jsonPath("$.data.logExcerpt", org.hamcrest.Matchers.containsString("尾部")))
                .andExpect(jsonPath("$.data.logExcerpt", org.hamcrest.Matchers.containsString("password=[secret]")))
                .andExpect(jsonPath("$.data.logExcerpt", org.hamcrest.Matchers.containsString("Bearer [secret]")))
                .andExpect(jsonPath("$.data.logExcerpt", org.hamcrest.Matchers.containsString("[id]")))
                .andExpect(jsonPath("$.data.logExcerpt", org.hamcrest.Matchers.containsString("[commit]")));
        String excerpt = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.logExcerpt");
        assertThat(excerpt).doesNotContain("s3cret").doesNotContain("super-token").doesNotContain("11111111")
                .doesNotContain("f".repeat(40)).doesNotContain("别的节点").doesNotContain("别的环境")
                .doesNotContain("太早").doesNotContain("别的项目").doesNotContain("user:s3cret-url");
        assertThat(excerpt.indexOf("磁盘写满")).isLessThan(excerpt.indexOf("随后恢复"));
        assertThat(excerpt.indexOf("随后恢复")).isLessThan(excerpt.indexOf("尾部"));
        assertThat(modelExcerpt.get()).isEqualTo(excerpt);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isZero();
    }

    @Test void modelChoosesOnlyARecordedReleaseAndOtherwiseTheRulesRemain() throws Exception {
        String modelSummary = "窗口内的健康发布 " + current + " 更可疑。";
        String modelReason = "建议把该发布回滚到上一健康版本。";
        modelChoice.set(new AlertDiagnosisAdvisor.Choice(current, "rollback", modelSummary, modelReason));
        login(3);
        var created = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\",\"suggestedAction\":\"repair\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("model"))
                .andExpect(jsonPath("$.data.suggestedAction").value("rollback"))
                .andExpect(jsonPath("$.data.releaseId").value(current))
                .andExpect(jsonPath("$.data.commitSha").value("2".repeat(40)))
                .andExpect(jsonPath("$.data.summary").value(modelSummary))
                .andExpect(jsonPath("$.data.status").value("drafted"));
        String diagnosisId = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.diagnosisId");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isZero();
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isForbidden());
        login(2);
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("accepted"));
        assertThat(jdbc.queryForObject("SELECT rationale FROM project_alert_actions", String.class)).isEqualTo(modelReason);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_releases WHERE action='rollback'", Integer.class)).isOne();
        login(3);
        modelChoice.set(new AlertDiagnosisAdvisor.Choice("00000000-0000-0000-0000-000000000000", "repair",
                "不存在的发布", "建议修复"));
        mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(jsonPath("$.data.source").value("rules"))
                .andExpect(jsonPath("$.data.suggestedAction").value("repair"))
                .andExpect(jsonPath("$.data.releaseId").value(current));
        modelChoice.set(new AlertDiagnosisAdvisor.Choice(current, "repair",
                "看 11111111-1111-1111-1111-111111111111", "建议修复"));
        mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(jsonPath("$.data.source").value("rules"));
        modelChoice.set(new AlertDiagnosisAdvisor.Choice(current, "repair", "提交对不上",
                "f".repeat(40)));
        mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(jsonPath("$.data.source").value("rules"));
        modelChoice.set(null);
        modelFails.set(true);
        mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(jsonPath("$.data.source").value("rules"))
                .andExpect(jsonPath("$.data.suggestedAction").value("repair"));
        modelFails.set(false);
        modelChoice.set(new AlertDiagnosisAdvisor.Choice(null, "observe", "先继续观察指标。", "不建立修复任务。"));
        var observed = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(jsonPath("$.data.source").value("model"))
                .andExpect(jsonPath("$.data.suggestedAction").value("observe"))
                .andExpect(jsonPath("$.data.releaseId").value(nullValue()));
        String observedId = com.jayway.jsonpath.JsonPath.read(observed.andReturn().getResponse().getContentAsString(),
                "$.data.diagnosisId");
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + observedId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\",\"buildNode\":12}"))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isZero();
    }

    @Test void aSecondDiagnosisForTheSameAlertStaysDraftedAfterOneAccept() throws Exception {
        login(3);
        var created = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suggestedAction").value("repair"));
        String diagnosisId = com.jayway.jsonpath.JsonPath.read(created.andReturn().getResponse().getContentAsString(),
                "$.data.diagnosisId");
        String accept = UUID.randomUUID().toString();
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + accept + "\",\"buildNode\":12}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("accepted"));
        var second = mvc.perform(post(OPS + "/alerts/51/diagnoses").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("drafted"))
                .andExpect(jsonPath("$.data.suggestedAction").value("repair"));
        String secondId = com.jayway.jsonpath.JsonPath.read(second.andReturn().getResponse().getContentAsString(),
                "$.data.diagnosisId");
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + secondId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\",\"buildNode\":12}"))
                .andExpect(status().isConflict());
        mvc.perform(get(OPS + "/alerts/51/diagnoses")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].diagnosisId").value(secondId))
                .andExpect(jsonPath("$.data[0].status").value("drafted"))
                .andExpect(jsonPath("$.data[1].status").value("accepted"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isOne();
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + diagnosisId + "/accept").contentType("application/json")
                .content("{\"requestId\":\"" + accept + "\",\"buildNode\":12}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("accepted"));
        mvc.perform(post(OPS + "/alerts/51/diagnoses/" + secondId + "/reject").contentType("application/json")
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("rejected"));
        action(UUID.randomUUID().toString(), "repair", current, 12L).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class)).isEqualTo(2);
    }

    @Test void repairPromptNamesTheFrozenDelivery() throws Exception {
        jdbc.update("UPDATE project_releases SET delivery='consumer' WHERE id=?", current);
        login(3);
        String consumerRequest = UUID.randomUUID().toString();
        action(consumerRequest, "repair", current, 12L).andExpect(status().isOk());
        assertThat(promptFor(consumerRequest)).contains("投递方式 consumer").contains(current)
                .doesNotContain("投递方式 http");
        jdbc.update("UPDATE project_releases SET delivery='' WHERE id=?", current);
        String blankRequest = UUID.randomUUID().toString();
        action(blankRequest, "repair", current, 12L).andExpect(status().isOk());
        assertThat(promptFor(blankRequest)).contains("投递方式 http").doesNotContain("投递方式 consumer");
    }

    private String promptFor(String requestId) {
        return jdbc.queryForObject("""
                SELECT t.prompt FROM project_coding_tasks t
                JOIN project_alert_actions a ON a.result_id=t.task_id
                WHERE a.request_id=?
                """, String.class, requestId);
    }

    @Test void idempotentRepairUsesVerifiedReleaseCommitAndRequiresDevelopmentNode() throws Exception {
        login(3);
        String request=UUID.randomUUID().toString();
        action(request,"repair",later,12L).andExpect(status().isConflict());
        action(request,"repair",current,30L).andExpect(status().isForbidden());
        action(request,"repair",current,12L).andExpect(status().isOk()).andExpect(jsonPath("$.data.resultStatus").value("queued"));
        action(request,"repair",current,12L).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_alert_actions",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT base_sha FROM project_coding_tasks",String.class)).isEqualTo("2".repeat(40));
        assertThat(jdbc.queryForObject("SELECT permission_mode FROM project_coding_tasks",String.class)).isEqualTo("build");
        action(UUID.randomUUID().toString(),"confirm_cause",later,null).andExpect(status().isForbidden());
    }

    @Test void humanEvidenceAndActualRollbackResultRemainAuditable() throws Exception {
        action(UUID.randomUUID().toString(),"confirm_cause",later,null).andExpect(status().isOk());
        String request=UUID.randomUUID().toString();
        action(request,"rollback",current,null).andExpect(status().isOk()).andExpect(jsonPath("$.data.resultStatus").value("queued"));
        action(request,"rollback",current,null).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_releases WHERE action='rollback' AND rollback_of=?",
                Integer.class,current)).isOne();
        mvc.perform(get(OPS+"/alerts/51")).andExpect(jsonPath("$.data.actions.length()").value(2));
        jdbc.update("DELETE FROM alert_records WHERE id=51");
        operations.pruneExpiredUnworkedAlerts();
        mvc.perform(get(OPS+"/alerts/51")).andExpect(jsonPath("$.data.alert.status").value("archived"))
                .andExpect(jsonPath("$.data.actions.length()").value(2));
    }

    private ResultActions action(String request,String action,String release,Long node) throws Exception {
        return mvc.perform(post(OPS+"/alerts/51/actions").contentType("application/json").content("""
                {"requestId":"%s","action":"%s","releaseId":"%s","buildNode":%s,"rationale":"核对交易探针与节点日志"}
                """.formatted(request,action,release,node)));
    }
}
