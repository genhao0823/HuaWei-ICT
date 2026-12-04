package cloide.server.module.gateway;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 任务级实测用量与按量费用。只读调用账本与租约上冻结的单价，供任务用量 API 与 A5 签收证据共用，
 * 保证两处口径一致。费用只在全部计量 token 都有冻结单价且币种唯一时给出金额，否则如实标注原因，不估算。
 */
@Component
public class ModelUsageLedger {
    /** 费用状态：priced 已按冻结单价算出；unpriced 有 token 落在未定价租约；mixed_currency 租约币种不一；none 无计量 token。 */
    public record UsageCost(BigDecimal amount, String currency, String status) {}
    public record MeasuredUsage(String source, List<String> models, long inputTokens, long outputTokens, int calls,
            int billedRounds, UsageCost cost) {}

    static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000L);
    /** 金额保留 6 位小数：与单价精度一致，避免小额调用被舍成 0。 */
    static final int AMOUNT_SCALE = 6;

    private final JdbcTemplate jdbc;

    public ModelUsageLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record LeaseTotal(BigDecimal inputPrice, BigDecimal outputPrice, String currency, long inputTokens,
            long outputTokens) {}

    /** 未走网关或无从定位任务时的占位：与“有任务但无调用”同形，读方只需看 source。 */
    public static final MeasuredUsage NONE = new MeasuredUsage("none", List.of(), 0, 0, 0, 0,
            new UsageCost(null, null, "none"));

    /**
     * 三条汇总查询放在同一只读事务里：MySQL 可重复读下共用一个快照，避免代理并发写入时
     * 调用数、token 与费用来自不同时刻。失败调用的 token 由代理记为 0，因此费用实际只含成功与超预算调用。
     */
    @Transactional(readOnly = true)
    public MeasuredUsage measure(long projectId, String taskId) {
        var counts = jdbc.queryForMap("""
                SELECT COUNT(1) AS calls,
                       COALESCE(SUM(CASE WHEN status IN ('succeeded','budget_exhausted') THEN 1 ELSE 0 END),0) AS billed,
                       COALESCE(SUM(input_tokens),0) AS input_tokens, COALESCE(SUM(output_tokens),0) AS output_tokens
                FROM project_model_calls WHERE project_id=? AND task_id=?
                """, projectId, taskId);
        int calls = ((Number) counts.get("calls")).intValue();
        if (calls == 0) {
            return NONE;
        }
        List<String> models = jdbc.queryForList("""
                SELECT DISTINCT model FROM project_model_calls WHERE project_id=? AND task_id=? ORDER BY model
                """, String.class, projectId, taskId);
        var totals = jdbc.query("""
                SELECT l.input_price_per_million, l.output_price_per_million, l.price_currency,
                       SUM(c.input_tokens) AS input_tokens, SUM(c.output_tokens) AS output_tokens
                FROM project_model_calls c JOIN project_model_leases l ON l.lease_id=c.lease_id
                WHERE c.project_id=? AND c.task_id=?
                GROUP BY l.lease_id, l.input_price_per_million, l.output_price_per_million, l.price_currency
                """, (rs, i) -> new LeaseTotal(rs.getBigDecimal("input_price_per_million"),
                        rs.getBigDecimal("output_price_per_million"), rs.getString("price_currency"),
                        rs.getLong("input_tokens"), rs.getLong("output_tokens")), projectId, taskId);
        long input = ((Number) counts.get("input_tokens")).longValue();
        long output = ((Number) counts.get("output_tokens")).longValue();
        return new MeasuredUsage("model_gateway", List.copyOf(models), input, output, calls,
                ((Number) counts.get("billed")).intValue(), cost(totals));
    }

    private static UsageCost cost(List<LeaseTotal> totals) {
        Set<String> currencies = new LinkedHashSet<>();
        boolean unpriced = false;
        boolean metered = false;
        BigDecimal sum = BigDecimal.ZERO;
        for (var t : totals) {
            if (t.inputTokens() == 0 && t.outputTokens() == 0) {
                continue;
            }
            metered = true;
            if (t.currency() == null || t.inputPrice() == null || t.outputPrice() == null) {
                unpriced = true;
                continue;
            }
            currencies.add(t.currency());
            sum = sum.add(t.inputPrice().multiply(BigDecimal.valueOf(t.inputTokens())))
                    .add(t.outputPrice().multiply(BigDecimal.valueOf(t.outputTokens())));
        }
        if (!metered) {
            return new UsageCost(null, null, "none");
        }
        if (unpriced) {
            return new UsageCost(null, null, "unpriced");
        }
        if (currencies.size() > 1) {
            return new UsageCost(null, null, "mixed_currency");
        }
        return new UsageCost(sum.divide(MILLION, AMOUNT_SCALE, RoundingMode.HALF_UP),
                currencies.iterator().next(), "priced");
    }
}
