package cloide.server.module.operations;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.GlobalExceptionHandler;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * H2（MySQL 模式）由 Flyway 执行运行观测与保留策略真实迁移脚本，经 MockMvc 与服务层验证
 * 策略读写、角色权限、非法天数、有界分批清理、跨批游标、冻结诊断摘录保护和清除策略后停止清理。
 */
class ProjectObservationRetentionTests {
    private static final long PROJECT = 50L;
    private static final long OTHER_PROJECT = 51L;
    private static final long ADMIN = 1L;
    private static final long OWNER = 2L;
    private static final long DEVELOPER = 3L;
    private static final long VIEWER = 4L;
    private static final long OUTSIDER = 5L;
    private static final long PENDING = 6L;
    private static final String BASE = "/api/projects/50/observation-retention";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-16T10:00:00Z"), ZoneOffset.UTC);

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private JdbcTemplate jdbc;
    private ProjectObservationRetentionService retentions;
    private MockMvc mvc;
    @TempDir Path migrationDir;

    @BeforeEach
    void open() throws IOException {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        migrate(db);
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE projects(id BIGINT PRIMARY KEY);
                CREATE TABLE project_members(project_id BIGINT, user_id BIGINT, member_role VARCHAR(20),
                  PRIMARY KEY(project_id, user_id));
                """);
        jdbc.update("""
                INSERT INTO users VALUES (1,'admin','approved'),(2,'user','approved'),(3,'user','approved'),
                  (4,'user','approved'),(5,'user','approved'),(6,'user','pending')
                """);
        jdbc.update("INSERT INTO projects VALUES (50),(51)");
        jdbc.update("""
                INSERT INTO project_members VALUES (50,2,'owner'),(50,3,'developer'),(50,4,'viewer'),
                  (50,6,'owner'),(51,5,'developer')
                """);
        var access = new ProjectAccess(jdbc);
        retentions = new ProjectObservationRetentionService(jdbc, access, CLOCK);
        mvc = MockMvcBuilders.standaloneSetup(new ProjectObservationRetentionController(retentions))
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
                "V80__project_alert_diagnoses.sql",
                "V101__project_runtime_observations.sql",
                "V113__project_observation_retentions.sql")) {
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

    @Test
    void unconfiguredPolicyDefaultsToEmptyAndOwnerCanSetUpdateAndClear() throws Exception {
        mvc.perform(get(BASE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.projectId").value(PROJECT))
                .andExpect(jsonPath("$.data.retentionDays").value(nullValue()))
                .andExpect(jsonPath("$.data.updatedBy").value(nullValue()))
                .andExpect(jsonPath("$.data.updatedAt").value(nullValue()));

        mvc.perform(put(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"retentionDays\":30}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.retentionDays").value(30))
                .andExpect(jsonPath("$.data.updatedBy").value(OWNER))
                .andExpect(jsonPath("$.data.updatedAt").value("2026-12-16T10:00:00"));
        mvc.perform(get(BASE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.retentionDays").value(30));

        mvc.perform(put(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"retentionDays\":7}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.retentionDays").value(7))
                .andExpect(jsonPath("$.data.updatedBy").value(OWNER));
        assertEquals(1, count("SELECT COUNT(*) FROM project_observation_retentions WHERE project_id=?", PROJECT));

        mvc.perform(delete(BASE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.projectId").value(PROJECT))
                .andExpect(jsonPath("$.data.retentionDays").value(nullValue()));
        mvc.perform(get(BASE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.retentionDays").value(nullValue()));
        mvc.perform(delete(BASE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.retentionDays").value(nullValue()));
        assertEquals(0, count("SELECT COUNT(*) FROM project_observation_retentions WHERE project_id=?", PROJECT));
    }

    @Test
    void viewerReadsButViewerAndDeveloperWritesAreForbidden() throws Exception {
        retentions.set(PROJECT, 30);
        login(VIEWER);
        mvc.perform(get(BASE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.retentionDays").value(30));
        mvc.perform(put(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"retentionDays\":60}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(40300));
        mvc.perform(delete(BASE)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
        login(DEVELOPER);
        mvc.perform(get(BASE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.retentionDays").value(30));
        mvc.perform(put(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"retentionDays\":60}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(40300));
        mvc.perform(delete(BASE)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
        assertEquals(30, retentions.get(PROJECT).retentionDays());

        login(ADMIN);
        mvc.perform(put(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"retentionDays\":45}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.updatedBy").value(ADMIN));

        login(OUTSIDER);
        mvc.perform(get(BASE)).andExpect(status().isNotFound());
        login(PENDING);
        mvc.perform(get(BASE)).andExpect(status().isForbidden());
    }

    @Test
    void unauthenticatedRequestsAreRejectedWithUnauthorized() throws Exception {
        SecurityContextHolder.clearContext();
        mvc.perform(get(BASE)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
        mvc.perform(put(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"retentionDays\":30}"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(40100));
        mvc.perform(delete(BASE)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
        assertEquals(0, count("SELECT COUNT(*) FROM project_observation_retentions"));
    }

    @Test
    void invalidRetentionDaysReturnBadRequestAndPreserveExistingPolicy() throws Exception {
        retentions.set(PROJECT, 30);
        for (String body : List.of(
                "{\"retentionDays\":0}",
                "{\"retentionDays\":-1}",
                "{\"retentionDays\":3651}",
                "{\"retentionDays\":null}")) {
            mvc.perform(put(BASE).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(40002));
        }
        assertEquals(30, retentions.get(PROJECT).retentionDays());
        assertEquals(1, count("SELECT COUNT(*) FROM project_observation_retentions WHERE project_id=?", PROJECT));
    }

    @Test
    void cleanupDeletesOnlyExpiredObservationsOfConfiguredProjectsAndKeepsFrozenExcerpt() {
        retentions.set(PROJECT, 30);
        String expired = observation(PROJECT, "2026-11-01T00:00:00");
        String boundary = observation(PROJECT, "2026-11-16T10:00:00");
        String fresh = observation(PROJECT, "2026-12-10T00:00:00");
        String unconfigured = observation(OTHER_PROJECT, "2026-11-01T00:00:00");
        String excerpt = "ERROR payment failed password=[secret]";
        diagnosis(PROJECT, excerpt);

        var result = retentions.cleanupExpired();

        assertEquals(new ProjectObservationRetentionService.Cleanup(1, 1, 1), result);
        assertEquals(0, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", expired));
        assertEquals(1, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", boundary));
        assertEquals(1, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", fresh));
        assertEquals(1, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", unconfigured));
        assertEquals(1, count("SELECT COUNT(*) FROM project_alert_diagnoses WHERE project_id=?", PROJECT));
        assertEquals(excerpt, jdbc.queryForObject(
                "SELECT runtime_excerpt FROM project_alert_diagnoses WHERE project_id=?", String.class, PROJECT));
        assertEquals(new ProjectObservationRetentionService.Cleanup(1, 0, 0), retentions.cleanupExpired());
    }

    @Test
    void cleanupAdvancesPrimaryKeyCursorAcrossMultipleBatchesAndKeepsFreshRows() {
        retentions.set(PROJECT, 30);
        for (int index = 0; index < 700; index++) {
            observation(PROJECT, "2026-11-01T00:00:00");
        }
        List<String> fresh = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            fresh.add(observation(PROJECT, "2026-12-10T00:00:00"));
        }
        for (int index = 0; index < 500; index++) {
            observation(PROJECT, "2026-11-02T00:00:00");
        }

        var result = retentions.cleanupExpired();

        assertEquals(new ProjectObservationRetentionService.Cleanup(1, 1, 1200), result);
        assertEquals(5, count("SELECT COUNT(*) FROM project_runtime_observations WHERE project_id=?", PROJECT));
        for (String kept : fresh) {
            assertEquals(1, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", kept));
        }
        assertEquals(0, count("""
                SELECT COUNT(*) FROM project_runtime_observations
                WHERE project_id=? AND observed_at < ?
                """, PROJECT, LocalDateTime.parse("2026-11-16T10:00:00")));
    }

    @Test
    void clearingPolicyStopsSubsequentCleanup() throws Exception {
        mvc.perform(put(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"retentionDays\":30}"))
                .andExpect(status().isOk());
        String firstExpired = observation(PROJECT, "2026-11-01T00:00:00");
        assertEquals(new ProjectObservationRetentionService.Cleanup(1, 1, 1), retentions.cleanupExpired());
        assertEquals(0, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", firstExpired));

        String afterClear = observation(PROJECT, "2026-11-01T00:00:00");
        mvc.perform(delete(BASE)).andExpect(status().isOk());
        assertEquals(new ProjectObservationRetentionService.Cleanup(0, 0, 0), retentions.cleanupExpired());
        assertEquals(1, count("SELECT COUNT(*) FROM project_runtime_observations WHERE observation_id=?", afterClear));
    }

    private String observation(long project, String observedAt) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_runtime_observations
                  (observation_id,project_id,server_id,environment,service,kind,numeric_value,log_excerpt,
                   observed_at,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, id, project, 11, "test", "api", "backlog", 1, null,
                LocalDateTime.parse(observedAt), CLOCK.instant().atOffset(ZoneOffset.UTC).toLocalDateTime());
        return id;
    }

    private void diagnosis(long project, String excerpt) {
        jdbc.update("""
                INSERT INTO project_alert_diagnoses
                  (diagnosis_id,project_id,alert_id,request_id,actor_id,release_id,service,commit_sha,
                   suggested_action,summary,rationale,source,status,action_id,decision_request_id,decided_by,
                   created_at,decided_at,runtime_excerpt)
                VALUES (?,?,?,?,?,NULL,NULL,NULL,'observe',?,?,'rules','drafted',NULL,NULL,NULL,?,NULL,?)
                """, UUID.randomUUID().toString(), project, 51, UUID.randomUUID().toString(), OWNER,
                "Observation summary", "Observation rationale", LocalDateTime.parse("2026-12-16T10:00:00"),
                excerpt);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
