package cloide.server.module.coding;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class CodingServiceTests {
    final ObjectMapper json=new ObjectMapper();
    final ProjectAccess access=mock(ProjectAccess.class);
    final UUID worker=UUID.randomUUID();
    UUID id;
    JdbcTemplate jdbc;
    CodingService service;
    TransactionTemplate tx;
    final CodingController.Create request=new CodingController.Create(UUID.randomUUID(),4,"orders","a".repeat(40),"edit",null,false,null);

    @BeforeEach void before() {
        var db=new JdbcDataSource();
        db.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V43__project_coding_tasks.sql"),
                new ClassPathResource("db/migration/V94__coding_approval_expiry.sql"),
                new ClassPathResource("db/migration/V55__coding_snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V87__server_drains.sql"),
                new ClassPathResource("db/migration/V111__coding_task_parent.sql")).execute(db);
        jdbc=new JdbcTemplate(db);
        tx=new TransactionTemplate(new DataSourceTransactionManager(db));
        service=new CodingService(jdbc,access,json,Clock.systemUTC(),
                new SourceBaselineService(jdbc,access,new SourceSyncStore(jdbc)),null);
        when(access.principal()).thenReturn(new AuthenticatedUser(1L,"dev","user","approved",null,null));
        when(access.canRun(1,2,4)).thenReturn(true);
        id=UUID.fromString(commit(()->service.create(2,request)).taskId());
    }
    @AfterEach void after() { if(jdbc!=null) jdbc.execute("SHUTDOWN"); }
    <T>T commit(Supplier<T> call) {return tx.execute(s->call.get());}
    Map<String,Object> poll(UUID task) {return commit(()->service.poll(4,new CodingNodeController.Poll(worker,2,"orders",task)));}
    int report(int seq,Map<String,Object> event) {
        return commit(()->service.record(4,new CodingNodeController.Receipt(worker,id,seq,json.valueToTree(event))));
    }

    private CodingService.Task createQueued(String prompt) {
        return commit(()->service.create(2,new CodingController.Create(UUID.randomUUID(),4,"orders",
                "b".repeat(40),prompt,null,false,null)));
    }

    /** 后端审计 #11：同一 requestId 重放时，带 FOR UPDATE 的读取返回已有任务；参数不同时返回冲突。 */
    @Test void replayingTheSameRequestReadsBackTheExistingTask() {
        CodingService.Task first = commit(()->service.create(2,request));
        assertEquals(first.taskId(),commit(()->service.create(2,request)).taskId());
        var different = new CodingController.Create(request.requestId(),4,"orders","a".repeat(40),"另一个需求",null,false,null);
        assertThrows(BusinessException.class,()->commit(()->service.create(2,different)));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks WHERE project_id=?",Integer.class,2));
    }

    @Test void onceOnlyDispatchAndApprovalBoundToContent() {
        assertEquals(id.toString(),commit(()->service.create(2,request)).taskId());
        assertEquals("start",poll(null).get("action"));
        assertEquals("start",poll(null).get("action"));
        assertEquals(1,report(1,Map.of("type","started")));
        assertEquals(1,report(1,Map.of("type","started")));
        assertThrows(BusinessException.class,()->report(1,Map.of("type","text","text","x")));
        UUID approval=UUID.randomUUID();
        String hash="e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        var proposed=Map.<String,Object>of("type","approval","path","a.java","beforeHash","missing","afterHash",hash,
                "approvalId",approval.toString(),"content","");
        assertEquals(2,report(2,proposed));
        assertThrows(BusinessException.class,()->commit(()->service.decide(2,id,new CodingController.Decision(UUID.randomUUID(),true))));
        commit(()->service.decide(2,id,new CodingController.Decision(approval,true)));
        assertEquals(Map.of("action","decision","approvalId",approval.toString(),"allow",true),poll(id));
        assertThrows(BusinessException.class,()->report(3,Map.of("type","change","path","different","beforeHash","missing","afterHash",hash,"content","")));
        assertEquals(3,report(3,Map.of("type","change","path","a.java","beforeHash","missing","afterHash",hash,"content","")));
        report(4,Map.of("type","patch","text","patch"));
        report(5,Map.of("type","finished","status","ready_for_review"));
        assertEquals("ready_for_review",service.get(2,id).status());
        assertEquals(2,service.events(2,id,3).size());
        assertThrows(BusinessException.class,()->service.get(22,id));
    }
    @Test void cancelKeepsRecordedChangesAndRejectsNewFileEvents() {
        poll(null);
        report(1, Map.of("type", "started"));
        String hash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        UUID approval = UUID.randomUUID();
        report(2, Map.of("type", "approval", "path", "a.java", "beforeHash", "missing", "afterHash", hash,
                "approvalId", approval.toString(), "content", ""));
        commit(() -> service.decide(2, id, new CodingController.Decision(approval, true)));
        report(3, Map.of("type", "change", "path", "a.java", "beforeHash", "missing", "afterHash", hash, "content", ""));
        commit(() -> service.cancel(2, id));
        assertEquals("cancelling", service.get(2, id).status());
        assertThrows(BusinessException.class, () -> report(4, Map.of("type", "change", "path", "b.java",
                "beforeHash", "missing", "afterHash", hash, "content", "later")));
        assertThrows(BusinessException.class, () -> report(4, Map.of("type", "text", "text", "later")));
        assertThrows(BusinessException.class, () -> report(4, Map.of("type", "patch", "text", "later")));
        assertThrows(BusinessException.class, () -> report(4, Map.of("type", "finished", "status", "ready_for_review")));
        assertEquals(4, report(4, Map.of("type", "finished", "status", "cancelled")));
        assertEquals("cancelled", service.get(2, id).status());
        var kept = service.events(2, id, 0);
        assertEquals(4, kept.size());
        assertEquals("a.java", kept.get(2).event().path("path").asText());
        assertEquals("", kept.get(2).event().path("content").asText());
        assertFalse(kept.stream().anyMatch(event -> "later".equals(event.event().path("content").asText())));
    }

    @Test void revokedAndUncertainTasksAreNotRestarted() {
        poll(null); report(1,Map.of("type","started"));
        assertThrows(BusinessException.class,()->commit(()->service.poll(4,new CodingNodeController.Poll(UUID.randomUUID(),2,"orders",id))));
        when(access.canRun(1,2,4)).thenReturn(false);
        assertEquals(true,poll(id).get("revoked"));
        assertThrows(BusinessException.class,()->report(2,Map.of("type","text","text","private")));
        report(2,Map.of("type","finished","status","cancelled"));
        assertEquals("cancelled",service.get(2,id).status());
        assertEquals("idle",poll(null).get("action"));
    }
    @Test void lostWorkerEntersUncertainAndNewWorkerCannotRepeatTheTask() {
        poll(null);
        jdbc.update("UPDATE project_coding_tasks SET last_seen='2000-01-01' WHERE task_id=?",id.toString());
        service.expireLeases();
        assertEquals("uncertain",service.get(2,id).status());
        assertEquals("idle",poll(null).get("action"));
    }

    @Test void drainingNodeDoesNotStartAQueuedTaskAndKeepsARunningOne() {
        jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (4,1,CURRENT_TIMESTAMP(6))");
        assertEquals("idle", poll(null).get("action"));
        assertEquals("cancelled", service.get(2, id).status());
        jdbc.update("DELETE FROM server_drains WHERE server_id=4");
        var fresh = new CodingController.Create(UUID.randomUUID(), 4, "orders", "b".repeat(40), "edit", null, false, null);
        String started = commit(() -> service.create(2, fresh)).taskId();
        assertEquals("start", poll(null).get("action"));
        jdbc.update("INSERT INTO server_drains(server_id,requested_by,requested_at) VALUES (4,1,CURRENT_TIMESTAMP(6))");
        assertEquals("continue", poll(UUID.fromString(started)).get("action"));
        assertEquals("running", service.get(2, UUID.fromString(started)).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"running", "awaiting_approval", "cancelling"})
    void anotherWorkersActiveTaskBlocksQueuedClaimUntilItReachesATerminalStatus(String activeStatus) {
        jdbc.update("UPDATE project_coding_tasks SET status=?,worker_id=?,last_seq=3 WHERE task_id=?",
                activeStatus,UUID.randomUUID().toString(),id.toString());
        CodingService.Task queued=createQueued("在在途任务之后排队");

        assertEquals(Map.of("action","idle"),poll(null));
        assertEquals(activeStatus,service.get(2,id).status());
        assertEquals("queued",service.get(2,UUID.fromString(queued.taskId())).status());

        jdbc.update("UPDATE project_coding_tasks SET status='ready_for_review' WHERE task_id=?",id.toString());
        Map<String,Object> claimed=poll(null);
        assertEquals("start",claimed.get("action"));
        assertEquals(queued.taskId(),claimed.get("taskId"));
    }

    @Test void lostStartResponseIsReplayedBeforeAnotherQueuedTask() {
        CodingService.Task queued=createQueued("等待先行任务");
        jdbc.update("UPDATE project_coding_tasks SET created_at='2000-01-01 00:00:00' WHERE task_id=?",id.toString());
        Map<String,Object> first=poll(null);
        assertEquals("start",first.get("action"));
        assertEquals(id.toString(),first.get("taskId"));

        Map<String,Object> replay=poll(null);
        assertEquals("start",replay.get("action"));
        assertEquals(id.toString(),replay.get("taskId"));
        assertEquals("queued",service.get(2,UUID.fromString(queued.taskId())).status());

        report(1,Map.of("type","started"));
        assertEquals(Map.of("action","idle"),poll(null));
        assertEquals("queued",service.get(2,UUID.fromString(queued.taskId())).status());
    }

    @Test void lostStartResponseStillChecksCancelledAncestors() {
        CodingService.Task child=commit(()->service.create(2,new CodingController.Create(UUID.randomUUID(),4,
                null,null,"子任务",null,null,null,id)));
        jdbc.update("UPDATE project_coding_tasks SET status='cancelled' WHERE task_id=?",id.toString());
        jdbc.update("UPDATE project_coding_tasks SET status='running',worker_id=?,last_seq=0 WHERE task_id=?",
                worker.toString(),child.taskId());

        Map<String,Object> recovered=poll(null);
        assertEquals(Map.of("action","cancel","revoked",false,"lastSeq",0),recovered);
        assertEquals("cancelling",service.get(2,UUID.fromString(child.taskId())).status());
    }

    @Test void lostStartResponseStillChecksRunPermission() {
        assertEquals("start",poll(null).get("action"));
        when(access.canRun(1,2,4)).thenReturn(false);

        assertEquals(Map.of("action","idle"),poll(null));
        assertEquals("cancelled",service.get(2,id).status());
    }
}
