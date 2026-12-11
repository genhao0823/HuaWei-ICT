package cloide.server.module.metrics.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import cloide.server.module.alert.consume.MetricsReportedMessage;
import cloide.server.module.alert.consume.MetricsReportedMessageValidator;
import cloide.server.module.metrics.dto.MetricsReportPayload;
import cloide.server.module.metrics.mapper.MetricsMapper;
import cloide.server.module.metrics.outbox.OutboxEnvelopeFactory;
import cloide.server.module.metrics.outbox.OutboxService;
import cloide.server.module.server.service.ServerService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

/**
 * 指标入口校验与消费侧契约校验的一致性（后端审计 #03）。同一批载荷分别过
 * {@link MetricsService#report} 和 {@link MetricsReportedMessageValidator}，两边结论必须相同：
 * 入口放行而消费侧拒收的消息会进死信，那台服务器上所有规则的告警评估随之静默失效。
 *
 * <p>不含“契约必填字段缺失”的载荷：入口目前对这类字段放行、消费侧拒收，是已知且未修的不一致，
 * 见缺陷记录 #03 的修复记录。</p>
 */
@ExtendWith(MockitoExtension.class)
class MetricsValidationConsistencyTests {

    private static final Long SERVER_ID = 1L;
    private static final OffsetDateTime COLLECTED_AT = OffsetDateTime.of(2026, 11, 25, 0, 0, 0, 0, ZoneOffset.UTC);
    /** 与 {@code OutboxEnvelopeFactory.PRODUCER} 相同；原常量是包私有，测试包访问不到。 */
    private static final String PRODUCER = "metrics-service";

    @Mock
    private MetricsMapper metricsMapper;
    @Mock
    private ServerService serverService;
    @Mock
    private OutboxService outboxService;
    @Mock
    private OutboxEnvelopeFactory envelopeFactory;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private MetricsService entry;
    private final MetricsReportedMessageValidator consumer = new MetricsReportedMessageValidator();

    @BeforeEach
    void setUp() {
        entry = new MetricsServiceImpl(metricsMapper, serverService, outboxService, envelopeFactory, eventPublisher,
                new ProcessSnapshotRegistry(Clock.systemUTC()), new ResourcesSnapshotRegistry(Clock.systemUTC()));
    }

    /** 每个用例对合法载荷做一处改动，并给出两边都应得出的结论。 */
    static Stream<Arguments> samples() {
        return Stream.of(
                sample("合法载荷", payload -> { }, true),
                sample("温度为 0", payload -> payload.setTemperature(bd("0")), true),
                sample("温度缺失", payload -> payload.setTemperature(null), true),
                sample("负载缺失", payload -> payload.setLoadAvg(null), true),
                sample("温度为负", payload -> payload.setTemperature(bd("-5")), false),
                sample("负载为负", payload -> payload.setLoadAvg(bd("-0.1")), false),
                sample("CPU 百分比越界", payload -> payload.setCpuPercent(bd("100.01")), false),
                sample("内存百分比为负", payload -> payload.setMemoryPercent(bd("-1")), false),
                sample("已用内存为负", payload -> payload.setMemoryUsed(-1L), false),
                sample("已用内存大于总量", payload -> payload.setMemoryUsed(1001L), false),
                sample("已用磁盘大于总量", payload -> payload.setDiskUsed(1001L), false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void entryAndConsumerShouldAgree(String name, Consumer<MetricsReportPayload> mutation, boolean accepted) {
        MetricsReportPayload payload = validPayload();
        mutation.accept(payload);
        // 只有被入口接受的载荷才会走到入库；被拒绝的载荷用不到这些 stub，所以按用例结论声明。
        if (accepted) {
            when(serverService.existsActiveForUpdate(SERVER_ID)).thenReturn(true);
            when(metricsMapper.insertIngestion(any())).thenReturn(1);
            when(metricsMapper.insertMetric(any())).thenReturn(1);
        }

        assertEquals(accepted, acceptedByEntry(payload), name + "：入口结论");
        assertEquals(accepted, acceptedByConsumer(payload), name + "：消费侧结论");
    }

    /** 入口只把“载荷非法”算作拒绝；其他异常说明装配有问题，直接让用例失败。 */
    private boolean acceptedByEntry(MetricsReportPayload payload) {
        try {
            entry.report(SERVER_ID, UUID.randomUUID().toString(), payload);
            return true;
        } catch (MetricsRejectedException exception) {
            assertEquals(MetricsRejectionReason.INVALID_METRICS_PAYLOAD, exception.getReason());
            return false;
        }
    }

    private boolean acceptedByConsumer(MetricsReportPayload payload) {
        try {
            consumer.validate(messageOf(payload));
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    /** 消费侧收到的是入口入库后经 Outbox 发出的同一组字段，这里直接由载荷构造同构的消息。 */
    private static MetricsReportedMessage messageOf(MetricsReportPayload payload) {
        MetricsReportedMessage.Payload body = new MetricsReportedMessage.Payload(payload.getServerId(),
                UUID.randomUUID().toString(), payload.getCollectedAt().toString(), payload.getCpuPercent(),
                payload.getMemoryPercent(), payload.getMemoryUsed(), payload.getMemoryTotal(),
                payload.getDiskPercent(), payload.getDiskUsed(), payload.getDiskTotal(), payload.getNetRx(),
                payload.getNetTx(), payload.getTemperature(), payload.getLoadAvg());
        return new MetricsReportedMessage(UUID.randomUUID().toString(), OutboxEnvelopeFactory.EVENT_TYPE, 1,
                COLLECTED_AT.toString(), PRODUCER, body);
    }

    private static MetricsReportPayload validPayload() {
        MetricsReportPayload payload = new MetricsReportPayload();
        payload.setServerId(SERVER_ID);
        payload.setCollectedAt(COLLECTED_AT);
        payload.setCpuPercent(bd("35.2"));
        payload.setMemoryPercent(bd("48.1"));
        payload.setMemoryUsed(481L);
        payload.setMemoryTotal(1000L);
        payload.setDiskPercent(bd("61.5"));
        payload.setDiskUsed(615L);
        payload.setDiskTotal(1000L);
        payload.setNetRx(123L);
        payload.setNetTx(456L);
        payload.setTemperature(bd("42.5"));
        payload.setLoadAvg(bd("0.76"));
        return payload;
    }

    /** 把 lambda 的目标类型定下来，否则它落在 Object 可变参数里无法推断。 */
    private static Arguments sample(String name, Consumer<MetricsReportPayload> mutation, boolean accepted) {
        return Arguments.of(name, mutation, accepted);
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }
}
