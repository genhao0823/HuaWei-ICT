package cloide.server.scheduler;

import cloide.server.module.job.RunLogRetentionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 按项目设置的作业日志保留天数定期清理过期终态作业日志分段。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RunLogRetentionScheduler {
    private final RunLogRetentionService retentions;

    @Scheduled(cron = "${cloide.run-logs.cleanup-cron:0 30 3 * * ?}")
    public void cleanupExpiredRunLogs() {
        try {
            var result = retentions.cleanupExpired();
            if (result.logsDeleted() > 0) {
                log.info("Run log retention cleanup completed, policies={}, jobsCleaned={}, logsDeleted={}",
                        result.policies(), result.jobsCleaned(), result.logsDeleted());
            }
        } catch (RuntimeException exception) {
            log.error("Run log retention cleanup failed", exception);
        }
    }
}
