package cloide.server.module.auth.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import cloide.server.module.auth.entity.AuthBootstrapStateEntity;
import cloide.server.module.auth.mapper.AuthBootstrapStateMapper;
import cloide.server.security.CredentialCipher;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BootstrapTokenServiceImplTests {

    // 43 字符的最小合法令牌样例（base64url 形态，仅测试用，非真实凭据）。
    private static final String SAMPLE_TOKEN = "A7f3kP9qR2vX5mZ8bC1dE4gH6jL0nS3uW5yY2aB9cD8eF0gHh";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-16T08:00:00Z");

    @Mock
    private AuthBootstrapStateMapper authBootstrapStateMapper;

    private CredentialCipher credentialCipher;

    private AppProperties appProperties;

    private BootstrapTokenServiceImpl bootstrapTokenService;

    /**
     * 在每个测试前使用固定 256 位测试密钥与真实密码器创建待测服务。
     */
    @BeforeEach
    void setUp() {
        byte[] keyBytes = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        SecretKey secretKey = new SecretKeySpec(keyBytes, "AES");
        credentialCipher = new CredentialCipher(secretKey);
        appProperties = new AppProperties();
        bootstrapTokenService = new BootstrapTokenServiceImpl(
                authBootstrapStateMapper, credentialCipher, appProperties);
    }

    // 验证首管理员已初始化时启动装配为空操作，不写任何令牌。
    @Test
    void ensureTokenReadyShouldNoOpWhenAdminInitialized() {
        when(authBootstrapStateMapper.selectForUpdate()).thenReturn(pendingState(true, null));

        bootstrapTokenService.ensureTokenReady();

        verify(authBootstrapStateMapper, never()).saveBootstrapToken(anyString(), any());
    }

    // 验证状态行缺失（如测试上下文）时装配静默跳过。
    @Test
    void ensureTokenReadyShouldNoOpWhenStateMissing() {
        when(authBootstrapStateMapper.selectForUpdate()).thenReturn(null);

        bootstrapTokenService.ensureTokenReady();

        verify(authBootstrapStateMapper, never()).saveBootstrapToken(anyString(), any());
    }

    // 验证环境变量预置令牌长度非法时 fail-fast 阻止启动。
    @Test
    void ensureTokenReadyShouldFailFastOnShortPresetToken() {
        appProperties.getSecurity().setBootstrapToken("too-short-token");

        assertThrows(IllegalStateException.class, () -> bootstrapTokenService.ensureTokenReady());
        verify(authBootstrapStateMapper, never()).saveBootstrapToken(anyString(), any());
    }

    // 验证环境变量预置令牌被加密落库且可解密回原文。
    @Test
    void ensureTokenReadyShouldLoadPresetTokenFromEnvironment() {
        appProperties.getSecurity().setBootstrapToken(SAMPLE_TOKEN);
        when(authBootstrapStateMapper.selectForUpdate()).thenReturn(pendingState(false, null));

        bootstrapTokenService.ensureTokenReady();

        ArgumentCaptor<String> cipherCaptor = ArgumentCaptor.forClass(String.class);
        verify(authBootstrapStateMapper).saveBootstrapToken(cipherCaptor.capture(), any());
        assertTrue(cipherCaptor.getValue().startsWith("v1:"));
        assertEquals(SAMPLE_TOKEN, credentialCipher.decryptForBootstrap(cipherCaptor.getValue()));
    }

    // 验证重启且令牌未消费时仅回显横幅，不重复生成覆盖。
    @Test
    void ensureTokenReadyShouldReprintPendingTokenWithoutOverwrite() {
        String existingCipher = credentialCipher.encryptForBootstrap(SAMPLE_TOKEN);
        when(authBootstrapStateMapper.selectForUpdate()).thenReturn(pendingState(false, existingCipher));

        assertDoesNotThrow(() -> bootstrapTokenService.ensureTokenReady());

        verify(authBootstrapStateMapper, never()).saveBootstrapToken(anyString(), any());
    }

    // 验证无预置且无存量密文时自动生成 256-bit 令牌并落库。
    @Test
    void ensureTokenReadyShouldGenerateTokenWhenNoneExists() {
        when(authBootstrapStateMapper.selectForUpdate()).thenReturn(pendingState(false, null));
        when(authBootstrapStateMapper.saveBootstrapTokenIfEmpty(anyString(), any())).thenReturn(1);

        bootstrapTokenService.ensureTokenReady();

        ArgumentCaptor<String> cipherCaptor = ArgumentCaptor.forClass(String.class);
        verify(authBootstrapStateMapper).saveBootstrapTokenIfEmpty(cipherCaptor.capture(), any());
        String generated = credentialCipher.decryptForBootstrap(cipherCaptor.getValue());
        assertEquals(43, generated.length());
        verify(authBootstrapStateMapper, never()).saveBootstrapToken(anyString(), any());
    }

    // 验证状态行写入被并发初始化抢占（返回 0）时装配不报错。
    @Test
    void ensureTokenReadyShouldTolerateConcurrentInitializationOnSave() {
        appProperties.getSecurity().setBootstrapToken(SAMPLE_TOKEN);
        when(authBootstrapStateMapper.selectForUpdate()).thenReturn(pendingState(false, null));
        when(authBootstrapStateMapper.saveBootstrapToken(anyString(), any())).thenReturn(0);

        assertDoesNotThrow(() -> bootstrapTokenService.ensureTokenReady());
    }

    // 条件写入返回 0 时必须重读并展示胜出的既有密文，而不是把本实例落选令牌继续打印出去。
    @Test
    void ensureTokenReadyShouldReprintWinningCipherWhenConditionalSaveLoses() {
        String winningCipher = credentialCipher.encryptForBootstrap(SAMPLE_TOKEN);
        when(authBootstrapStateMapper.selectForUpdate()).thenReturn(
                pendingState(false, null), pendingState(false, winningCipher));
        when(authBootstrapStateMapper.saveBootstrapTokenIfEmpty(anyString(), any())).thenReturn(0);

        assertDoesNotThrow(() -> bootstrapTokenService.ensureTokenReady());

        verify(authBootstrapStateMapper, times(2)).selectForUpdate();
        verify(authBootstrapStateMapper).saveBootstrapTokenIfEmpty(anyString(), any());
        verify(authBootstrapStateMapper, never()).saveBootstrapToken(anyString(), any());
    }

    // 开启 TTL 后重启遇到过期自动令牌，应覆盖旧密文、按注入时钟刷新生成时间并重新签发。
    @Test
    void ensureTokenReadyShouldRotateExpiredAutomaticToken() {
        useFixedClock();
        appProperties.getSecurity().setBootstrapTokenTtlHours(2);
        String expiredCipher = credentialCipher.encryptForBootstrap(SAMPLE_TOKEN);
        AuthBootstrapStateEntity state = pendingState(false, expiredCipher);
        state.setBootstrapTokenGeneratedAt(LocalDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC).minusHours(3));
        when(authBootstrapStateMapper.selectForUpdate()).thenReturn(state);
        when(authBootstrapStateMapper.saveBootstrapToken(anyString(), any())).thenReturn(1);

        bootstrapTokenService.ensureTokenReady();

        ArgumentCaptor<String> cipherCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<LocalDateTime> generatedAtCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(authBootstrapStateMapper).saveBootstrapToken(
                cipherCaptor.capture(), generatedAtCaptor.capture());
        assertNotEquals(expiredCipher, cipherCaptor.getValue());
        assertEquals(43, credentialCipher.decryptForBootstrap(cipherCaptor.getValue()).length());
        assertEquals(LocalDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC), generatedAtCaptor.getValue());
        verify(authBootstrapStateMapper, never()).saveBootstrapTokenIfEmpty(anyString(), any());
    }

    // 验证候选令牌为空时返回 40310。
    @Test
    void verifyAgainstShouldThrowRequiredWhenCandidateBlank() {
        AuthBootstrapStateEntity state = pendingState(false,
                credentialCipher.encryptForBootstrap(SAMPLE_TOKEN));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bootstrapTokenService.verifyAgainst(state, null));

        assertEquals(ErrorCode.AUTH_BOOTSTRAP_REQUIRED, exception.getErrorCode());
    }

    // 验证状态行无密文（服务端未签发）时按 40311 fail-closed 拒绝。
    @Test
    void verifyAgainstShouldThrowInvalidWhenCipherMissing() {
        AuthBootstrapStateEntity state = pendingState(false, null);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bootstrapTokenService.verifyAgainst(state, SAMPLE_TOKEN));

        assertEquals(ErrorCode.AUTH_BOOTSTRAP_TOKEN_INVALID, exception.getErrorCode());
    }

    // 验证候选令牌与签发值不匹配时返回 40311。
    @Test
    void verifyAgainstShouldThrowInvalidOnMismatch() {
        AuthBootstrapStateEntity state = pendingState(false,
                credentialCipher.encryptForBootstrap(SAMPLE_TOKEN));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bootstrapTokenService.verifyAgainst(state, "B".repeat(43)));

        assertEquals(ErrorCode.AUTH_BOOTSTRAP_TOKEN_INVALID, exception.getErrorCode());
    }

    // 验证候选令牌与签发值一致时校验通过。
    @Test
    void verifyAgainstShouldPassOnMatch() {
        AuthBootstrapStateEntity state = pendingState(false,
                credentialCipher.encryptForBootstrap(SAMPLE_TOKEN));

        assertDoesNotThrow(() -> bootstrapTokenService.verifyAgainst(state, SAMPLE_TOKEN));
    }

    // 自动令牌超过配置 TTL 后按既有 40311 拒绝，不泄露令牌是否曾经匹配。
    @Test
    void verifyAgainstShouldRejectExpiredAutomaticToken() {
        useFixedClock();
        appProperties.getSecurity().setBootstrapTokenTtlHours(1);
        AuthBootstrapStateEntity state = pendingState(false,
                credentialCipher.encryptForBootstrap(SAMPLE_TOKEN));
        state.setBootstrapTokenGeneratedAt(LocalDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC).minusHours(2));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bootstrapTokenService.verifyAgainst(state, SAMPLE_TOKEN));

        assertEquals(ErrorCode.AUTH_BOOTSTRAP_TOKEN_INVALID, exception.getErrorCode());
    }

    // TTL 默认 0，历史长期未消费令牌仍应保持原来的不过期行为。
    @Test
    void verifyAgainstShouldKeepTokenValidWhenTtlDisabled() {
        useFixedClock();
        AuthBootstrapStateEntity state = pendingState(false,
                credentialCipher.encryptForBootstrap(SAMPLE_TOKEN));
        state.setBootstrapTokenGeneratedAt(LocalDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC).minusDays(365));

        assertDoesNotThrow(() -> bootstrapTokenService.verifyAgainst(state, SAMPLE_TOKEN));
    }

    // 显式预置令牌由部署者控制，不受自动令牌 TTL 影响。
    @Test
    void verifyAgainstShouldNotApplyAutomaticTtlToPresetToken() {
        useFixedClock();
        appProperties.getSecurity().setBootstrapToken(SAMPLE_TOKEN);
        appProperties.getSecurity().setBootstrapTokenTtlHours(1);
        AuthBootstrapStateEntity state = pendingState(false,
                credentialCipher.encryptForBootstrap(SAMPLE_TOKEN));
        state.setBootstrapTokenGeneratedAt(LocalDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC).minusDays(1));

        assertDoesNotThrow(() -> bootstrapTokenService.verifyAgainst(state, SAMPLE_TOKEN));
    }

    // 开启 TTL 后无法取得生成时间的旧密文按异常态拒绝，避免绕过有效期。
    @Test
    void verifyAgainstShouldRejectAutomaticTokenWithoutGeneratedAtWhenTtlEnabled() {
        appProperties.getSecurity().setBootstrapTokenTtlHours(1);
        AuthBootstrapStateEntity state = pendingState(false,
                credentialCipher.encryptForBootstrap(SAMPLE_TOKEN));
        state.setBootstrapTokenGeneratedAt(null);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bootstrapTokenService.verifyAgainst(state, SAMPLE_TOKEN));

        assertEquals(ErrorCode.AUTH_BOOTSTRAP_TOKEN_INVALID, exception.getErrorCode());
    }

    // 验证 bootstrap 上下文与服务器上下文密文互不通用（AAD 隔离）。
    @Test
    void bootstrapCipherShouldBeIsolatedFromServerContext() {
        String bootstrapCipher = credentialCipher.encryptForBootstrap(SAMPLE_TOKEN);

        assertThrows(IllegalStateException.class,
                () -> credentialCipher.decrypt(42L, "ssh_password", bootstrapCipher));
    }

    // 创建待初始化（或已初始化）状态行测试数据。
    private AuthBootstrapStateEntity pendingState(boolean adminInitialized, String cipher) {
        AuthBootstrapStateEntity state = new AuthBootstrapStateEntity();
        state.setId(1L);
        state.setAdminInitialized(adminInitialized);
        state.setBootstrapTokenCipher(cipher);
        state.setBootstrapTokenGeneratedAt(cipher == null ? null : LocalDateTime.now());
        return state;
    }

    /** 用固定 UTC 时钟替换待测服务，保证过期与轮换用例不依赖真实墙钟。 */
    private void useFixedClock() {
        bootstrapTokenService = new BootstrapTokenServiceImpl(
                authBootstrapStateMapper, credentialCipher, appProperties,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }
}
