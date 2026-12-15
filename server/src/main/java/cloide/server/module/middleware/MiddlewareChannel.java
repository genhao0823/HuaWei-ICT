package cloide.server.module.middleware;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.websocket.AgentConnectionRegistry;
import cloide.server.websocket.AgentMessage;
import cloide.server.websocket.AgentWebSocketSession;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;

@Component
@RequiredArgsConstructor
public class MiddlewareChannel {
    @Value("${cloide.engineering.recovery:false}")
    private boolean recovering;
    private final MiddlewareService middleware;
    private final cloide.server.module.operations.ConnectionAuthCheckService authChecks;
    private final AgentConnectionRegistry connections;
    private final ObjectMapper json;
    private final Clock clock;

    public void handle(AgentWebSocketSession session, AgentMessage message) throws IOException {
        if (!connections.isCurrent(session)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        JsonNode payload = message.payload();
        if (payload == null || !payload.isObject()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if ("middleware.ready".equals(message.type())) {
            if (integer(payload, "protocol_version") != 1) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            session.enableMiddlewareOps();
            dispatch(session);
            return;
        }
        if (!session.supportsMiddlewareOps()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        long serverId = session.serverId();
        if ("middleware.auth_accepted".equals(message.type())) {
            authChecks.accepted(serverId, authCheckId(payload));
            return;
        }
        if ("middleware.auth_result".equals(message.type())) {
            String checkId = authCheckId(payload);
            JsonNode authenticated = payload.path("authenticated");
            if (!authenticated.isBoolean()) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            authChecks.finish(serverId, checkId, authenticated.booleanValue(), optionalText(payload, "detail"));
            send(session, "middleware.auth_result.ack", Map.of("check_id", checkId));
            return;
        }
        String operationId = text(payload, "operation_id");
        if (!MiddlewareService.checkedId(operationId).equals(operationId)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        switch (message.type()) {
            case "middleware.accepted" -> middleware.accepted(serverId, operationId);
            case "middleware.result" -> {
                middleware.finish(serverId, operationId, text(payload, "status"), payload.get("evidence"),
                        optionalText(payload, "output"));
                send(session, "middleware.result.ack", Map.of("operation_id", operationId));
            }
            default -> throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    public void wake(long serverId) throws IOException {
        var session = connections.current(serverId);
        if (session.isPresent() && session.get().supportsMiddlewareOps()) {
            dispatch(session.get());
        }
    }

    public void wakeAuth(long serverId) throws IOException {
        wake(serverId);
    }

    private void dispatch(AgentWebSocketSession session) throws IOException {
        if (recovering) {
            return;
        }
        long serverId = session.serverId();
        var next = middleware.next(serverId);
        if (connections.isCurrent(session)) {
            if (next.isPresent()) {
                send(session, next.get().type(), next.get().payload());
            }
            var auth = authChecks.next(serverId);
            if (auth.isPresent()) {
                send(session, auth.get().type(), auth.get().payload());
            }
        }
    }

    private static String authCheckId(JsonNode payload) {
        String checkId = text(payload, "check_id");
        if (!cloide.server.module.operations.ConnectionAuthCheckService.checkedId(checkId).equals(checkId)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return checkId;
    }

    private void send(AgentWebSocketSession session, String type, Map<String, Object> payload) throws IOException {
        var frame = new AgentMessage(type, UUID.randomUUID().toString(), Instant.now(clock).toString(),
                json.valueToTree(payload));
        session.send(new TextMessage(json.writeValueAsString(frame)));
    }

    private static String text(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        if (!value.isTextual()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return value.textValue();
    }

    private static String optionalText(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        return value.isTextual() ? value.textValue() : null;
    }

    private static int integer(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return value.intValue();
    }
}
