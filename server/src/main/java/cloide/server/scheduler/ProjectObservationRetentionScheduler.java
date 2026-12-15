package cloide.server.scheduler;

import cloide.server.module.operations.ProjectObservationRetentionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 按项目设置的运行观测保留天数定期清理过期观测。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProjectObservationRetentionScheduler {
    private final ProjectObservationRetentionService retentions;

    @Scheduled(cron = "${cloide.observations.cleanup-cron:0 45 3 * * ?}")
    public void cleanupExpiredObservations() {
        try {
            var result = retentions.cleanupExpired();
            if (result.observationsDeleted() > 0) {
                log.info("Observation retention cleanup completed, policies={}, projectsCleaned={}, observationsDeleted={}",
                        result.policies(), result.projectsCleaned(), result.observationsDeleted());
            }
        } catch (RuntimeException exception) {
            log.error("Observation retention cleanup failed", exception);
        }
    }
}
