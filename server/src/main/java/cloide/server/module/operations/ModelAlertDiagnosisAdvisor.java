package cloide.server.module.operations;

import cloide.server.module.ai.model.AlertReleaseFacts;
import cloide.server.module.ai.model.ReleaseActionChoice;
import cloide.server.module.ai.provider.AiProviderResolver;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 模型只能从告警详情里的发布里选。调用失败或没有配置时不产生选择。 */
@Component
@ConditionalOnProperty(name = "cloide.ai.enabled", havingValue = "true")
public class ModelAlertDiagnosisAdvisor implements AlertDiagnosisAdvisor {
    private static final Logger log = LoggerFactory.getLogger(ModelAlertDiagnosisAdvisor.class);
    private final ObjectProvider<AiProviderResolver> resolvers;

    public ModelAlertDiagnosisAdvisor(ObjectProvider<AiProviderResolver> resolvers) {
        this.resolvers = resolvers;
    }

    @Override
    public Optional<Choice> advise(long actorId, OperationsService.Detail detail, String logExcerpt,
            String metricExcerpt, String recoveryExcerpt, String runtimeExcerpt) {
        AiProviderResolver resolver = resolvers.getIfAvailable();
        if (resolver == null) {
            return Optional.empty();
        }
        try {
            ReleaseActionChoice choice = resolver.resolveForActor(actorId).provider()
                    .chooseReleaseAction(facts(detail, logExcerpt, metricExcerpt, recoveryExcerpt, runtimeExcerpt));
            return Optional.of(new Choice(choice.releaseId(), choice.action(), choice.summary(), choice.rationale()));
        } catch (RuntimeException ex) {
            log.info("alert diagnosis model was not used, alertId={}, reason={}",
                    detail.alert().id(), ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static AlertReleaseFacts facts(OperationsService.Detail detail, String logExcerpt,
            String metricExcerpt, String recoveryExcerpt, String runtimeExcerpt) {
        var releases = new LinkedHashMap<String, AlertReleaseFacts.Candidate>();
        for (OperationsService.Change change : detail.healthyAtAlert()) {
            releases.put(change.id(), candidate(change, "healthy"));
        }
        for (OperationsService.Change change : detail.nearby()) {
            releases.putIfAbsent(change.id(), candidate(change, "nearby"));
        }
        OperationsService.Alert alert = detail.alert();
        return new AlertReleaseFacts(alert.id(), alert.metric(), alert.level(), number(alert.currentValue()),
                number(alert.thresholdValue()), new ArrayList<>(releases.values()), logExcerpt, metricExcerpt,
                recoveryExcerpt, runtimeExcerpt);
    }

    private static AlertReleaseFacts.Candidate candidate(OperationsService.Change change, String place) {
        String delivery = change.delivery() == null || change.delivery().isBlank() ? "http" : change.delivery();
        return new AlertReleaseFacts.Candidate(change.id(), change.service(), change.status(), change.commitSha(),
                change.previousHealthyId(), delivery, place);
    }

    private static String number(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }
}
