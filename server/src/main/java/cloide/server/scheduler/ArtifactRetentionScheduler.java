package cloide.server.scheduler;

import cloide.server.module.release.ArtifactRetentionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 按项目设置的制品保留天数定期清理过期且未被引用的制品。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ArtifactRetentionScheduler {
    private final ArtifactRetentionService retentions;

    @Scheduled(cron = "${cloide.artifacts.retention-cleanup-cron:0 15 3 * * ?}")
    public void cleanupExpiredArtifacts() {
        try {
            var result = retentions.cleanupExpired();
            if (result.artifactsDeleted() > 0 || result.blobFailures() > 0) {
                log.info("Artifact retention cleanup completed, policies={}, artifactsDeleted={}, blobsDeleted={}, blobFailures={}",
                        result.policies(), result.artifactsDeleted(), result.blobsDeleted(), result.blobFailures());
            }
        } catch (RuntimeException exception) {
            log.error("Artifact retention cleanup failed", exception);
        }
    }
}
