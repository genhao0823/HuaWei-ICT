package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.coding.CodingService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.*;
import io.jsonwebtoken.Jwts;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** 用真实 HTTP 验证签名和 GitHub REST 交互；只绑定回环。 */
class GitHubIntegrationTests {
    @TempDir Path temp;
    private static final String BASE="1".repeat(40), TREE="2".repeat(40), NEW_TREE="3".repeat(40), HEAD="4".repeat(40);
    private final ObjectMapper json=new ObjectMapper();
    private final UUID taskId=UUID.randomUUID();
    private final CodingService coding=mock(CodingService.class);
    private final ProjectAccess access=mock(ProjectAccess.class);
    private final AtomicReference<Throwable> failure=new AtomicReference<>();
    private JdbcTemplate jdbc;
    private HttpServer server;
    private RepositoryService service;
    private GitHubApp app;
    private KeyPair keys;
    private volatile boolean branch,pull;
    private volatile long ordersRemoteId=8;
    private String created;
    private int createdBranches,createdPulls;

    @BeforeEach void start() throws Exception {
        var db=new JdbcDataSource();
        db.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc=new JdbcTemplate(db);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V59__repository_entry_origin.sql")).execute(db);
        var gen=KeyPairGenerator.getInstance("RSA");gen.initialize(2048);keys=gen.generateKeyPair();
        var pem=temp.resolve("app.pem");
        Files.writeString(pem,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----");
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",this::serve);
        server.start();
        app=new GitHubApp(json,Clock.systemUTC(),URI.create("http://127.0.0.1:"+server.getAddress().getPort()),
                "91",pem.toString(),17,"acme","acme/template","fixture-secret");
        var task=new CodingService.Task(taskId.toString(),1,11,5,"orders",BASE,"change","build",false,"ready_for_review",2,null,null,null,null,null);
        when(coding.get(1,taskId)).thenReturn(task);
        when(coding.events(1,taskId,0)).thenReturn(List.of(new CodingService.Event(1,json.valueToTree(Map.of(
                "type","change","path","hello.txt","beforeHash","missing","afterHash",GitHubApp.sha("done".getBytes()),"content","done")))));
        when(access.principal()).thenReturn(new AuthenticatedUser(5L,"operator","admin","approved",null,null));
        service=new RepositoryService(jdbc,access,app,new TaskBranch(app,coding),coding,json,
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(db)));
    }
    @AfterEach void stop() {
        if(server!=null) server.stop(0);
        if(jdbc!=null) jdbc.execute("SHUTDOWN");
        if(failure.get()!=null) throw new AssertionError(failure.get());
    }
    private void reply(HttpExchange e,int code,Object data) throws Exception {
        byte[] bytes=json.writeValueAsBytes(data); e.sendResponseHeaders(code,bytes.length);e.getResponseBody().write(bytes);
    }
    private Map<String,Object> repo(long id,String name) {
        return Map.of("id",id,"name",name,"owner",Map.of("login","acme"),"private",true,"default_branch","main",
                "description",created==null?"":created);
    }
    private Map<String,Object> pr() {
        return Map.of("number",9,"state","open","updated_at","2026-11-12T01:02:00Z","head",Map.of("sha",HEAD),"base",Map.of("ref","main"));
    }
    private void serve(HttpExchange e) {
        try {
            String p=e.getRequestURI().getPath(),method=e.getRequestMethod();
            JsonNode body=json.readTree(e.getRequestBody().readAllBytes());
            String auth=e.getRequestHeaders().getFirst("Authorization");
            if(p.equals("/app/installations/17/access_tokens")) {
                var claims=Jwts.parser().verifyWith(keys.getPublic()).build().parseSignedClaims(auth.substring(7)).getPayload();
                assertEquals("91",claims.getIssuer());assertTrue(claims.getExpiration().toInstant().isAfter(Instant.now()));
                if(body.path("permissions").has("pull_requests")) assertEquals(8,body.path("repository_ids").get(0).asInt());
                reply(e,201,Map.of("token","short-lived")); return;
            }
            assertEquals("Bearer short-lived",auth);
            if(p.equals("/installation/repositories")) reply(e,200,Map.of("total_count",3,"repositories",List.of(
                    repo(8,"orders"),repo(9,"new"),
                    Map.of("id",10,"name","foreign","owner",Map.of("login","other"),
                            "private",true,"default_branch","main"))));
            else if(p.equals("/repos/acme/orders")) reply(e,200,repo(ordersRemoteId,"orders"));
            else if(p.equals("/repos/acme/new")) reply(e,created==null?404:200,repo(9,"new"));
            else if(p.equals("/repos/acme/template/generate")) {
                assertTrue(body.path("private").asBoolean());created=body.get("description").asText();reply(e,201,repo(9,"new"));
            } else if(p.endsWith("/git/commits/"+BASE)) reply(e,200,Map.of("tree",Map.of("sha",TREE)));
            else if(p.endsWith("/git/trees/"+TREE) && "recursive=1".equals(e.getRequestURI().getQuery())) {
                String sha="5".repeat(40);
                reply(e,200,Map.of("tree",List.of(Map.of("path","pom.xml","type","blob","sha",sha)),"truncated",false));
            } else if(p.contains("/git/blobs/")) {
                String content="<project><parent><artifactId>spring-boot-starter-parent</artifactId></parent><artifactId>orders-api</artifactId><version>1.0</version></project>";
                reply(e,200,Map.of("size",content.getBytes(StandardCharsets.UTF_8).length,"encoding","base64",
                        "content",Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8))));
            } else if(p.endsWith("/git/trees/"+TREE)) reply(e,200,Map.of("tree",List.of(),"truncated",false));
            else if(p.endsWith("/git/trees")) {
                assertEquals(TREE,body.path("base_tree").asText());assertEquals("done",body.path("tree").get(0).path("content").asText());
                reply(e,201,Map.of("sha",NEW_TREE));
            } else if(p.endsWith("/git/ref/heads/cloide/task-"+taskId)) reply(e,branch?200:404,Map.of("object",Map.of("sha",HEAD)));
            else if(p.endsWith("/git/ref/heads/main")) reply(e,200,Map.of("object",Map.of("sha",BASE)));
            else if(p.endsWith("/git/commits")) {assertEquals(BASE,body.path("parents").get(0).asText());reply(e,201,Map.of("sha",HEAD));}
            else if(p.endsWith("/git/refs")) {
                assertEquals("refs/heads/cloide/task-"+taskId,body.get("ref").asText());branch=true;createdBranches++;reply(e,201,Map.of("ref","ok"));
            } else if(p.endsWith("/git/commits/"+HEAD)) reply(e,200,Map.of("tree",Map.of("sha",NEW_TREE),"parents",List.of(Map.of("sha",BASE))));
            else if(p.endsWith("/pulls") && method.equals("GET")) reply(e,200,pull?List.of(pr()):List.of());
            else if(p.endsWith("/pulls") && method.equals("POST")) {
                assertEquals("main",body.path("base").asText());pull=true;createdPulls++;reply(e,201,pr());
            } else fail("unexpected route "+method+" "+p);
        } catch(Throwable err) {
            failure.set(err); try {reply(e,500,Map.of());} catch(Exception ignored) {}
        } finally {e.close();}
    }
    @Test void installsImportsAndCreatesPrivateTemplateWithoutDuplicateLinks() {
        assertEquals(8,service.connect(1,"orders",null).remoteId());
        UUID key=UUID.randomUUID();assertEquals(service.connect(1,"new",key),service.connect(1,"new",key));
        assertThrows(BusinessException.class,()->service.connect(1,"new",UUID.randomUUID()));
        assertEquals(2,service.list(1).size());
        assertThrows(BusinessException.class,()->service.connect(2,"orders",null));
        service.unlink(1,9);assertEquals(1,service.list(1).size());
    }

    @Test void listsAvailableInstallationRepositoriesAndMarksProjectBindings() {
        service.connect(1,"orders",null);
        clearInvocations(access);
        var available=service.available(1);
        assertFalse(available.truncated());
        assertEquals(List.of("new","orders"),
                available.items().stream().map(RepositoryService.Available::repoName).toList());
        var fresh=available.items().getFirst();
        assertEquals(9, fresh.remoteId());
        assertEquals("acme", fresh.ownerName());
        assertEquals("main", fresh.defaultBranch());
        assertTrue(fresh.privateRepository());
        assertFalse(fresh.boundToProject());
        var bound=available.items().getLast();
        assertEquals(8, bound.remoteId());
        assertTrue(bound.boundToProject());
        verify(access).requireAdmin();
        verify(access).requireRead(1);
    }

    @Test void manifestDraftScansBoundRepositoryOverGitHubHttp() {
        service.connect(1,"orders",null);
        var drafts=new RepositoryManifestDraftService(jdbc,access,app,json);
        var draft=drafts.draft(1,8);
        assertTrue(draft.manifest().path("services").has("orders-api"), draft.toString());
        assertEquals("java-jar",draft.manifest().path("services").path("orders-api").path("kind").asText());
        assertEquals("target/orders-api-1.0.jar",
                draft.manifest().path("services").path("orders-api").path("artifact").asText());
        assertFalse(draft.truncated());
    }

    @Test void bindingGenerationsRecordTemplateOrImportEntry() {
        service.connect(1,"orders",null);
        UUID key=UUID.randomUUID();
        service.connect(1,"new",key);
        service.connect(1,"new",key);
        var origin=jdbc.queryForList("""
                SELECT remote_id,generation,entry_mode,template_full_name,creation_request_id
                FROM project_repository_bindings ORDER BY remote_id,generation
                """);
        assertEquals(2,origin.size());
        assertEquals("import",origin.get(0).get("ENTRY_MODE"));
        assertNull(origin.get(0).get("TEMPLATE_FULL_NAME"));
        assertEquals("template",origin.get(1).get("ENTRY_MODE"));
        assertEquals("acme/template",origin.get(1).get("TEMPLATE_FULL_NAME"));
        assertEquals(key.toString(),origin.get(1).get("CREATION_REQUEST_ID"));
        // 解绑后以导入方式重绑是新的代次，按本次入口记录，不沿用上一代次的模板来源。
        service.unlink(1,9);
        service.connect(1,"new",null);
        assertEquals("import",jdbc.queryForObject(
                "SELECT entry_mode FROM project_repository_bindings WHERE remote_id=9 AND generation=2",String.class));
    }
    /** U22：同名仓库换 remote_id 撞 uk_github_full_name 时回滚，不留下孤儿活动绑定。 */
    @Test void connectSameNameWithDifferentRemoteIdConflictsWithoutOrphanBinding() {
        ordersRemoteId=1001;
        var original=service.connect(1,"orders",null);
        assertEquals(1001,original.remoteId());

        ordersRemoteId=1002;
        var error=assertThrows(BusinessException.class,()->service.connect(1,"orders",null));
        assertEquals(ErrorCode.RESOURCE_CONFLICT,error.getErrorCode());

        assertEquals(0,jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_repository_bindings WHERE remote_id=1002",Integer.class));
        assertEquals(0,jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_github_repositories WHERE remote_id=1002",Integer.class));
        assertEquals(1,jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_repository_bindings WHERE remote_id=1001 AND active=1",Integer.class));
        assertEquals(1,jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_github_repositories WHERE remote_id=1001",Integer.class));
    }
    @Test void recoversRemoteSideEffectsAndWebhookUsesRawSignedBytes() throws Exception {
        service.connect(1,"orders",null);
        service.publish(1,8,taskId);
        jdbc.update("DELETE FROM project_github_pulls");
        assertEquals(9,service.publish(1,8,taskId).prNumber());
        assertEquals(1,createdBranches);assertEquals(1,createdPulls);
        var msg=Map.of("installation",Map.of("id",17),"repository",Map.of("id",8),"action","closed",
                "pull_request",Map.of("number",9,"merged",true,"state","closed","updated_at","2026-11-12T03:04:00Z"));
        byte[] bytes=json.writeValueAsBytes(msg);
        Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec("fixture-secret".getBytes(),"HmacSHA256"));
        String sig="sha256="+HexFormat.of().formatHex(mac.doFinal(bytes));UUID delivery=UUID.randomUUID();
        assertThrows(BusinessException.class,()->service.webhook(delivery,"pull_request",sig,new byte[]{1}));
        service.webhook(delivery,"pull_request",sig,bytes);
        service.webhook(delivery,"pull_request",sig,bytes);
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM github_deliveries",Integer.class));
        assertEquals("merged",service.pulls(1,8).getFirst().prState());
    }

    @Test void stalledResponseBodyFailsWithinTheReadDeadline() {
        var stall=new CountDownLatch(1);
        // 发完响应头和首字节后挂起，直到测试结束才放行：请求超时只覆盖到响应头，不会触发。
        server.createContext("/stall",exchange -> {
            try {
                exchange.sendResponseHeaders(200,0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                stall.await(10,TimeUnit.SECONDS);
            } catch (Exception ignored) {
            } finally { exchange.close(); }
        });
        app=new GitHubApp(json,Clock.systemUTC(),URI.create("http://127.0.0.1:"+server.getAddress().getPort()),
                "91","unused.pem",17,"acme","acme/template","fixture-secret",Duration.ofMillis(300));
        try {
            BusinessException error=assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(BusinessException.class,()->app.call("GET","/stall","token",null,200)));
            assertEquals(ErrorCode.GITHUB_API_UNAVAILABLE,error.getErrorCode());
        } finally { stall.countDown(); }
    }

    @Test void webhookRevocationsSoftDeleteGenerationsAndActiveRows() throws Exception {
        service.connect(1,"orders",null);
        service.connect(1,"new",UUID.randomUUID());
        // 预置第 1 代次的历史快照：撤销后快照保留审计。
        jdbc.update("""
                INSERT INTO source_snapshots(snapshot_id,project_id,remote_id,ref,commit_sha,tree_sha,binding_generation,policy_version,resolved_at,created_by)
                VALUES ('11111111-1111-1111-1111-111111111118',1,8,'refs/heads/main',?,?,?,?,CURRENT_TIMESTAMP(6),5)
                """,BASE,TREE,1,0);
        revoke("installation_repositories",Map.of("action","removed","repositories_removed",List.of(Map.of("id",8))));
        // 仓库移除：仅该仓库软删（active=NULL、unlinked_by=0 系统撤销、活动行删除），其他绑定不受影响。
        assertNull(latestActive(8));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM project_github_repositories WHERE remote_id=8",Integer.class));
        assertEquals(1,latestActive(9));
        revoke("installation",Map.of("action","deleted"));
        // 安装删除：剩余绑定全部软删。
        assertNull(latestActive(9));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM project_github_repositories WHERE remote_id=9",Integer.class));
        // 代次历史与快照审计保留。
        assertEquals(1,jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_repository_bindings WHERE remote_id=8 AND generation=1 AND active IS NULL AND unlinked_by=0",Integer.class));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM source_snapshots WHERE remote_id=8",Integer.class));
        // 重绑产生第 2 代次后，仓库删除事件同样软删。
        service.connect(1,"orders",null);
        assertEquals(1,latestActive(8));
        revoke("repository",Map.of("action","deleted","repository",Map.of("id",8)));
        assertNull(latestActive(8));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM project_github_repositories WHERE remote_id=8",Integer.class));
        assertEquals(2,jdbc.queryForObject("SELECT MAX(generation) FROM project_repository_bindings WHERE remote_id=8",Long.class));
    }

    /** 以正确签名投递一次 webhook 撤销事件（installation 固定为夹具 17）。 */
    private void revoke(String type,Map<String,Object> event) throws Exception {
        var payload=new HashMap<String,Object>(event);
        payload.put("installation",Map.of("id",17));
        byte[] bytes=json.writeValueAsBytes(payload);
        Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec("fixture-secret".getBytes(),"HmacSHA256"));
        String sig="sha256="+HexFormat.of().formatHex(mac.doFinal(bytes));
        service.webhook(UUID.randomUUID(),type,sig,bytes);
    }
    /** 最新代次的活动标记：软删后为 NULL。 */
    private Object latestActive(long remoteId) {
        return jdbc.queryForObject("SELECT active FROM project_repository_bindings WHERE remote_id=? ORDER BY generation DESC LIMIT 1",Object.class,remoteId);
    }
}
