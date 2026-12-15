package cloide.server.module.ai.model;

import java.util.List;

/** 交给模型的告警、发布名单、已脱敏的作业日志和已记下的主机采样。发布编号只能来自这份名单。 */
public record AlertReleaseFacts(long alertId, String metric, String level, String currentValue,
        String thresholdValue, List<Candidate> releases, String logExcerpt, String metricExcerpt) {
    public record Candidate(String id, String service, String status, String commitSha, String previousHealthyId,
            String place) {}
}
