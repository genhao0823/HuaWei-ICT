package cloide.server.module.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import cloide.server.config.AppProperties;
import cloide.server.module.ai.entity.AiHealthReportEntity;
import cloide.server.module.ai.mapper.AiHealthReportMapper;
import cloide.server.module.ai.notify.AiHealthReportNotifier;
import cloide.server.module.ai.provider.AiProvider;
import cloide.server.module.ai.vo.AiHealthReportVo;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/** 验证健康报告回看不会被主键回读前生成的 result_json 丢失数据库 ID。 */
class AiHealthReportResultJsonTests {

    @Test
    @SuppressWarnings("unchecked")
    void getShouldBackfillIdFromEntityWhenResultJsonOmitsIt() {
        AiHealthReportMapper reportMapper = mock(AiHealthReportMapper.class);
        AiHealthReportEntity entity = new AiHealthReportEntity();
        entity.setId(42L);
        entity.setResultJson("{\"summary\":\"from-result-json\",\"status\":\"succeeded\"}");
        when(reportMapper.selectById(42L)).thenReturn(entity);
        ObjectProvider<AiProvider> provider = mock(ObjectProvider.class);
        ObjectProvider<AiHealthReportNotifier> notifier = mock(ObjectProvider.class);
        AiHealthReportService service = new AiHealthReportService(provider, reportMapper, notifier,
                new AppProperties(), new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-09-11T00:00:00Z"), ZoneOffset.UTC), Runnable::run);

        AiHealthReportVo result = service.get(42L);

        assertEquals(42L, result.getId());
        assertEquals("from-result-json", result.getSummary());
    }
}
