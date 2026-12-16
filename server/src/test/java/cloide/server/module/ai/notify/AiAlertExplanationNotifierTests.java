package cloide.server.module.ai.notify;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.config.AppProperties;
import cloide.server.module.ai.model.AiAlertFacts;
import cloide.server.module.ai.vo.AiAlertExplanationVo;
import cloide.server.module.alert.entity.AlertRuleEntity;
import cloide.server.module.alert.mapper.AlertRuleMapper;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.client.RestTemplate;

/** 验证告警解释补充通知的渠道故障隔离与邮件收件人清洗，全部外部通道均使用 mock。 */
@ExtendWith(MockitoExtension.class)
class AiAlertExplanationNotifierTests {

    @Mock
    private AlertRuleMapper ruleMapper;

    @Mock
    private RestTemplate restTemplate;

    @Mock
    private JavaMailSender mailSender;

    private AppProperties appProperties;
    private AiAlertExplanationNotifier notifier;

    @BeforeEach
    void setUp() {
        appProperties = new AppProperties();
        appProperties.getAlert().setNotificationEnabled(true);
        notifier = new AiAlertExplanationNotifier(ruleMapper, appProperties, restTemplate, Optional.of(mailSender));
    }

    /** 邮件抛异常后，钉钉与 Webhook 仍各执行一次。 */
    @Test
    void dispatchSupplementShouldContinueDingtalkAndWebhookAfterEmailFailure() {
        stubActiveRule(activeRule("ops@example.com", "https://oapi.dingtalk.com/robot",
                "https://hooks.example.com/cloide"));
        doThrow(new IllegalStateException("smtp down"))
                .when(mailSender).send(any(SimpleMailMessage.class));

        notifier.dispatchSupplement(facts(), explanation());

        verify(mailSender).send(any(SimpleMailMessage.class));
        verify(restTemplate).postForObject(eq("https://oapi.dingtalk.com/robot"), any(), eq(String.class));
        verify(restTemplate).postForObject(eq("https://hooks.example.com/cloide"), any(), eq(String.class));
    }

    /** 规则邮件收件人按逗号拆分、trim，并忽略所有空项。 */
    @Test
    void dispatchSupplementShouldTrimRecipientsAndDropBlankItems() {
        stubActiveRule(activeRule(" ops@example.com, ,backup@example.com, ,\t", null, null));

        notifier.dispatchSupplement(facts(), explanation());

        ArgumentCaptor<SimpleMailMessage> mailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(mailCaptor.capture());
        assertArrayEquals(new String[] {"ops@example.com", "backup@example.com"},
                mailCaptor.getValue().getTo());
    }

    /** 收件人清洗后为空时不发邮件，也不影响其它已配置渠道。 */
    @Test
    void dispatchSupplementShouldSkipBlankRecipientsWithoutBlockingWebhook() {
        stubActiveRule(activeRule(" , , ,\t", null, "https://hooks.example.com/cloide"));

        notifier.dispatchSupplement(facts(), explanation());

        verify(mailSender, never()).send(any(SimpleMailMessage.class));
        verify(restTemplate).postForObject(eq("https://hooks.example.com/cloide"), any(), eq(String.class));
    }

    private void stubActiveRule(AlertRuleEntity rule) {
        when(ruleMapper.selectActiveRuleById(456L)).thenReturn(rule);
    }

    private AlertRuleEntity activeRule(String email, String dingtalk, String webhook) {
        AlertRuleEntity rule = new AlertRuleEntity();
        rule.setId(456L);
        rule.setEnabled(true);
        rule.setNotifyEmail(email);
        rule.setNotifyDingtalk(dingtalk);
        rule.setNotifyWebhook(webhook);
        return rule;
    }

    private AiAlertFacts facts() {
        return new AiAlertFacts(789L, 456L, 123L, "cpu", 92.5, 80.0, "warning",
                "2026-09-04T11:55:00Z");
    }

    private AiAlertExplanationVo explanation() {
        AiAlertExplanationVo explanation = new AiAlertExplanationVo();
        explanation.setRecordId(789L);
        explanation.setSummary("CPU elevated.");
        explanation.setPossibleCauses(List.of("Batch workload"));
        explanation.setImpact(List.of("Higher latency"));
        explanation.setSuggestions(List.of("Inspect workload distribution"));
        return explanation;
    }
}
