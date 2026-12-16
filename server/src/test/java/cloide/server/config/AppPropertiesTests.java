package cloide.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 验证应用配置的 Bean Validation 规则与安全、清理、AI 默认值。
 */
class AppPropertiesTests {

    private static final String VALID_TEST_SECRET =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    private static final String VALID_AES_GCM_KEY =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    private Validator validator;

    /**
     * 在每个测试前创建 Jakarta Validation 校验器。
     */
    @BeforeEach
    void setUp() {
        validator = Validation.buildDefaultValidatorFactory().getValidator();
    }

    /**
     * 验证空 JWT 密钥不能通过配置校验。
     */
    @Test
    void blankJwtSecretShouldFailValidation() {
        AppProperties properties = properties("", 24);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /**
     * 验证非正数 JWT 有效期不能通过配置校验。
     */
    @Test
    void nonPositiveJwtExpirationShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /**
     * 验证合法 JWT 配置可以通过基础配置校验。
     */
    @Test
    void validJwtConfigurationShouldPassValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);

        assertTrue(validator.validate(properties).isEmpty());
    }

    /**
     * 验证空 AES-GCM 密钥不能通过启动配置校验。
     */
    @Test
    void blankAesGcmKeyShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getSecurity().setAesGcmKey(" ");

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证非正数 SSH 连接超时不能通过配置校验。 */
    @Test
    void nonPositiveSshConnectTimeoutShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getSsh().setConnectTimeoutSeconds(0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证空 SSH 端口白名单不能通过配置校验。 */
    @Test
    void emptySshAllowedPortsShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getSsh().setAllowedPorts(java.util.List.of());

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证非正 Metrics 保留天数不能通过配置校验。 */
    @Test
    void nonPositiveMetricsRetentionDaysShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getMetrics().setRetentionDays(0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证非正 Metrics 清理批次大小不能通过配置校验。 */
    @Test
    void nonPositiveMetricsCleanupBatchSizeShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getMetrics().setCleanupBatchSize(0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证非正 Metrics 单轮批次数不能通过配置校验。 */
    @Test
    void nonPositiveMetricsCleanupMaxBatchesShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getMetrics().setCleanupMaxBatchesPerRun(0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** Metrics 与 ingestion 清理默认每小时错峰执行，单轮删除预算保持有界。 */
    @Test
    void metricsCleanupShouldHaveHourlyStaggeredDefaults() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);

        assertEquals("0 15 * * * ?", properties.getMetrics().getCleanupCron());
        assertEquals("0 30 * * * ?", properties.getMetrics().getIngestionCleanupCron());
        assertEquals(1000, properties.getMetrics().getCleanupBatchSize());
        assertEquals(100, properties.getMetrics().getCleanupMaxBatchesPerRun());
        assertEquals(1000, properties.getMetrics().getIngestionCleanupBatchSize());
        assertEquals(100, properties.getMetrics().getIngestionCleanupMaxBatchesPerRun());
    }

    /** Metrics 单轮批次数允许配置到新的 5000 上限。 */
    @Test
    void metricsCleanupMaxBatchesShouldAcceptFiveThousand() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getMetrics().setCleanupMaxBatchesPerRun(5000);
        properties.getMetrics().setIngestionCleanupMaxBatchesPerRun(5000);

        assertTrue(validator.validate(properties).isEmpty());
    }

    /** Metrics 单轮批次数超过 5000 时启动校验失败。 */
    @Test
    void tooLargeMetricsCleanupMaxBatchesShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getMetrics().setCleanupMaxBatchesPerRun(5001);

        assertViolation(properties, "metrics.cleanupMaxBatchesPerRun");
    }

    /** ingestion 单轮批次数必须为正且不能超过 5000。 */
    @Test
    void invalidIngestionCleanupMaxBatchesShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getMetrics().setIngestionCleanupMaxBatchesPerRun(0);
        assertViolation(properties, "metrics.ingestionCleanupMaxBatchesPerRun");

        properties.getMetrics().setIngestionCleanupMaxBatchesPerRun(5001);
        assertViolation(properties, "metrics.ingestionCleanupMaxBatchesPerRun");
    }

    /** 初始化令牌 TTL 默认为 0，保持未配置时的兼容行为。 */
    @Test
    void bootstrapTokenTtlHoursShouldDefaultToZero() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);

        assertEquals(0, properties.getSecurity().getBootstrapTokenTtlHours());
        assertTrue(validator.validate(properties).isEmpty());
    }

    /** 初始化令牌 TTL 接受 0 与 8760 小时两个边界。 */
    @Test
    void bootstrapTokenTtlHoursShouldAcceptBoundaries() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getSecurity().setBootstrapTokenTtlHours(0);
        assertTrue(validator.validate(properties).isEmpty());

        properties.getSecurity().setBootstrapTokenTtlHours(8760);
        assertTrue(validator.validate(properties).isEmpty());
    }

    /** 初始化令牌 TTL 不能为负数。 */
    @Test
    void negativeBootstrapTokenTtlHoursShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getSecurity().setBootstrapTokenTtlHours(-1);

        assertViolation(properties, "security.bootstrapTokenTtlHours");
    }

    /** 初始化令牌 TTL 不能超过 8760 小时。 */
    @Test
    void tooLargeBootstrapTokenTtlHoursShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getSecurity().setBootstrapTokenTtlHours(8761);

        assertViolation(properties, "security.bootstrapTokenTtlHours");
    }

    /** 验证终端清理调度配置的默认值。 */
    @Test
    void terminalCleanupConfigurationShouldHaveHourlyDefault() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);

        assertEquals("0 0 * * * ?", properties.getTerminal().getCleanupCron());
    }

    @Test
    void nonPositiveTerminalInputRateShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getTerminal().setInputRatePerMinute(0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证非正终端输出字节速率不能通过配置校验。 */
    @Test
    void nonPositiveTerminalOutputRateShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getTerminal().setOutputRateBytesPerSecond(0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证终端输出突发容量必须容纳协议允许的最大单帧。 */
    @Test
    void terminalOutputBurstBelowProtocolMaximumShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getTerminal().setOutputBurstBytes(16 * 1024 - 1);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证非正 Monitor 发送时限不能通过配置校验。 */
    @Test
    void nonPositiveMonitorSendTimeLimitShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getTerminal().setMonitorSendTimeLimitMillis(0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 验证过小 Monitor 缓冲不能通过配置校验。 */
    @Test
    void tooSmallMonitorBufferShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getTerminal().setMonitorBufferSizeBytes(1023);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 后端审计 #24：Agent 配置段加 @Valid 后，默认值必须全部满足约束。 */
    @Test
    void defaultAgentConfigurationShouldPassValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);

        assertTrue(validator.validate(properties).isEmpty());
    }

    /** Source Sync 默认每分钟 60 条，短时突发额度为 20 条。 */
    @Test
    void sourceSyncRateAndBurstShouldHaveDefaults() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);

        assertEquals(60, properties.getAgent().getSourceSyncRatePerMinute());
        assertEquals(20, properties.getAgent().getSourceSyncBurst());
        assertTrue(validator.validate(properties).isEmpty());
    }

    /** Source Sync 频率和突发额度可以独立设置自定义值。 */
    @Test
    void sourceSyncRateAndBurstShouldAcceptCustomValues() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAgent().setSourceSyncRatePerMinute(120);
        properties.getAgent().setSourceSyncBurst(40);

        assertEquals(120, properties.getAgent().getSourceSyncRatePerMinute());
        assertEquals(40, properties.getAgent().getSourceSyncBurst());
        assertTrue(validator.validate(properties).isEmpty());
    }

    /** Source Sync 频率和突发额度接受 1 与 10000 两个边界值。 */
    @Test
    void sourceSyncRateAndBurstShouldAcceptBoundaries() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAgent().setSourceSyncRatePerMinute(1);
        properties.getAgent().setSourceSyncBurst(1);
        assertTrue(validator.validate(properties).isEmpty());

        properties.getAgent().setSourceSyncRatePerMinute(10000);
        properties.getAgent().setSourceSyncBurst(10000);
        assertTrue(validator.validate(properties).isEmpty());
    }

    /** Source Sync 频率和突发额度低于下限或高于上限时均拒绝启动。 */
    @Test
    void invalidSourceSyncRateAndBurstShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAgent().setSourceSyncRatePerMinute(0);
        assertViolation(properties, "agent.sourceSyncRatePerMinute");

        properties.getAgent().setSourceSyncRatePerMinute(60);
        properties.getAgent().setSourceSyncBurst(0);
        assertViolation(properties, "agent.sourceSyncBurst");

        properties.getAgent().setSourceSyncBurst(20);
        properties.getAgent().setSourceSyncRatePerMinute(10001);
        assertViolation(properties, "agent.sourceSyncRatePerMinute");

        properties.getAgent().setSourceSyncRatePerMinute(60);
        properties.getAgent().setSourceSyncBurst(10001);
        assertViolation(properties, "agent.sourceSyncBurst");
    }

    /** 后端审计 #24：连接数上限为 0 不能通过配置校验。 */
    @Test
    void nonPositiveAgentMaxConnectionsShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAgent().setMaxConnections(0);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 后端审计 #24：负数心跳超时不能通过配置校验。 */
    @Test
    void negativeAgentHeartbeatTimeoutShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAgent().setHeartbeatTimeoutSeconds(-1);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 后端审计 #24：超过上限的令牌宽限期不能通过配置校验。 */
    @Test
    void tooLargeAgentTokenGraceShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAgent().setTokenGraceSeconds(86401);

        assertFalse(validator.validate(properties).isEmpty());
    }

    /** 后端审计 #24：违规项的提示指明是哪个 Agent 配置项。 */
    @Test
    void agentViolationShouldNameTheProperty() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAgent().setMaxUnauthenticatedConnections(0);

        var violations = validator.validate(properties);

        assertTrue(violations.stream().anyMatch(violation -> violation.getPropertyPath().toString().equals("agent.maxUnauthenticatedConnections")
                && violation.getMessage().equals("Agent unauthenticated connection limit must be at least one")));
    }

    /** AI 关闭时，全局 Provider 的半配置和 URL 不影响个人 Provider 配置校验。 */
    @Test
    void disabledAiShouldAllowIncompleteGlobalProviderConfiguration() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAi().setEnabled(false);
        properties.getAi().setBaseUrl("http://model.example.test/v1");

        assertTrue(validator.validate(properties).isEmpty());
    }

    /** AI 开启但全局 Provider 三项全空时可通过校验，供个人 Provider 或降级流程使用。 */
    @Test
    void enabledAiWithEmptyGlobalProviderShouldPassValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAi().setEnabled(true);

        assertTrue(validator.validate(properties).isEmpty());
    }

    /** 仅配置 baseUrl 属于半配置，启动校验必须拒绝。 */
    @Test
    void enabledAiWithOnlyGlobalBaseUrlShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAi().setEnabled(true);
        properties.getAi().setBaseUrl("https://model.example.test/v1");

        assertViolation(properties, "ai.globalProviderConfigConsistent");
    }

    /** 仅配置 apiKey 属于半配置，启动校验必须拒绝。 */
    @Test
    void enabledAiWithOnlyGlobalApiKeyShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAi().setEnabled(true);
        properties.getAi().setApiKey("test-api-key");

        assertViolation(properties, "ai.globalProviderConfigConsistent");
    }

    /** 仅配置 model 属于半配置，启动校验必须拒绝。 */
    @Test
    void enabledAiWithOnlyGlobalModelShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAi().setEnabled(true);
        properties.getAi().setModel("test-model");

        assertViolation(properties, "ai.globalProviderConfigConsistent");
    }

    /** 全局 Provider 的 baseUrl 与 model 已配置但 apiKey 缺失时仍是半配置。 */
    @Test
    void enabledAiWithMissingGlobalApiKeyShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        properties.getAi().setEnabled(true);
        properties.getAi().setBaseUrl("https://model.example.test/v1");
        properties.getAi().setModel("test-model");

        assertViolation(properties, "ai.globalProviderConfigConsistent");
    }

    /** 未显式允许不安全 HTTP 时，即使三项齐全也拒绝明文端点。 */
    @Test
    void enabledAiWithHttpGlobalProviderShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        configureGlobalProvider(properties, "http://model.example.test/v1");

        assertViolation(properties, "ai.globalProviderBaseUrlSchemeValid");
    }

    /** 显式允许不安全 HTTP 后，完整 HTTP 全局 Provider 配置通过校验。 */
    @Test
    void enabledAiWithHttpGlobalProviderShouldPassWhenExplicitlyAllowed() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        configureGlobalProvider(properties, "http://model.example.test/v1");
        properties.getAi().setAllowInsecureHttp(true);

        assertTrue(validator.validate(properties).isEmpty());
    }

    /** 完整的 HTTPS 全局 Provider 配置通过校验。 */
    @Test
    void enabledAiWithCompleteHttpsGlobalProviderShouldPassValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        configureGlobalProvider(properties, "https://model.example.test/v1");

        assertTrue(validator.validate(properties).isEmpty());
    }

    /** 非 openai-compatible 的全局 Provider 在启动校验阶段拒绝。 */
    @Test
    void enabledAiWithUnsupportedGlobalProviderShouldFailValidation() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        configureGlobalProvider(properties, "https://model.example.test/v1");
        properties.getAi().setProvider("unsupported");

        assertViolation(properties, "ai.globalProviderBaseUrlSchemeValid");
    }

    /** 不安全 HTTP 开关不能放宽到 FTP 等其他 scheme。 */
    @Test
    void enabledAiWithFtpGlobalProviderShouldFailEvenWhenInsecureAllowed() {
        AppProperties properties = properties(VALID_TEST_SECRET, 24);
        configureGlobalProvider(properties, "ftp://model.example.test/v1");
        properties.getAi().setAllowInsecureHttp(true);

        assertViolation(properties, "ai.globalProviderBaseUrlSchemeValid");
    }

    /**
     * 创建测试所需的应用配置。
     *
     * @param secret JWT 测试密钥
     * @param expireHours JWT 有效小时数
     * @return 应用配置
     */
    private AppProperties properties(String secret, int expireHours) {
        AppProperties properties = new AppProperties();
        properties.getJwt().setSecret(secret);
        properties.getJwt().setExpireHours(expireHours);
        properties.getSecurity().setAesGcmKey(VALID_AES_GCM_KEY);
        return properties;
    }

    /** 配置完整的全局 Provider，具体 endpoint scheme 由各用例指定。 */
    private void configureGlobalProvider(AppProperties properties, String baseUrl) {
        properties.getAi().setEnabled(true);
        properties.getAi().setBaseUrl(baseUrl);
        properties.getAi().setApiKey("test-api-key");
        properties.getAi().setModel("test-model");
    }

    /** 断言指定嵌套属性发生 Bean Validation 违规，避免被其他默认配置问题掩盖。 */
    private void assertViolation(AppProperties properties, String propertyPath) {
        assertTrue(validator.validate(properties).stream()
                        .anyMatch(violation -> propertyPath.equals(violation.getPropertyPath().toString())),
                () -> "Expected validation violation at " + propertyPath);
    }
}
