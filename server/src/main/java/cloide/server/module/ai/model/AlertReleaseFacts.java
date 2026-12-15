package cloide.server.module.ai.model;

import java.util.List;

/** 交给模型的告警和发布名单。发布编号只能来自这份名单，不能由调用方另填。 */
public record AlertReleaseFacts(long alertId, String metric, String level, String currentValue,
        String thresholdValue, List<Candidate> releases) {
    public record Candidate(String id, String service, String status, String commitSha, String previousHealthyId,
            String place) {}
}
