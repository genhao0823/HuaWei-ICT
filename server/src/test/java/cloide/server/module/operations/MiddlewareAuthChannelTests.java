package cloide.server.module.operations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.middleware.MiddlewareChannel;
import cloide.server.module.middleware.MiddlewareService;
import cloide.server.websocket.AgentConnectionRegistry;
import cloide.server.websocket.AgentMessage;
import cloide.server.websocket.AgentWebSocketSession;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

class MiddlewareAuthChannelTests {
    private static final long SERVER = 13L;

    @Test
    void readyDispatchesAuthCheckAndResultFramesUpdateServerWithoutTrustingCallerFields() throws Exception {
        ObjectMapper json = new ObjectMapper();
        MiddlewareService middleware = mock(MiddlewareService.class);
        ConnectionAuthCheckService authChecks = mock(ConnectionAuthCheckService.class);
        AgentConnectionRegistry connections = new AgentConnectionRegistry();
        Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn("auth-channel-session");
        when(socket.isOpen()).thenReturn(true);
        List<TextMessage> sent = new ArrayList<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return null;
        }).when(socket).sendMessage(any(TextMessage.class));
        AgentWebSocketSession session = new AgentWebSocketSession(socket, clock);
        session.authenticate(SERVER, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        connections.replace(session);
        when(middleware.next(SERVER)).thenReturn(Optional.empty());
        String checkId = UUID.randomUUID().toString();
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("check_id", checkId);
        payload.put("project_id", 50L);
        payload.put("kind", "postgres");
        payload.put("instance_path", "/srv/cloide/orders-pg");
        payload.put("deadline", "2026-12-15T10:05:00Z");
        when(authChecks.next(SERVER)).thenReturn(Optional.of(
                new ConnectionAuthCheckService.Dispatch("middleware.auth_check", payload)));
        MiddlewareChannel channel = new MiddlewareChannel(middleware, authChecks, connections, json, clock);

        channel.handle(session, message(json, "middleware.ready", "{\"protocol_version\":1}"));
        assertEquals("middleware.auth_check", frameType(json, sent.getLast()));
        assertEquals(checkId, json.readTree(sent.getLast().getPayload()).path("payload").path("check_id").asText());

        channel.handle(session, message(json, "middleware.auth_accepted",
                "{\"check_id\":\"" + checkId + "\"}"));
        verify(authChecks).accepted(SERVER, checkId);

        channel.handle(session, message(json, "middleware.auth_result",
                "{\"check_id\":\"" + checkId + "\",\"authenticated\":false,\"detail\":\"bad password\",\"extra\":1}"));
        verify(authChecks).finish(SERVER, checkId, false, "bad password");
        assertEquals("middleware.auth_result.ack", frameType(json, sent.getLast()));
        assertEquals(checkId, json.readTree(sent.getLast().getPayload()).path("payload").path("check_id").asText());

        channel.wakeAuth(SERVER);
        assertEquals("middleware.auth_check", frameType(json, sent.getLast()));

        BusinessException invalid = assertThrows(BusinessException.class, () -> channel.handle(session,
                message(json, "middleware.auth_result", "{\"check_id\":\"" + checkId + "\"}")));
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, invalid.getErrorCode());
        BusinessException badId = assertThrows(BusinessException.class, () -> channel.handle(session,
                message(json, "middleware.auth_accepted", "{\"check_id\":\"not-a-uuid\"}")));
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, badId.getErrorCode());
        ArgumentCaptor<Boolean> authenticated = ArgumentCaptor.forClass(Boolean.class);
        verify(authChecks).finish(any(Long.class), any(String.class), authenticated.capture(), any());
        assertEquals(false, authenticated.getValue());
    }

    private AgentMessage message(ObjectMapper json, String type, String body) throws Exception {
        return new AgentMessage(type, UUID.randomUUID().toString(), "2026-12-15T10:00:00Z", json.readTree(body));
    }

    private String frameType(ObjectMapper json, TextMessage message) throws Exception {
        return json.readTree(message.getPayload()).path("type").asText();
    }
}
