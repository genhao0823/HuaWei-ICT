package cloide.server.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import cloide.server.module.job.AgentJobChannel;
import cloide.server.module.metrics.service.MetricsService;
import cloide.server.module.repository.SourceSyncChannel;
import cloide.server.module.server.entity.ServerEntity;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.scheduling.TaskScheduler;

/** 验证 Agent 首帧十秒超时边界、认证中会话保护、error 帧含 code 和 authenticated/ack payload 冻结。 */
class AgentWebSocketHandlerTests {

    private static final Instant CONNECTED_AT = Instant.parse("2026-07-22T00:00:00Z");

    /** 验证连接建立九秒时保留，十一秒时关闭。 */
    @Test
    void shouldCloseOnlyAfterAuthenticationTimeout() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-timeout");
        AgentWebSocketHandler handler = handler(clock);
        handler.afterConnectionEstablished(socket);

        clock.set(CONNECTED_AT.plusSeconds(9));
        handler.closeUnauthenticatedSessions();
        verify(socket, never()).close(any(CloseStatus.class));

        clock.set(CONNECTED_AT.plusSeconds(11));
        handler.closeUnauthenticatedSessions();
        verify(socket).close(CloseStatus.POLICY_VIOLATION);
    }

    /** 验证认证中的慢连接超过十秒仍不会被扫描误杀。 */
    @Test
    void shouldNotCloseAuthenticatingSession() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-authenticating");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        CountDownLatch authenticationStarted = new CountDownLatch(1);
        CountDownLatch releaseAuthentication = new CountDownLatch(1);
        ServerEntity server = new ServerEntity();
        server.setId(1001L);
        when(authenticationService.authenticate(1001L, "test-token")).thenAnswer(invocation -> {
            authenticationStarted.countDown();
            if (!releaseAuthentication.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("authentication test timed out");
            }
            return server;
        });
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper(), authenticationService,
                heartbeatService, mock(AgentConnectionRegistry.class), mock(MetricsService.class), clock);
        handler.afterConnectionEstablished(socket);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> authentication = executor.submit(() -> {
                try {
                    handler.handleTextMessage(socket, new org.springframework.web.socket.TextMessage("""
                            {"type":"agent.authenticate","payload":{"server_id":1001,"token":"test-token"}}
                            """));
                } catch (Exception exception) {
                    throw new IllegalStateException(exception);
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(authenticationStarted.await(5, TimeUnit.SECONDS));

            clock.set(CONNECTED_AT.plusSeconds(11));
            handler.closeUnauthenticatedSessions();
            verify(socket, never()).close(any(CloseStatus.class));

            releaseAuthentication.countDown();
            authentication.get(5, TimeUnit.SECONDS);
        } finally {
            releaseAuthentication.countDown();
            executor.shutdownNow();
        }
    }

    /** 验证 error 帧包含 code 和 message 字段。 */
    @Test
    void errorFrameShouldContainCodeAndMessage() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-error");
        AgentWebSocketHandler handler = handler(clock);
        handler.afterConnectionEstablished(socket);

        // 发送无效状态消息（未认证时发 heartbeat），触发 error 帧。
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"heartbeat\",\"messageId\":\"err-1\",\"payload\":{}}"));

        // 验证 error 帧包含 code 字段。
        org.mockito.ArgumentCaptor<TextMessage> captor =
                org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        JsonNode payload = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals("error", payload.get("type").asText());
        assertTrue(payload.get("payload").has("code"));
        assertTrue(payload.get("payload").has("message"));
    }

    /** 验证 agent.authenticated 响应包含 server_id 和 authenticated_at。 */
    @Test
    void authenticatedPayloadShouldContainServerIdAndTimestamp() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-auth-payload");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        ServerEntity server = new ServerEntity();
        server.setId(2002L);
        when(authenticationService.authenticate(2002L, "test-token")).thenReturn(server);

        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper(),
                authenticationService, heartbeatService, mock(AgentConnectionRegistry.class),
                mock(MetricsService.class), clock);
        handler.afterConnectionEstablished(socket);

        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":2002,\"token\":\"test-token\"}}"));

        org.mockito.ArgumentCaptor<TextMessage> captor =
                org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        JsonNode payload = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals("agent.authenticated", payload.get("type").asText());
        assertEquals(2002, payload.get("payload").get("server_id").asInt());
        assertTrue(payload.get("payload").has("authenticated_at"));
    }

    /** 验证 heartbeat.ack 响应包含 server_id 和 last_heartbeat_at。 */
    @Test
    void heartbeatAckPayloadShouldContainServerIdAndTimestamp() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-heartbeat-ack");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        ServerEntity server = new ServerEntity();
        server.setId(3003L);
        when(authenticationService.authenticate(3003L, "test-token")).thenReturn(server);

        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper(),
                authenticationService, heartbeatService, registry,
                mock(MetricsService.class), clock);
        handler.afterConnectionEstablished(socket);

        // 先认证。
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":3003,\"token\":\"test-token\"}}"));

        // 清除之前的消息捕获，发送心跳。
        org.mockito.Mockito.clearInvocations(socket);
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"heartbeat\",\"message_id\":\"hb-1\",\"payload\":{}}"));

        org.mockito.ArgumentCaptor<TextMessage> captor =
                org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        JsonNode payload = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals("heartbeat.ack", payload.get("type").asText());
        assertEquals(3003, payload.get("payload").get("server_id").asInt());
        assertTrue(payload.get("payload").has("last_heartbeat_at"));
    }

    /** 验证心跳携带投递遥测时解析并转发给心跳服务。 */
    @Test
    void heartbeatDeliveryStatsShouldBeForwarded() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-heartbeat-stats");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        ServerEntity server = new ServerEntity();
        server.setId(3003L);
        when(authenticationService.authenticate(3003L, "test-token")).thenReturn(server);

        AgentWebSocketHandler handler = new AgentWebSocketHandler(
                new ObjectMapper().findAndRegisterModules(),
                authenticationService, heartbeatService, registry, mock(MetricsService.class), clock);
        handler.afterConnectionEstablished(socket);
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":3003,\"token\":\"test-token\"}}"));

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"heartbeat","message_id":"hb-stats","payload":{"pending_count":3,"pending_bytes":456,
                 "oldest_collected_at":"2026-08-03T00:00:00Z","drop_count":2,"dead_letter_count":1,
                 "dead_letter_bytes":789,"agent_version":"v2.0.0"}}"""));

        org.mockito.ArgumentCaptor<AgentHeartbeatPayload> captor =
                org.mockito.ArgumentCaptor.forClass(AgentHeartbeatPayload.class);
        verify(heartbeatService).heartbeat(any(AgentWebSocketSession.class), captor.capture());
        AgentHeartbeatPayload stats = captor.getValue();
        assertEquals(3L, stats.pendingCount());
        assertEquals(456L, stats.pendingBytes());
        assertEquals(OffsetDateTime.parse("2026-08-03T00:00:00Z"), stats.oldestCollectedAt());
        assertEquals(2L, stats.dropCount());
        assertEquals(1L, stats.deadLetterCount());
        assertEquals(789L, stats.deadLetterBytes());
        assertEquals("v2.0.0", stats.agentVersion());
    }

    /** 验证 metrics.report 缺少 UUID message_id 时被拒绝，且不会进入 Metrics 写入服务。 */
    @Test
    void metricsReportWithoutMessageIdShouldBeRejected() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-metrics-message-id");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        MetricsService metricsService = mock(MetricsService.class);
        ServerEntity server = new ServerEntity();
        server.setId(4004L);
        when(authenticationService.authenticate(4004L, "test-token")).thenReturn(server);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper().findAndRegisterModules(), authenticationService,
                heartbeatService, registry, metricsService, clock);
        handler.afterConnectionEstablished(socket);
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":4004,\"token\":\"test-token\"}}"));
        org.mockito.Mockito.clearInvocations(socket);

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"metrics.report","payload":{"server_id":4004,"collected_at":"2026-07-22T00:00:00Z","cpu_percent":10}}
                """));

        org.mockito.ArgumentCaptor<TextMessage> captor =
                org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        JsonNode response = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals("error", response.get("type").asText());
        assertEquals(40002, response.get("payload").get("code").asInt());
        verifyNoInteractions(metricsService);
    }

    /** 验证合法 metrics.report 原样传递 UUID 幂等键和载荷至 Metrics 服务。 */
    @Test
    void metricsReportShouldPassMessageIdToMetricsService() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-metrics-report");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        MetricsService metricsService = mock(MetricsService.class);
        ServerEntity server = new ServerEntity();
        server.setId(5005L);
        when(authenticationService.authenticate(5005L, "test-token")).thenReturn(server);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper().findAndRegisterModules(), authenticationService,
                heartbeatService, registry, metricsService, clock);
        handler.afterConnectionEstablished(socket);
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":5005,\"token\":\"test-token\"}}"));
        String messageId = "77b5244a-51ed-4c64-9ba8-7f54c68d0b08";

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"metrics.report","message_id":"77b5244a-51ed-4c64-9ba8-7f54c68d0b08","payload":{"server_id":5005,"collected_at":"2026-07-22T00:00:00Z","cpu_percent":10}}
                """));

        verify(metricsService).report(eq(5005L), eq(messageId), any());
    }

    /** 验证指标事务成功后返回关联请求 ID 的 metrics.ack，不承诺异步告警已完成。 */
    @Test
    void metricsReportShouldAcknowledgeCommittedIngress() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-metrics-ack");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        MetricsService metricsService = mock(MetricsService.class);
        ServerEntity server = new ServerEntity();
        server.setId(6006L);
        when(authenticationService.authenticate(6006L, "test-token")).thenReturn(server);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper().findAndRegisterModules(),
                authenticationService, heartbeatService, registry, metricsService, clock);
        handler.afterConnectionEstablished(socket);
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":6006,\"token\":\"test-token\"}}"));
        org.mockito.Mockito.clearInvocations(socket);
        String messageId = "2f9678a1-f5f0-4c6c-b9b0-2f9556b2f543";

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"metrics.report","message_id":"2f9678a1-f5f0-4c6c-b9b0-2f9556b2f543","payload":{"server_id":6006,"collected_at":"2026-07-22T00:00:00Z","cpu_percent":10}}
                """));

        org.mockito.ArgumentCaptor<TextMessage> captor =
                org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        JsonNode response = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals("metrics.ack", response.get("type").asText());
        assertEquals(messageId, response.get("message_id").asText());
        assertEquals(6006L, response.get("payload").get("server_id").asLong());
        assertEquals("2026-07-22T00:00Z", response.get("payload").get("collected_at").asText());
        verify(metricsService).report(eq(6006L), eq(messageId), any());
    }

    /** 验证指标事务失败时只发送既有 error 帧，绝不确认尚未接受的指标。 */
    @Test
    void metricsReportShouldNotAcknowledgeFailedIngress() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-metrics-error");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        MetricsService metricsService = mock(MetricsService.class);
        ServerEntity server = new ServerEntity();
        server.setId(7007L);
        when(authenticationService.authenticate(7007L, "test-token")).thenReturn(server);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        doThrow(new cloide.server.common.BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER))
                .when(metricsService).report(eq(7007L), any(), any());
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper().findAndRegisterModules(),
                authenticationService, heartbeatService, registry, metricsService, clock);
        handler.afterConnectionEstablished(socket);
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":7007,\"token\":\"test-token\"}}"));
        org.mockito.Mockito.clearInvocations(socket);

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"metrics.report","message_id":"ad19a0dc-3ae2-46d7-8410-85ef50257eaf","payload":{"server_id":7007,"collected_at":"2026-07-22T00:00:00Z","cpu_percent":10}}
                """));

        org.mockito.ArgumentCaptor<TextMessage> captor =
                org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        JsonNode response = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals("error", response.get("type").asText());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER.getCode(), response.get("payload").get("code").asInt());
    }

    /** 验证可确定永久拒绝的指标返回关联请求 ID 的 metrics.nack，而非泛化 error。 */
    @Test
    void metricsReportShouldNackPermanentRejection() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-metrics-nack");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        MetricsService metricsService = mock(MetricsService.class);
        ServerEntity server = new ServerEntity();
        server.setId(8008L);
        when(authenticationService.authenticate(8008L, "test-token")).thenReturn(server);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        doThrow(new cloide.server.module.metrics.service.MetricsRejectedException(
                cloide.server.module.metrics.service.MetricsRejectionReason.STALE_COLLECTED_AT))
                .when(metricsService).report(eq(8008L), any(), any());
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper().findAndRegisterModules(),
                authenticationService, heartbeatService, registry, metricsService, clock);
        handler.afterConnectionEstablished(socket);
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":8008,\"token\":\"test-token\"}}"));
        org.mockito.Mockito.clearInvocations(socket);
        String messageId = "6b8e58e1-d7a9-4b35-8c86-52a7ab5a337d";

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"metrics.report","message_id":"6b8e58e1-d7a9-4b35-8c86-52a7ab5a337d","payload":{"server_id":8008,"collected_at":"2026-07-22T00:00:00Z","cpu_percent":10}}
                """));

        org.mockito.ArgumentCaptor<TextMessage> captor =
                org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        JsonNode response = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals("metrics.nack", response.get("type").asText());
        assertEquals(messageId, response.get("message_id").asText());
        assertEquals(8008L, response.get("payload").get("server_id").asLong());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER.getCode(), response.get("payload").get("code").asInt());
        assertEquals("stale_collected_at", response.get("payload").get("reason").asText());
    }

    /** 验证已建立连接因总连接配额耗尽时返回 42901 并以策略违规关闭。 */
    @Test
    void connectionLimitShouldSendErrorAndClose() throws Exception {
        WebSocketSession admittedSocket = socket("agent-admitted");
        WebSocketSession rejectedSocket = socket("agent-rejected");
        AppProperties properties = new AppProperties();
        properties.getAgent().setMaxConnections(1);
        properties.getAgent().setMaxUnauthenticatedConnections(1);
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper(),
                mock(AgentAuthenticationService.class), mock(AgentHeartbeatService.class),
                mock(AgentConnectionRegistry.class), mock(MetricsService.class), Clock.systemUTC(),
                new AgentConnectionLimiter(properties), new AgentMessageRateLimiter(properties, Clock.systemUTC()), null);

        handler.afterConnectionEstablished(admittedSocket);
        handler.afterConnectionEstablished(rejectedSocket);

        org.mockito.ArgumentCaptor<TextMessage> captor = org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(rejectedSocket).sendMessage(captor.capture());
        JsonNode response = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals(ErrorCode.AGENT_CONNECTION_LIMIT_REACHED.getCode(), response.get("payload").get("code").asInt());
        verify(rejectedSocket).close(CloseStatus.POLICY_VIOLATION);
    }

    /** 后端审计 #21：command.result 载荷里的 server_id 不是本连接的节点时拒绝，不交给命令域。 */
    @Test
    void commandResultFromAnotherServerShouldBeRejected() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-command-result");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        ServerEntity server = new ServerEntity();
        server.setId(9009L);
        when(authenticationService.authenticate(9009L, "test-token")).thenReturn(server);
        cloide.server.module.command.CommandResultHandler commandResultHandler =
                mock(cloide.server.module.command.CommandResultHandler.class);
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper(), authenticationService,
                heartbeatService, registry, mock(MetricsService.class), clock, null, null, null, null, null,
                commandResultHandler);
        handler.afterConnectionEstablished(socket);
        handler.handleTextMessage(socket, new TextMessage(
                "{\"type\":\"agent.authenticate\",\"payload\":{\"server_id\":9009,\"token\":\"test-token\"}}"));
        org.mockito.Mockito.clearInvocations(socket);

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"command.result","message_id":"cr-1","payload":{"server_id":4242,"execution_id":"exec-1","success":true}}
                """));

        org.mockito.ArgumentCaptor<TextMessage> captor = org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        JsonNode response = new ObjectMapper().readTree(captor.getValue().getPayload());
        assertEquals("error", response.get("type").asText());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER.getCode(), response.get("payload").get("code").asInt());
        verifyNoInteractions(commandResultHandler);
    }

    /** 后端审计 U15：首次心跳发现 Token 并发撤销后返回 401，旧认证态不能处理后续业务帧。 */
    @Test
    void revokedTokenDuringInitialHeartbeatShouldClearAuthenticationAndRejectLaterFrames() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-revoked-before-heartbeat");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        MetricsService metricsService = mock(MetricsService.class);
        ServerEntity server = new ServerEntity();
        server.setId(9101L);
        when(authenticationService.authenticate(9101L, "test-token")).thenReturn(server);
        doThrow(new IllegalStateException("heartbeat affected no rows"))
                .when(heartbeatService).heartbeat(any(AgentWebSocketSession.class));
        AppProperties properties = new AppProperties();
        AgentConnectionLimiter connectionLimiter = new AgentConnectionLimiter(properties);
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper().findAndRegisterModules(),
                authenticationService, heartbeatService, registry, metricsService, clock, connectionLimiter,
                new AgentMessageRateLimiter(properties, clock), null);
        handler.afterConnectionEstablished(socket);

        authenticate(handler, socket, 9101L);

        JsonNode response = singleResponse(socket);
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), response.at("/payload/code").asInt());
        verify(socket).close(CloseStatus.POLICY_VIOLATION);
        verify(registry, never()).replace(any());
        assertEquals(1, connectionLimiter.unauthenticatedCount());
        org.mockito.Mockito.clearInvocations(socket);

        // 即使测试 Socket 尚未真实断开，持久指标通道也只能按未认证帧拒绝。
        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"metrics.report","message_id":"85c7de88-d986-49a0-aefe-a06ea95e1326","payload":{}}
                """));
        JsonNode rejected = singleResponse(socket);
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER.getCode(), rejected.at("/payload/code").asInt());
        verifyNoInteractions(metricsService);

        handler.afterConnectionClosed(socket, CloseStatus.POLICY_VIOLATION);
        verify(heartbeatService, never()).markOfflineOnDisconnect(any());
        verify(registry, never()).remove(any());
        assertEquals(0, connectionLimiter.admittedCount());
        assertEquals(0, connectionLimiter.unauthenticatedCount());
    }

    /** 集群归属失败也必须清掉提前写入的认证态，由统一业务异常路径返回 401 并关闭。 */
    @Test
    void lostClusterOwnershipDuringAuthenticationShouldReturnUnauthorized() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-cluster-ownership-lost");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        when(registry.clustered()).thenReturn(true);
        when(registry.withOwnership(any(), any())).thenReturn(false);
        ServerEntity server = new ServerEntity();
        server.setId(9102L);
        when(authenticationService.authenticate(9102L, "test-token")).thenReturn(server);
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper(), authenticationService,
                heartbeatService, registry, mock(MetricsService.class), clock);
        handler.afterConnectionEstablished(socket);

        authenticate(handler, socket, 9102L);
        handler.handleTextMessage(socket, new TextMessage("{\"type\":\"heartbeat\",\"payload\":{}}"));

        org.mockito.ArgumentCaptor<TextMessage> captor = org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket, org.mockito.Mockito.times(2)).sendMessage(captor.capture());
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(),
                new ObjectMapper().readTree(captor.getAllValues().get(0).getPayload()).at("/payload/code").asInt());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER.getCode(),
                new ObjectMapper().readTree(captor.getAllValues().get(1).getPayload()).at("/payload/code").asInt());
        verify(registry, never()).replace(any());
        verifyNoInteractions(heartbeatService);
    }

    /** 后端审计 U18：job 通道数据库故障返回 50001 和原消息 ID，连接与后续心跳保持可用。 */
    @Test
    void jobChannelDatabaseFailureShouldNotCloseAuthenticatedConnection() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-job-database-error");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        ServerEntity server = new ServerEntity();
        server.setId(9201L);
        when(authenticationService.authenticate(9201L, "test-token")).thenReturn(server);
        AgentJobChannel jobChannel = mock(AgentJobChannel.class);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("temporary database failure"))
                .when(jobChannel).handle(any(), any());
        AgentWebSocketHandler handler = businessHandler(clock, authenticationService, heartbeatService,
                registry, null, jobChannel, null);
        handler.afterConnectionEstablished(socket);
        authenticate(handler, socket, 9201L);
        org.mockito.Mockito.clearInvocations(socket);

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"job.result","message_id":"job-db-1","payload":{}}
                """));
        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"heartbeat","message_id":"hb-after-job-db","payload":{}}
                """));

        org.mockito.ArgumentCaptor<TextMessage> captor = org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket, org.mockito.Mockito.times(2)).sendMessage(captor.capture());
        JsonNode error = new ObjectMapper().readTree(captor.getAllValues().get(0).getPayload());
        assertEquals(ErrorCode.DATABASE_ERROR.getCode(), error.at("/payload/code").asInt());
        assertEquals("job-db-1", error.get("message_id").asText());
        assertEquals("heartbeat.ack",
                new ObjectMapper().readTree(captor.getAllValues().get(1).getPayload()).get("type").asText());
        verify(socket, never()).close(any(CloseStatus.class));
    }

    /** 后端审计 U18：源码同步通道的非业务运行时异常返回 50000，而不是误报坏帧并断连。 */
    @Test
    void sourceSyncRuntimeFailureShouldNotCloseAuthenticatedConnection() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-source-sync-runtime-error");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        ServerEntity server = new ServerEntity();
        server.setId(9202L);
        when(authenticationService.authenticate(9202L, "test-token")).thenReturn(server);
        SourceSyncChannel sourceSyncChannel = mock(SourceSyncChannel.class);
        doThrow(new IllegalArgumentException("unexpected channel state"))
                .when(sourceSyncChannel).handle(any(), any());
        AgentWebSocketHandler handler = businessHandler(clock, authenticationService, heartbeatService,
                registry, null, null, sourceSyncChannel);
        handler.afterConnectionEstablished(socket);
        authenticate(handler, socket, 9202L);
        org.mockito.Mockito.clearInvocations(socket);

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"source.sync.progress","message_id":"sync-runtime-1","payload":{}}
                """));

        JsonNode error = singleResponse(socket);
        assertEquals(ErrorCode.INTERNAL_SERVER_ERROR.getCode(), error.at("/payload/code").asInt());
        assertEquals("sync-runtime-1", error.get("message_id").asText());
        verify(socket, never()).close(any(CloseStatus.class));
    }

    /** 已认证会话上的非法 JSON 仍返回 40000 并以 1007 关闭，不能因保连接修复放松协议校验。 */
    @Test
    void authenticatedMalformedJsonShouldStillCloseAsBadData() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-authenticated-malformed-json");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        ServerEntity server = new ServerEntity();
        server.setId(9203L);
        when(authenticationService.authenticate(9203L, "test-token")).thenReturn(server);
        AgentWebSocketHandler handler = new AgentWebSocketHandler(new ObjectMapper(), authenticationService,
                mock(AgentHeartbeatService.class), registry, mock(MetricsService.class), clock);
        handler.afterConnectionEstablished(socket);
        authenticate(handler, socket, 9203L);
        org.mockito.Mockito.clearInvocations(socket);

        handler.handleTextMessage(socket, new TextMessage("{not-json"));

        JsonNode error = singleResponse(socket);
        assertEquals(ErrorCode.BAD_REQUEST.getCode(), error.at("/payload/code").asInt());
        verify(socket).close(CloseStatus.BAD_DATA);
    }

    /** 后端审计 U24：源码同步独立桶超限返回 42902 并关闭，且不进入同步业务通道。 */
    @Test
    void sourceSyncRateLimitShouldSendErrorAndClose() throws Exception {
        MutableClock clock = new MutableClock(CONNECTED_AT);
        WebSocketSession socket = socket("agent-source-sync-rate-limit");
        AgentAuthenticationService authenticationService = mock(AgentAuthenticationService.class);
        AgentHeartbeatService heartbeatService = mock(AgentHeartbeatService.class);
        AgentConnectionRegistry registry = mock(AgentConnectionRegistry.class);
        AgentMessageRateLimiter rateLimiter = mock(AgentMessageRateLimiter.class);
        when(rateLimiter.allowSourceSync(socket.getId())).thenReturn(false);
        when(registry.replace(any())).thenReturn(java.util.Optional.empty());
        ServerEntity server = new ServerEntity();
        server.setId(9204L);
        when(authenticationService.authenticate(9204L, "test-token")).thenReturn(server);
        SourceSyncChannel sourceSyncChannel = mock(SourceSyncChannel.class);
        AgentWebSocketHandler handler = businessHandler(clock, authenticationService, heartbeatService,
                registry, rateLimiter, null, sourceSyncChannel);
        handler.afterConnectionEstablished(socket);
        authenticate(handler, socket, 9204L);
        org.mockito.Mockito.clearInvocations(socket);

        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"source.sync.ready","message_id":"sync-rate-1","payload":{"protocol_version":1}}
                """));

        JsonNode error = singleResponse(socket);
        assertEquals(ErrorCode.AGENT_MESSAGE_RATE_LIMIT_REACHED.getCode(), error.at("/payload/code").asInt());
        assertEquals("sync-rate-1", error.get("message_id").asText());
        verify(socket).close(CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(sourceSyncChannel);
    }

    /** 构造包含 job/source.sync 通道的业务测试 Handler，缺省依赖不参与被测路径。 */
    private AgentWebSocketHandler businessHandler(Clock clock, AgentAuthenticationService authenticationService,
            AgentHeartbeatService heartbeatService, AgentConnectionRegistry registry,
            AgentMessageRateLimiter rateLimiter, AgentJobChannel jobChannel, SourceSyncChannel sourceSyncChannel) {
        org.springframework.beans.factory.ObjectProvider<cloide.server.module.command.CommandResultHandler> commands =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        org.springframework.beans.factory.ObjectProvider<cloide.server.module.middleware.MiddlewareChannel> middleware =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        return new AgentWebSocketHandler(new ObjectMapper().findAndRegisterModules(), authenticationService,
                heartbeatService, registry, mock(MetricsService.class), clock, null, rateLimiter,
                null, null, null, commands, jobChannel, sourceSyncChannel, middleware,
                mock(cloide.server.module.operations.LinkChannel.class));
    }

    /** 使用统一测试凭据完成认证；凭据只存在于内存 Mock，不写入日志或外部资源。 */
    private void authenticate(AgentWebSocketHandler handler, WebSocketSession socket, long serverId) throws Exception {
        handler.handleTextMessage(socket, new TextMessage("""
                {"type":"agent.authenticate","payload":{"server_id":%d,"token":"test-token"}}
                """.formatted(serverId)));
    }

    /** 读取当前 Socket 唯一一条响应，避免测试依赖异步投递或真实网络。 */
    private JsonNode singleResponse(WebSocketSession socket) throws Exception {
        org.mockito.ArgumentCaptor<TextMessage> captor = org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(socket).sendMessage(captor.capture());
        return new ObjectMapper().readTree(captor.getValue().getPayload());
    }

    private AgentWebSocketHandler handler(Clock clock) {
        return new AgentWebSocketHandler(new ObjectMapper(), mock(AgentAuthenticationService.class),
                mock(AgentHeartbeatService.class), mock(AgentConnectionRegistry.class),
                mock(MetricsService.class), clock);
    }

    private WebSocketSession socket(String id) {
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn(id);
        when(socket.isOpen()).thenReturn(true);
        return socket;
    }

    /** 提供测试可推进的 UTC Clock。 */
    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void set(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
