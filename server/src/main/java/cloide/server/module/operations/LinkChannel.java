package cloide.server.module.operations;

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

/** 把 TCP 检查派给已经发送 link.ready 的发布节点。不要求该节点登记过中间件实例。 */
@Component
@RequiredArgsConstructor
public class LinkChannel {
    @Value("${cloide.engineering.recovery:false}")
    private boolean recovering;
    private final ConnectionCheckService checks;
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
        if ("link.ready".equals(message.type())) {
            if (integer(payload, "protocol_version") != 1) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            dispatch(session);
            return;
        }
        String checkId = text(payload, "check_id");
        long serverId = session.serverId();
        switch (message.type()) {
            case "link.accepted" -> checks.accepted(serverId, checkId);
            case "link.result" -> {
                if (!payload.path("reachable").isBoolean()) {
                    throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
                }
                checks.finish(serverId, checkId, payload.get("reachable").booleanValue(), optional(payload, "detail"));
                send(session, "link.result.ack", Map.of("check_id", checkId));
            }
            default -> throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    public void wake(long serverId) throws IOException {
        var session = connections.current(serverId);
        if (session.isPresent()) {
            dispatch(session.get());
        }
    }

    private void dispatch(AgentWebSocketSession session) throws IOException {
        if (recovering || !connections.isCurrent(session)) {
            return;
        }
        var next = checks.next(session.serverId());
        if (next.isPresent()) {
            send(session, next.get().type(), next.get().payload());
        }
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

    private static String optional(JsonNode payload, String field) {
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
