package cloide.server.websocket;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import cloide.server.module.terminal.enums.TerminalSessionStatus;
import cloide.server.module.terminal.service.TerminalSessionService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** 验证浏览器和 Agent 断开时的终端会话收口。 */
class TerminalRelayLifecycleServiceTests {
    /** 浏览器断开应通知 Agent 关闭 PTY，并移除会话路由和持久化会话。 */
    @Test
    void closeMonitorSessionsShouldSendCloseAndPersistClosure() throws Exception {
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        MonitorWebSocketSession monitor = monitor("monitor-1");
        registry.bind("c4c942a2-8584-433f-8397-6aef8ea79391", 9L, monitor);
        when(agents.sendToServer(eq(9L), any(TextMessage.class))).thenReturn(true);
        TerminalRelayLifecycleService service = service(sessions, registry, agents, limiter);

        service.closeMonitorSessions(monitor);

        verify(agents).sendToServer(eq(9L), any(TextMessage.class));
        verify(sessions).closeSession("c4c942a2-8584-433f-8397-6aef8ea79391",
                TerminalSessionStatus.CLOSED.value(), "monitor_disconnected");
        verify(limiter).release("c4c942a2-8584-433f-8397-6aef8ea79391");
        org.junit.jupiter.api.Assertions.assertNull(registry.get("c4c942a2-8584-433f-8397-6aef8ea79391"));
    }

    /** 已被新连接替换的旧 Agent 断开时不得关闭仍由新连接服务的会话。 */
    @Test
    void closeAgentSessionsShouldIgnoreReplacedConnection() {
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        registry.bind("c4c942a2-8584-433f-8397-6aef8ea79391", 9L, monitor("monitor-1"));
        AgentWebSocketSession oldAgent = agent(9L, "agent-old");
        when(agents.isCurrent(oldAgent)).thenReturn(false);

        service(sessions, registry, agents, limiter).closeAgentSessions(oldAgent);

        assertNotNull(registry.get("c4c942a2-8584-433f-8397-6aef8ea79391"));
        org.mockito.Mockito.verifyNoInteractions(sessions);
    }

    /** 当前 Agent 断开应收口关联会话并释放输出限流桶。 */
    @Test
    void closeAgentSessionsShouldReleaseOutputBucket() {
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        registry.bind("c4c942a2-8584-433f-8397-6aef8ea79391", 9L, monitor("monitor-1"));
        AgentWebSocketSession currentAgent = agent(9L, "agent-current");
        when(agents.isCurrent(currentAgent)).thenReturn(true);

        service(sessions, registry, agents, limiter).closeAgentSessions(currentAgent);

        verify(sessions).closeSession("c4c942a2-8584-433f-8397-6aef8ea79391",
                TerminalSessionStatus.ERROR.value(), "agent_disconnected");
        verify(limiter).release("c4c942a2-8584-433f-8397-6aef8ea79391");
    }

    /** 服务端保护性关闭应通知 Agent，并收口持久化状态、路由绑定和输出桶。 */
    @Test
    void closeBindingFromServerShouldSendCloseAndReleaseAllSessionState() throws Exception {
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        MonitorWebSocketSession monitor = monitor("monitor-1");
        registry.bind(sessionId, 9L, monitor);
        when(agents.sendToServer(eq(9L), any(TextMessage.class))).thenReturn(true);

        service(sessions, registry, agents, limiter).closeBindingFromServer(registry.get(sessionId),
                TerminalSessionStatus.CLOSED.value(), "output_rate_exceeded");

        verify(agents).sendToServer(eq(9L), any(TextMessage.class));
        verify(sessions).closeSession(sessionId, TerminalSessionStatus.CLOSED.value(), "output_rate_exceeded");
        verify(limiter).release(sessionId);
        org.junit.jupiter.api.Assertions.assertNull(registry.get(sessionId));
    }

    /** 打开期失败关闭 opening 会话后必须移除中继绑定并释放输出限流桶。 */
    @Test
    void closeOpeningBindingOnErrorShouldReleaseBindingAndRateLimiterWhenOpeningSessionClosed() {
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        registry.bind(sessionId, 9L, monitor("monitor-1"));
        when(sessions.closeOpeningSessionOnError(sessionId, "error_40903")).thenReturn(true);

        boolean handled = service(sessions, registry, agents, limiter)
                .closeOpeningBindingOnError(registry.get(sessionId), "error_40903");

        assertTrue(handled);
        assertNull(registry.get(sessionId));
        verify(limiter).release(sessionId);
        verify(sessions, never()).closeSession(any(), any(), any());
    }

    /** 会话已打开时 terminal.error 不得释放中继绑定和限流桶。 */
    @Test
    void closeOpeningBindingOnErrorShouldKeepBindingWhenSessionAlreadyOpened() {
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        registry.bind(sessionId, 9L, monitor("monitor-1"));
        when(sessions.closeOpeningSessionOnError(sessionId, "error_50001")).thenReturn(false);

        boolean handled = service(sessions, registry, agents, limiter)
                .closeOpeningBindingOnError(registry.get(sessionId), "error_50001");

        assertFalse(handled);
        assertNotNull(registry.get(sessionId));
        verify(limiter, never()).release(sessionId);
        verify(sessions, never()).closeSession(any(), any(), any());
    }

    /** 当前 Agent 断开应向发起会话的浏览器推送服务端生成的 terminal.closed 帧。 */
    @Test
    void closeAgentSessionsShouldNotifyMonitorWithClosedFrame() throws Exception {
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        WebSocketSession socket = openSocket("monitor-1");
        registry.bind(sessionId, 9L, monitor(socket));
        AgentWebSocketSession currentAgent = agent(9L, "agent-current");
        when(agents.isCurrent(currentAgent)).thenReturn(true);

        service(sessions, registry, agents, limiter).closeAgentSessions(currentAgent);

        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        String body = captor.getValue().getPayload();
        assertTrue(body.contains("\"type\":\"terminal.closed\""));
        assertTrue(body.contains("\"reason\":\"agent_disconnected\""));
        assertTrue(body.contains(sessionId));
        verify(sessions).closeSession(sessionId, TerminalSessionStatus.ERROR.value(), "agent_disconnected");
        verify(limiter).release(sessionId);
    }

    /** 已被新连接替换的旧 Agent 断开时不得向浏览器推送关闭帧。 */
    @Test
    void closeAgentSessionsShouldSkipNotificationForReplacedConnection() throws Exception {
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        WebSocketSession socket = openSocket("monitor-1");
        registry.bind("c4c942a2-8584-433f-8397-6aef8ea79391", 9L, monitor(socket));
        AgentWebSocketSession oldAgent = agent(9L, "agent-old");
        when(agents.isCurrent(oldAgent)).thenReturn(false);

        service(sessions, registry, agents, limiter).closeAgentSessions(oldAgent);

        verify(socket, never()).sendMessage(any(TextMessage.class));
        org.mockito.Mockito.verifyNoInteractions(sessions);
    }

    /** Monitor 推送失败不得阻断会话元数据收口。 */
    @Test
    void closeAgentSessionsShouldNotBreakCleanupWhenMonitorSendFails() throws Exception {
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        WebSocketSession socket = openSocket("monitor-1");
        doThrow(new java.io.IOException("send failed")).when(socket).sendMessage(any(TextMessage.class));
        registry.bind(sessionId, 9L, monitor(socket));
        AgentWebSocketSession currentAgent = agent(9L, "agent-current");
        when(agents.isCurrent(currentAgent)).thenReturn(true);

        service(sessions, registry, agents, limiter).closeAgentSessions(currentAgent);

        verify(sessions).closeSession(sessionId, TerminalSessionStatus.ERROR.value(), "agent_disconnected");
        verify(limiter).release(sessionId);
        org.junit.jupiter.api.Assertions.assertNull(registry.get(sessionId));
    }

    /** 后端审计 #13：按节点收口不依赖连接是否仍是当前连接，浏览器收到 terminal.closed，会话落库关闭。 */
    @Test
    void closeServerSessionsShouldNotifyMonitorAndPersistClosure() throws Exception {
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = mock(AgentConnectionRegistry.class);
        TerminalOutputRateLimiter limiter = mock(TerminalOutputRateLimiter.class);
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        WebSocketSession socket = openSocket("monitor-1");
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        registry.bind(sessionId, 9L, monitor(socket));
        String otherSessionId = "0d3f7b1e-6b6a-4a62-9d2e-4f6f5c1f3f01";
        WebSocketSession otherSocket = openSocket("monitor-2");
        registry.bind(otherSessionId, 10L, monitor(otherSocket));

        service(sessions, registry, agents, limiter).closeServerSessions(9L);

        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        String body = captor.getValue().getPayload();
        assertTrue(body.contains("\"type\":\"terminal.closed\""));
        assertTrue(body.contains("\"reason\":\"agent_disconnected\""));
        assertTrue(body.contains(sessionId));
        verify(sessions).closeSession(sessionId, TerminalSessionStatus.ERROR.value(), "agent_disconnected");
        verify(limiter).release(sessionId);
        assertNull(registry.get(sessionId));
        // 其它节点的会话不受影响，收口过程也不查当前连接。
        assertNotNull(registry.get(otherSessionId));
        verify(otherSocket, never()).sendMessage(any(TextMessage.class));
        verify(agents, never()).isCurrent(any());
    }

    /**
     * 后端审计 #13：令牌撤销的提交回调把连接摘除后先收口终端会话再关闭 socket。
     * 浏览器收到 terminal.closed，会话落库关闭，Agent 以 1008 断开。
     */
    @Test
    void revokingAgentTokenShouldCloseTerminalSessionsBeforeClosingSocket() throws Exception {
        Revocation fixture = revocation();
        WebSocketSession monitorSocket = openSocket("monitor-1");
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        fixture.registry().bind(sessionId, 9L, monitor(monitorSocket));
        WebSocketSession agentSocket = openSocket("agent-9");
        AgentWebSocketSession agent = connectedAgent(fixture.agents(), agentSocket, 9L);

        TransactionSynchronizationManager.initSynchronization();
        try {
            fixture.agents().revokeOnCommit(9L);
            // 事务提交之前撤销不生效：连接和终端都照常。
            assertTrue(fixture.agents().isCurrent(agent));
            assertNotNull(fixture.registry().get(sessionId));
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        assertFalse(fixture.agents().isCurrent(agent));
        InOrder order = inOrder(fixture.sessions(), agentSocket);
        order.verify(fixture.sessions()).closeSession(sessionId, TerminalSessionStatus.ERROR.value(),
                "agent_disconnected");
        order.verify(agentSocket).close(CloseStatus.POLICY_VIOLATION);
        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        verify(monitorSocket).sendMessage(captor.capture());
        assertTrue(captor.getValue().getPayload().contains("\"type\":\"terminal.closed\""));
        assertTrue(captor.getValue().getPayload().contains(sessionId));
        assertNull(fixture.registry().get(sessionId));

        // 容器随后触发的断连回调是幂等的：不再通知浏览器，也不重复落库。
        fixture.service().closeAgentSessions(agent);
        verify(monitorSocket, times(1)).sendMessage(any(TextMessage.class));
        verify(fixture.sessions(), times(1)).closeSession(any(), any(), any());
    }

    /** 收口失败也必须关闭已撤销的连接，否则被撤销的令牌还能继续用。 */
    @Test
    void revokingAgentTokenShouldStillCloseSocketWhenTerminalCleanupFails() throws Exception {
        Revocation fixture = revocation();
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        fixture.registry().bind(sessionId, 9L, monitor(openSocket("monitor-1")));
        WebSocketSession agentSocket = openSocket("agent-9");
        AgentWebSocketSession agent = connectedAgent(fixture.agents(), agentSocket, 9L);
        doThrow(new IllegalStateException("database unavailable")).when(fixture.sessions())
                .closeSession(sessionId, TerminalSessionStatus.ERROR.value(), "agent_disconnected");

        commitRevoke(fixture.agents(), 9L);

        verify(agentSocket).close(CloseStatus.POLICY_VIOLATION);
        assertFalse(fixture.agents().isCurrent(agent));
    }

    /** 撤销一个节点的令牌不影响别的节点：连接、终端会话和浏览器都不受牵连。 */
    @Test
    void revokingAgentTokenShouldLeaveOtherServersAlone() throws Exception {
        Revocation fixture = revocation();
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        fixture.registry().bind(sessionId, 9L, monitor(openSocket("monitor-1")));
        String otherSessionId = "0d3f7b1e-6b6a-4a62-9d2e-4f6f5c1f3f01";
        WebSocketSession otherMonitorSocket = openSocket("monitor-2");
        fixture.registry().bind(otherSessionId, 10L, monitor(otherMonitorSocket));
        WebSocketSession revokedSocket = openSocket("agent-9");
        connectedAgent(fixture.agents(), revokedSocket, 9L);
        WebSocketSession otherSocket = openSocket("agent-10");
        AgentWebSocketSession otherAgent = connectedAgent(fixture.agents(), otherSocket, 10L);

        commitRevoke(fixture.agents(), 9L);

        verify(revokedSocket).close(CloseStatus.POLICY_VIOLATION);
        verify(otherSocket, never()).close(any());
        assertTrue(fixture.agents().isCurrent(otherAgent));
        assertNotNull(fixture.registry().get(otherSessionId));
        verify(otherMonitorSocket, never()).sendMessage(any(TextMessage.class));
        verify(fixture.sessions(), never()).closeSession(eq(otherSessionId), any(), any());
    }

    /** 按节点直接关闭连接的入口与撤销同口径：先收口终端会话，再关闭 socket。 */
    @Test
    void closingByServerIdShouldCloseTerminalSessionsBeforeClosingSocket() throws Exception {
        Revocation fixture = revocation();
        WebSocketSession monitorSocket = openSocket("monitor-1");
        String sessionId = "c4c942a2-8584-433f-8397-6aef8ea79391";
        fixture.registry().bind(sessionId, 9L, monitor(monitorSocket));
        WebSocketSession agentSocket = openSocket("agent-9");
        connectedAgent(fixture.agents(), agentSocket, 9L);

        fixture.agents().closeByServerId(9L, CloseStatus.POLICY_VIOLATION);

        InOrder order = inOrder(fixture.sessions(), agentSocket);
        order.verify(fixture.sessions()).closeSession(sessionId, TerminalSessionStatus.ERROR.value(),
                "agent_disconnected");
        order.verify(agentSocket).close(CloseStatus.POLICY_VIOLATION);
        verify(monitorSocket).sendMessage(any(TextMessage.class));
        assertNull(fixture.registry().get(sessionId));
    }

    /** 在事务同步里登记撤销并触发提交回调，相当于 AgentTokenServiceImpl.revoke() 的事务提交。 */
    private void commitRevoke(AgentConnectionRegistry agents, long serverId) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            agents.revokeOnCommit(serverId);
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private AgentWebSocketSession connectedAgent(AgentConnectionRegistry agents, WebSocketSession socket, Long serverId) {
        AgentWebSocketSession agent = new AgentWebSocketSession(socket, Clock.systemUTC());
        agent.authenticate(serverId, LocalDateTime.now());
        agents.replace(agent);
        return agent;
    }

    /** 撤销联动用的真实对象，只替换落库与限流这两个依赖。 */
    private record Revocation(AgentConnectionRegistry agents, TerminalRelayRegistry registry,
            TerminalRelayLifecycleService service, TerminalSessionService sessions) {
    }

    private Revocation revocation() {
        TerminalSessionService sessions = mock(TerminalSessionService.class);
        AgentConnectionRegistry agents = new AgentConnectionRegistry();
        TerminalRelayRegistry registry = new TerminalRelayRegistry();
        TerminalRelayLifecycleService service = new TerminalRelayLifecycleService(sessions, registry, agents,
                mock(TerminalOutputRateLimiter.class), new ObjectMapper(), Clock.systemUTC());
        agents.configureTerminalLifecycle(provider(service));
        return new Revocation(agents, registry, service, sessions);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<TerminalRelayLifecycleService> provider(TerminalRelayLifecycleService lifecycle) {
        ObjectProvider<TerminalRelayLifecycleService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(lifecycle);
        return provider;
    }

    private TerminalRelayLifecycleService service(TerminalSessionService sessions, TerminalRelayRegistry registry,
            AgentConnectionRegistry agents, TerminalOutputRateLimiter limiter) {
        return new TerminalRelayLifecycleService(sessions, registry, agents, limiter, new ObjectMapper(), Clock.systemUTC());
    }

    private MonitorWebSocketSession monitor(String id) {
        return monitor(mock(WebSocketSession.class));
    }

    private MonitorWebSocketSession monitor(WebSocketSession socket) {
        return new MonitorWebSocketSession(socket, new cloide.server.security.AuthenticatedUser(
                1L, "user", "user", "approved", null, OffsetDateTime.now(ZoneOffset.UTC)));
    }

    private WebSocketSession openSocket(String id) {
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn(id);
        when(socket.isOpen()).thenReturn(true);
        return socket;
    }

    private AgentWebSocketSession agent(Long serverId, String id) {
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn(id);
        AgentWebSocketSession agent = new AgentWebSocketSession(socket, Clock.systemUTC());
        agent.authenticate(serverId, java.time.LocalDateTime.now());
        return agent;
    }
}
