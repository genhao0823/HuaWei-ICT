package cloide.server.module.operations;

import java.util.Optional;

/** 在已经记下的发布里选一个动作。没有可用结果时，草案仍按规则生成。 */
public interface AlertDiagnosisAdvisor {
    record Choice(String releaseId, String action, String summary, String rationale) {}

    Optional<Choice> advise(long actorId, OperationsService.Detail detail, String logExcerpt, String metricExcerpt,
            String recoveryExcerpt, String runtimeExcerpt);
}
