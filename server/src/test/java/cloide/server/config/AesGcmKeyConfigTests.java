package cloide.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.security.CredentialKeyRing;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;

/**
 * 验证 AES-GCM Base64 密钥格式和严格的 256 位长度要求。
 */
class AesGcmKeyConfigTests {

    private static final String VALID_AES_GCM_KEY =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    private static final String VALID_OTHER_AES_GCM_KEY = Base64.getEncoder().encodeToString(
            "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8));

    private final AesGcmKeyConfig aesGcmKeyConfig = new AesGcmKeyConfig();

    /**
     * 验证解码后严格等于 32 字节的配置可以创建 AES 密钥。
     */
    @Test
    void validBase64KeyShouldCreateAesKey() {
        SecretKey secretKey = aesGcmKeyConfig.aesGcmKey(properties(VALID_AES_GCM_KEY));

        assertEquals("AES", secretKey.getAlgorithm());
        assertEquals(32, secretKey.getEncoded().length);
    }

    /**
     * 验证非法 Base64 配置导致密钥初始化失败。
     */
    @Test
    void invalidBase64KeyShouldFail() {
        assertThrows(
                IllegalStateException.class,
                () -> aesGcmKeyConfig.aesGcmKey(properties("not-valid-base64%%%")));
    }

    /**
     * 验证解码后不是 32 字节的 AES 密钥被拒绝。
     */
    @Test
    void keyWithInvalidLengthShouldFail() {
        assertThrows(
                IllegalStateException.class,
                () -> aesGcmKeyConfig.aesGcmKey(properties("c2hvcnQ=")));
    }

    /** 验证密钥环暴露活动密钥、按字母排序的不可变历史 keyId 列表且不泄漏密钥材料。 */
    @Test
    void validKeyRingShouldExposeActiveAndSortedPreviousKeyIds() {
        AppProperties properties = keyRingProperties("v2", VALID_OTHER_AES_GCM_KEY,
                Map.of("v1", VALID_AES_GCM_KEY, "legacy", VALID_AES_GCM_KEY));

        CredentialKeyRing ring = aesGcmKeyConfig.credentialKeyRing(properties);

        assertEquals("v2", ring.activeKeyId());
        assertEquals(List.of("legacy", "v1"), ring.previousKeyIds());
        assertThrows(UnsupportedOperationException.class, () -> ring.previousKeyIds().add("v3"));
        assertTrue(ring.findKey("v1").isPresent());
        assertTrue(ring.findKey("missing").isEmpty());
        assertEquals(32, ring.activeKey().getEncoded().length);
    }

    /** 验证 previousKeys 包含与 activeKeyId 相同的 keyId 时启动期 fail-fast。 */
    @Test
    void duplicateActiveKeyIdInPreviousKeysShouldFailFast() {
        AppProperties properties = keyRingProperties("v2", VALID_OTHER_AES_GCM_KEY,
                Map.of("v2", VALID_OTHER_AES_GCM_KEY));

        assertThrows(IllegalStateException.class,
                () -> aesGcmKeyConfig.credentialKeyRing(properties));
    }

    /** 验证非法 keyId（大小写、首字符、长度、字符集）在活动或历史位置均 fail-fast。 */
    @Test
    void invalidKeyIdsShouldFailFast() {
        for (String invalid : List.of("", "V1", "1v", "bad key", "a".repeat(17))) {
            AppProperties activeProperties = keyRingProperties(invalid, VALID_AES_GCM_KEY, Map.of());
            assertThrows(IllegalStateException.class,
                    () -> aesGcmKeyConfig.credentialKeyRing(activeProperties));

            AppProperties previousProperties = keyRingProperties("v2", VALID_OTHER_AES_GCM_KEY,
                    Map.of(invalid, VALID_AES_GCM_KEY));
            assertThrows(IllegalStateException.class,
                    () -> aesGcmKeyConfig.credentialKeyRing(previousProperties));
        }
    }

    /** 验证历史密钥或活动密钥 Base64 非法、长度不等于 32 字节时密钥环 fail-fast。 */
    @Test
    void invalidKeyMaterialLengthOrBase64ShouldFailFast() {
        for (String invalidKey : List.of("not-valid-base64%%%", "c2hvcnQ=", " ")) {
            AppProperties previousProperties = keyRingProperties("v2", VALID_OTHER_AES_GCM_KEY,
                    Map.of("v1", invalidKey));
            assertThrows(IllegalStateException.class,
                    () -> aesGcmKeyConfig.credentialKeyRing(previousProperties));

            AppProperties activeProperties = keyRingProperties("v2", invalidKey, Map.of());
            assertThrows(IllegalStateException.class,
                    () -> aesGcmKeyConfig.credentialKeyRing(activeProperties));
        }
    }

    /**
     * 创建包含 AES-GCM 测试密钥的应用配置。
     *
     * @param aesGcmKey Base64 AES-GCM 测试密钥
     * @return 应用配置
     */
    private AppProperties properties(String aesGcmKey) {
        AppProperties properties = new AppProperties();
        properties.getSecurity().setAesGcmKey(aesGcmKey);
        return properties;
    }

    private AppProperties keyRingProperties(String activeKeyId, String activeKey,
            Map<String, String> previousKeys) {
        AppProperties properties = properties(activeKey);
        properties.getSecurity().setAesGcmKeyId(activeKeyId);
        properties.getSecurity().setAesGcmPreviousKeys(new LinkedHashMap<>(previousKeys));
        return properties;
    }
}
