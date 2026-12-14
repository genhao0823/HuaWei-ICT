package cloide.server.module.ai.model;

import java.util.List;

/** 交给模型的告警、发布名单和已经脱敏的作业日志。发布编号只能来自这份名单，不能由调用方另填。 */
public record AlertReleaseFacts(long alertId, String metric, String level, String currentValue,
        String thresholdValue, List<Candidate> releases, String logExcerpt) {
    public record Candidate(String id, String service, String status, String commitSha, String previousHealthyId,
            String place) {}
}
