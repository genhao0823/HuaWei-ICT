package cloide.server.module.job;

import cloide.server.module.metrics.outbox.OutboxService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class RunWakeupEventsTests {

    @Mock
    private OutboxService outbox;

    @Mock
    private AgentJobChannel channel;

    private RunWakeupEvents events;

    @BeforeEach
    void setUp() {
        events = new RunWakeupEvents(outbox, new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC), channel);
    }

    @Test
    void validWakeupDispatchesByServerId() throws IOException {
        events.consume(message("{\"payload\":{\"job_id\":\"5e265a0a-4b40-4de0-a54e-b80be27bb3f8\","
                + "\"server_id\":12}}"));

        verify(channel).wake(12L);
    }

    @Test
    void missingServerIdKeepsExistingRejectSemantics() {
        assertThatThrownBy(() -> events.consume(message("{\"payload\":{\"job_id\":"
                + "\"5e265a0a-4b40-4de0-a54e-b80be27bb3f8\"}}")))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class)
                .hasMessage("job.wakeup.v1 缺少有效节点标识");

        verifyNoInteractions(channel);
    }

    @Test
    void malformedJsonRejectsImmediatelyWithoutWakeup() {
        assertThatThrownBy(() -> events.consume(message("{\"payload\":{")))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class)
                .hasMessage("job.wakeup.v1 消息体不是合法 JSON")
                .hasCauseInstanceOf(JsonProcessingException.class);

        verifyNoInteractions(channel);
    }

    private static Message message(String json) {
        return new Message(json.getBytes(StandardCharsets.UTF_8), new MessageProperties());
    }
}
