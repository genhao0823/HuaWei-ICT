package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.DeploymentManifestService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class RepositoryManifestDraftTests {
    private static final long PROJECT = 50L, REMOTE = 8L, ACTOR = 5L;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private FakeGitHubApp app;
    private RepositoryManifestDraftService drafts;
    private DeploymentManifestService manifests;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE projects(id BIGINT PRIMARY KEY, name VARCHAR(100))");
        jdbc.update("INSERT INTO projects VALUES (50,'orders')");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V59__repository_entry_origin.sql"),
                new ClassPathResource("db/migration/V93__project_deployment_manifests.sql")).execute(db);
        jdbc.update("""
                INSERT INTO project_github_repositories
                  (project_id,remote_id,owner_name,repo_name,default_branch,installation_id,linked_by)
                VALUES (50,8,'acme','orders','main',17,5)
                """);
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id,remote_id,owner_name,repo_name,default_branch,installation_id,generation,active,linked_by,
                   entry_mode,template_full_name,creation_request_id)
                VALUES (50,8,'acme','orders','main',17,1,1,5,'import',NULL,NULL)
                """);
        when(access.principal()).thenReturn(new AuthenticatedUser(ACTOR, "developer", "user", "approved", null, null));
        app = new FakeGitHubApp(json);
        drafts = new RepositoryManifestDraftService(jdbc, access, app, json);
        manifests = new DeploymentManifestService(jdbc, access, json, clock);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void draftDetectsSupportedModulesReportsUnresolvedAndCanBeConfirmed() {
        String pom = """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId></parent>
                  <artifactId>orders-api</artifactId>
                  <version>0.0.1</version>
                </project>
                """;
        app.tree("""
                {"tree":[
                  {"path":"pom.xml","type":"blob","sha":"1111111111111111111111111111111111111111"},
                  {"path":"web/package.json","type":"blob","sha":"2222222222222222222222222222222222222222"},
                  {"path":"web/pnpm-lock.yaml","type":"blob","sha":"3333333333333333333333333333333333333333"},
                  {"path":"docs/package.json","type":"blob","sha":"4444444444444444444444444444444444444444"},
                  {"path":"libs/bad/pom.xml","type":"blob","sha":"5555555555555555555555555555555555555555"},
                  {"path":"node_modules/pkg/package.json","type":"blob","sha":"6666666666666666666666666666666666666666"},
                  {"path":"deep/a/b/c/pom.xml","type":"blob","sha":"7777777777777777777777777777777777777777"},
                  {"path":"README.md","type":"blob","sha":"8888888888888888888888888888888888888888"}
                ],"truncated":false}
                """);
        app.blob("1".repeat(40), pom);
        app.blob("2".repeat(40), "{\"dependencies\":{\"react\":\"19\"},\"scripts\":{\"build\":\"vite build\"}}");
        app.blob("3".repeat(40), "lock");
        app.blob("4".repeat(40), "{\"dependencies\":{},\"scripts\":{}}");
        app.blob("5".repeat(40), "<project><artifactId>plain-lib</artifactId></project>");

        var draft = drafts.draft(PROJECT, REMOTE);

        verify(access).requireDeveloper(PROJECT);
        assertEquals("cloide.dev/v1alpha1", draft.manifest().path("apiVersion").asText());
        assertEquals("orders", draft.manifest().path("project").asText());
        JsonNode services = draft.manifest().path("services");
        assertEquals(2, services.size());
        assertTrue(services.has("orders-api"));
        assertTrue(services.has("web-web"));
        assertEquals("java-jar", services.path("orders-api").path("kind").asText());
        assertEquals(".", services.path("orders-api").path("source").asText());
        assertEquals("target/orders-api-0.0.1.jar", services.path("orders-api").path("artifact").asText());
        assertEquals("mvn", services.path("orders-api").path("build").path(0).asText());
        assertEquals("static-tar", services.path("web-web").path("kind").asText());
        assertEquals("web", services.path("web-web").path("source").asText());
        assertEquals("pnpm", services.path("web-web").path("build").path(0).asText());
        assertEquals("dist", services.path("web-web").path("artifact").asText());
        assertEquals(List.of("orders-api", "web-web"), json.convertValue(
                draft.manifest().path("release").path("order"), List.class));
        assertTrue(draft.unresolved().contains("docs/package.json: 未识别为 React 静态站点模块"));
        assertTrue(draft.unresolved().contains("libs/bad/pom.xml: 未识别为 Spring Boot JAR 模块"));
        assertTrue(draft.unresolved().stream().noneMatch(text -> text.contains("node_modules")));
        // 超出深度限制的 deep/a/b/c/pom.xml 不应作为模块读取。

        UUID request = UUID.randomUUID();
        var first = manifests.confirm(PROJECT, request, null, draft.manifest());
        assertEquals(1, first.version());
        assertEquals(first, manifests.confirm(PROJECT, request, null, draft.manifest()));
        assertEquals("orders-api", first.manifest().path("services").fieldNames().next());
    }

    @Test
    void truncatedTreeAndMissingDescriptorsBecomeUnresolvedInsteadOfInventingServices() {
        app.tree("""
                {"tree":[{"path":"pom.xml","type":"blob","sha":"%s"},
                         {"path":"package.json","type":"blob","sha":"%s"}],"truncated":true}
                """.formatted("1".repeat(40), "9".repeat(40)));
        app.blob("1".repeat(40), "not xml");
        var draft = drafts.draft(PROJECT, REMOTE);
        assertTrue(draft.truncated());
        assertEquals(0, draft.manifest().path("services").size());
        assertTrue(draft.unresolved().stream().anyMatch(text -> text.contains("被截断")));
        assertTrue(draft.unresolved().stream().anyMatch(text -> text.contains("pom.xml 无法解析")));
        assertTrue(draft.unresolved().stream().anyMatch(text -> text.contains("描述文件不存在")));
        assertEquals(0, draft.manifest().path("release").path("order").size());
    }

    @Test
    void rejectsUnboundRepositoryWrongInstallationAndUnsupportedSlugPaths() {
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> drafts.draft(PROJECT, 99L)).getErrorCode());
        app.install = 18L;
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> drafts.draft(PROJECT, REMOTE)).getErrorCode());
        app.install = 17L;
        app.tree("""
                {"tree":[{"path":"api/pom.xml","type":"blob","sha":"%s"},
                         {"path":"other/pom.xml","type":"blob","sha":"%s"}],"truncated":false}
                """.formatted("1".repeat(40), "2".repeat(40)));
        app.blob("1".repeat(40), "<project><artifactId>x</artifactId><packaging>jar</packaging></project>");
        app.blob("2".repeat(40), "<project><artifactId>y</artifactId></project>");
        var draft = drafts.draft(PROJECT, REMOTE);
        assertEquals(0, draft.manifest().path("services").size());
        assertTrue(draft.unresolved().size() >= 1);
        assertEquals("app-123", RepositoryManifestDraftService.slug("123"));
        assertEquals("a".repeat(63), RepositoryManifestDraftService.slug("a".repeat(63)));
    }

    static final class FakeGitHubApp extends GitHubApp {
        long install = 17L;
        private final ObjectMapper mapper;
        private final Map<String, JsonNode> blobs = new LinkedHashMap<>();
        private JsonNode tree;

        FakeGitHubApp(ObjectMapper mapper) {
            super(mapper, Clock.systemUTC(), URI.create("http://127.0.0.1"), "1", "", 17L,
                    "acme", "acme/template", "");
            this.mapper = mapper;
            try {
                this.tree = mapper.readTree("{\"tree\":[{\"path\":\"pom.xml\",\"type\":\"blob\",\"sha\":\""
                        + "1".repeat(40) + "\"}],\"truncated\":false}");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        void tree(String raw) {
            try {
                this.tree = mapper.readTree(raw);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        void blob(String sha, String text) {
            var node = mapper.createObjectNode();
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            node.put("size", bytes.length);
            node.put("encoding", "base64");
            node.put("content", Base64.getEncoder().encodeToString(bytes));
            blobs.put(sha, node);
        }

        @Override long installation() { return install; }
        @Override String token(Map<String, String> permissions, Long repoId, String repoName) { return "token"; }
        @Override String resolveRef(String owner, String repo, String ref, String token) { return "a".repeat(40); }
        @Override String treeOf(String owner, String repo, String commitSha, String token) { return "b".repeat(40); }

        @Override
        JsonNode call(String method, String path, String token, Object body, int... accepted) {
            if (path.equals("/repos/acme/orders/git/trees/" + "b".repeat(40) + "?recursive=1")) {
                return tree;
            }
            String marker = "/git/blobs/";
            int index = path.indexOf(marker);
            if (index >= 0) {
                String sha = path.substring(index + marker.length());
                JsonNode found = blobs.get(sha);
                return found == null ? mapper.nullNode() : found;
            }
            throw new AssertionError("unexpected GitHub call " + method + " " + path);
        }
    }
}
