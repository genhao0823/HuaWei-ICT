package cloide.server.scheduler;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cloide.server.common.cleanup.CleanupResult;
import cloide.server.module.alert.service.AlertEvaluationService;
import cloide.server.module.alert.service.AlertNotificationCleanupService;
import cloide.server.module.alert.service.AlertRecordCleanupService;
import cloide.server.module.metrics.outbox.OutboxCleanupService;
import cloide.server.module.metrics.service.MetricsCleanupService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 验证统一清理调度入口只负责触发清理服务、隔离单轮异常，
 * 并在服务 Bean 未装配（模块/开关关闭）时跳过。
 */
class DataCleanupSchedulesTests {

    private static final String TRUNCATED_WARNING =
            "单轮达到批次上限，仍有待清理过期数据，请调高频率或批次数上限";

    /** Metrics 与 ingestion 的默认 cron 每小时错峰，避免同时形成删除压力。 */
    @Test
    void metricSchedulesShouldUseHourlyStaggeredCronFallbacks() throws NoSuchMethodException {
        Scheduled metrics = DataCleanupSchedules.class.getMethod("cleanupExpiredMetrics")
                .getAnnotation(Scheduled.class);
        Scheduled ingestion = DataCleanupSchedules.class.getMethod("cleanupExpiredIngestions")
                .getAnnotation(Scheduled.class);

        assertEquals("${cloide.metrics.cleanup-cron:0 15 * * * ?}", metrics.cron());
        assertEquals("${cloide.metrics.ingestion-cleanup-cron:0 30 * * * ?}", ingestion.cron());
    }

    /** 调度方法委托对应清理服务并记录空结果。 */
    @Test
    void schedulesShouldDelegateToCleanupServices() {
        MetricsCleanupService metrics = Mockito.mock(MetricsCleanupService.class);
        when(metrics.cleanupExpiredMetrics()).thenReturn(Optional.empty());
        OutboxCleanupService outbox = Mockito.mock(OutboxCleanupService.class);
        when(outbox.cleanupExpiredPublishedOutbox()).thenReturn(Optional.empty());

        DataCleanupSchedules schedules = new DataCleanupSchedules(
                provider(metrics), provider(null), provider(null), provider(null), provider(null),
                provider(outbox), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(null));

        schedules.cleanupExpiredMetrics();
        schedules.cleanupExpiredPublishedOutbox();

        verify(metrics).cleanupExpiredMetrics();
        verify(outbox).cleanupExpiredPublishedOutbox();
    }

    /** 服务抛出的异常被调度入口吞掉，只影响当前轮次。 */
    @Test
    void schedulesShouldIsolateCleanupFailure() {
        AlertNotificationCleanupService service = Mockito.mock(AlertNotificationCleanupService.class);
        doThrow(new IllegalStateException("database unavailable")).when(service).cleanupExpiredNotifications();

        DataCleanupSchedules schedules = new DataCleanupSchedules(
                provider(null), provider(null), provider(null), provider(service), provider(null),
                provider(null), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(null));

        schedules.cleanupExpiredNotifications();

        verify(service).cleanupExpiredNotifications();
    }

    /** 服务 Bean 未装配（模块关闭或清理开关关闭）时本轮跳过且不触发任何服务。 */
    @Test
    void schedulesShouldSkipWhenServiceBeanAbsent() {
        MetricsCleanupService service = Mockito.mock(MetricsCleanupService.class);

        DataCleanupSchedules schedules = new DataCleanupSchedules(
                provider(null), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(null));

        schedules.cleanupExpiredMetrics();

        verifyNoInteractions(service);
    }

    /** 后端审计 #17：告警清理这一轮先对账收口「规则已删除或停用」的状态行，再做保留期清理。 */
    @Test
    void alertCleanupShouldReconcileStatesOfInactiveRulesBeforeCleanup() {
        AlertEvaluationService evaluation = Mockito.mock(AlertEvaluationService.class);
        AlertRecordCleanupService cleanup = Mockito.mock(AlertRecordCleanupService.class);
        when(cleanup.cleanupExpiredAlertRecords()).thenReturn(Optional.empty());

        DataCleanupSchedules schedules = alertCleanupSchedules(evaluation, cleanup);

        schedules.cleanupExpiredAlertRecords();

        InOrder order = inOrder(evaluation, cleanup);
        order.verify(evaluation).reconcileStatesOfInactiveRules(1000);
        order.verify(cleanup).cleanupExpiredAlertRecords();
    }

    /** 对账失败只影响这一步：同一轮的保留期清理照常执行，对账留到下一轮重试。 */
    @Test
    void reconcileFailureShouldNotBlockAlertRecordCleanup() {
        AlertEvaluationService evaluation = Mockito.mock(AlertEvaluationService.class);
        when(evaluation.reconcileStatesOfInactiveRules(anyInt())).thenThrow(new IllegalStateException("lock wait timeout"));
        AlertRecordCleanupService cleanup = Mockito.mock(AlertRecordCleanupService.class);
        when(cleanup.cleanupExpiredAlertRecords()).thenReturn(Optional.empty());

        DataCleanupSchedules schedules = alertCleanupSchedules(evaluation, cleanup);

        assertDoesNotThrow(schedules::cleanupExpiredAlertRecords);

        verify(cleanup).cleanupExpiredAlertRecords();
    }

    /** 保留期清理关闭（服务 Bean 未装配）时对账照常执行：它修的是状态，不是保留期。 */
    @Test
    void reconcileShouldRunEvenWhenAlertRecordCleanupIsAbsent() {
        AlertEvaluationService evaluation = Mockito.mock(AlertEvaluationService.class);

        DataCleanupSchedules schedules = alertCleanupSchedules(evaluation, null);

        schedules.cleanupExpiredAlertRecords();

        verify(evaluation).reconcileStatesOfInactiveRules(1000);
    }

    /** 截断结果除常规完成日志外，额外输出可操作的 WARN。 */
    @Test
    void truncatedCleanupShouldWarnThatExpiredRowsMayRemain() {
        MetricsCleanupService metrics = Mockito.mock(MetricsCleanupService.class);
        when(metrics.cleanupExpiredMetrics()).thenReturn(Optional.of(
                new CleanupResult(LocalDateTime.of(2026, 12, 21, 1, 15), 100, 100000, 5L, true)));
        DataCleanupSchedules schedules = new DataCleanupSchedules(
                provider(metrics), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(null));

        List<ILoggingEvent> events = captureSchedulerLogs(schedules::cleanupExpiredMetrics);

        assertTrue(events.stream().anyMatch(event -> event.getLevel() == Level.INFO
                && event.getFormattedMessage().contains("Metrics cleanup completed")));
        assertTrue(events.stream().anyMatch(event -> event.getLevel() == Level.WARN
                && event.getFormattedMessage().contains(TRUNCATED_WARNING)));
    }

    /** 正常完成或旧四参结果均不产生截断 WARN。 */
    @Test
    void nonTruncatedCleanupShouldNotEmitTruncationWarning() {
        MetricsCleanupService metrics = Mockito.mock(MetricsCleanupService.class);
        when(metrics.cleanupExpiredMetrics()).thenReturn(Optional.of(
                new CleanupResult(LocalDateTime.of(2026, 12, 21, 1, 15), 1, 2, 5L)));
        DataCleanupSchedules schedules = new DataCleanupSchedules(
                provider(metrics), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(null));

        List<ILoggingEvent> events = captureSchedulerLogs(schedules::cleanupExpiredMetrics);

        assertFalse(events.stream().anyMatch(event -> event.getLevel() == Level.WARN
                && event.getFormattedMessage().contains(TRUNCATED_WARNING)));
    }

    /** 捕获单个同步调度调用的日志，并确保断言失败时也解绑 Appender。 */
    private List<ILoggingEvent> captureSchedulerLogs(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(DataCleanupSchedules.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
            return List.copyOf(appender.list);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private DataCleanupSchedules alertCleanupSchedules(AlertEvaluationService evaluation,
            AlertRecordCleanupService cleanup) {
        return new DataCleanupSchedules(
                provider(null), provider(null), provider(cleanup), provider(null), provider(null),
                provider(null), provider(null), provider(null), provider(null), provider(null),
                provider(null), provider(null), provider(evaluation));
    }

    /** 构造返回固定 Bean 的 ObjectProvider 桩；null 表示 Bean 未装配。 */
    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> provider(T service) {
        ObjectProvider<T> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        return provider;
    }
}
