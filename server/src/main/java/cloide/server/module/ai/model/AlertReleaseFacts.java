package cloide.server.module.ai.model;

import java.util.List;

/** 交给模型的告警、发布名单、已脱敏日志、主机采样、恢复核验和应用观测。发布编号只能来自这份名单。 */
public record AlertReleaseFacts(long alertId, String metric, String level, String currentValue,
        String thresholdValue, List<Candidate> releases, String logExcerpt, String metricExcerpt,
        String recoveryExcerpt, String runtimeExcerpt) {
    public record Candidate(String id, String service, String status, String commitSha, String previousHealthyId,
            String delivery, String place) {}
}
