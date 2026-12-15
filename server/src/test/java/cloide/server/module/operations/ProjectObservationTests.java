package cloide.server.module.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.GlobalExceptionHandler;
import cloide.server.websocket.AgentAuthenticationService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ProjectObservationTests {
    private static final long SERVER = 11L;
    private JdbcTemplate jdbc;
    private AgentAuthenticationService authentication;
    private ProjectObservationService service;
    private MockMvc mvc;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT NOT NULL)");
        jdbc.execute("""
                CREATE TABLE project_nodes(project_id BIGINT NOT NULL, server_id BIGINT NOT NULL,
                  environment VARCHAR(20) NOT NULL)
                """);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V80__project_alert_diagnoses.sql"),
                new ClassPathResource("db/migration/V101__project_runtime_observations.sql")).execute(db);
        jdbc.update("INSERT INTO servers VALUES (11,0),(12,0)");
        jdbc.update("INSERT INTO project_nodes VALUES (10,11,'test'),(20,12,'prod')");
        var json = new ObjectMapper().registerModule(new JavaTimeModule());
        json.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        json.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        authentication = mock(AgentAuthenticationService.class);
        when(authentication.authenticate(SERVER, "node-token")).thenReturn(null);
        service = new ProjectObservationService(jdbc,
                Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC));
        var controller = new ProjectObservationController(authentication, service);
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler(60L))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json)).build();
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void nodeReportsErrorRateBacklogAndRedactedNodeLogIdempotently() throws Exception {
        String errorId = UUID.randomUUID().toString();
        String backlogId = UUID.randomUUID().toString();
        String logId = UUID.randomUUID().toString();
        String body = """
                {"observations":[
                  {"observationId":"%s","projectId":10,"environment":"test","service":"api","kind":"error_rate",
                   "value":12.5,"observedAt":"2026-12-15T09:55:00Z"},
                  {"observationId":"%s","projectId":10,"environment":"test","service":"api","kind":"backlog",
                   "value":42,"observedAt":"2026-12-15T09:56:00Z"},
                  {"observationId":"%s","projectId":10,"environment":"test","service":"api","kind":"node_log",
                   "text":"ERROR payment failed password=hunter2 token=abc","observedAt":"2026-12-15T09:57:00Z"}
                ]}
                """.formatted(errorId, backlogId, logId);
        mvc.perform(post("/api/release-agent/observations?serverId=11")
                .header("X-Agent-Token", "node-token").contentType("application/json").content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accepted").value(3))
                .andExpect(jsonPath("$.data.replayed").value(0));
        mvc.perform(post("/api/release-agent/observations?serverId=11")
                .header("X-Agent-Token", "node-token").contentType("application/json").content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accepted").value(0))
                .andExpect(jsonPath("$.data.replayed").value(3));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_runtime_observations", Integer.class))
                .isEqualTo(3);
        String stored = jdbc.queryForObject("""
                SELECT log_excerpt FROM project_runtime_observations WHERE observation_id=?
                """, String.class, logId);
        assertThat(stored).contains("password=[secret]").contains("token=[secret]").doesNotContain("hunter2");

        String conflict = body.replace("\"value\":12.5", "\"value\":13.5");
        mvc.perform(post("/api/release-agent/observations?serverId=11")
                .header("X-Agent-Token", "node-token").contentType("application/json").content(conflict))
                .andExpect(status().isConflict());
    }

    @Test
    void rejectsInvalidValuesWrongProjectAndInvalidToken() throws Exception {
        String valid = """
                {"observations":[
                  {"observationId":"%s","projectId":10,"environment":"test","service":"api","kind":"backlog",
                   "value":1,"observedAt":"2026-12-15T09:55:00Z"}]}
                """;
        mvc.perform(post("/api/release-agent/observations?serverId=11")
                .header("X-Agent-Token", "node-token").contentType("application/json")
                .content(valid.formatted(UUID.randomUUID())))
                .andExpect(status().isOk());
        String badValue = """
                {"observations":[
                  {"observationId":"%s","projectId":10,"environment":"test","service":"api","kind":"backlog",
                   "value":1.5,"observedAt":"2026-12-15T09:55:00Z"}]}
                """;
        mvc.perform(post("/api/release-agent/observations?serverId=11")
                .header("X-Agent-Token", "node-token").contentType("application/json")
                .content(badValue.formatted(UUID.randomUUID())))
                .andExpect(status().isBadRequest());
        String otherProject = """
                {"observations":[
                  {"observationId":"%s","projectId":20,"environment":"prod","service":"api","kind":"error_rate",
                   "value":1,"observedAt":"2026-12-15T09:55:00Z"}]}
                """;
        mvc.perform(post("/api/release-agent/observations?serverId=11")
                .header("X-Agent-Token", "node-token").contentType("application/json")
                .content(otherProject.formatted(UUID.randomUUID())))
                .andExpect(status().isForbidden());
        when(authentication.authenticate(SERVER, "bad-token"))
                .thenThrow(new BusinessException(ErrorCode.UNAUTHORIZED));
        mvc.perform(post("/api/release-agent/observations?serverId=11")
                .header("X-Agent-Token", "bad-token").contentType("application/json")
                .content(valid.formatted(UUID.randomUUID())))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_runtime_observations", Integer.class))
                .isEqualTo(1);
    }
}
