package cloide.server.security;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * 企业凭据加密使用的多版本 AES-256-GCM 密钥环。
 *
 * <p>活动密钥用于加密所有新密文；历史旧密钥仅用于解密存量旧密文。密钥材料只在
 * 本类内部持有，外部只能通过 {@link #findKey(String)} 按已知 keyId 取用，
 * {@link #previousKeyIds()} 只暴露版本标识。</p>
 */
public final class CredentialKeyRing {

    /** keyId 格式：小写字母开头，后续最多 15 位小写字母、数字、下划线或连字符。 */
    public static final Pattern KEY_ID_PATTERN = Pattern.compile("^[a-z][a-z0-9_-]{0,15}$");

    private static final int AES_256_KEY_BYTES = 32;

    private static final String AES_ALGORITHM = "AES";

    private final String activeKeyId;

    private final SecretKey activeKey;

    private final Map<String, SecretKey> keys;

    private final List<String> previousKeyIds;

    /**
     * 从配置字符串构建密钥环；活动密钥和全部历史旧密钥在启动阶段严格校验，失败即抛异常拒绝启动。
     *
     * @param activeKeyId 活动密钥 ID
     * @param activeKeyBase64 活动密钥 Base64（解码后必须为 32 字节）
     * @param previousKeysBase64 历史旧密钥映射（keyId -> Base64 32 字节密钥），可为空
     */
    public CredentialKeyRing(String activeKeyId, String activeKeyBase64,
            Map<String, String> previousKeysBase64) {
        validateKeyId(activeKeyId);
        Map<String, SecretKey> allKeys = new LinkedHashMap<>();
        allKeys.put(activeKeyId, decodeKey(activeKeyBase64));
        List<String> previousIds = new ArrayList<>();
        if (previousKeysBase64 != null) {
            for (Map.Entry<String, String> entry : previousKeysBase64.entrySet()) {
                String keyId = entry.getKey();
                validateKeyId(keyId);
                if (activeKeyId.equals(keyId)) {
                    throw new IllegalStateException(
                            "AES-GCM previous keys must not contain the active key ID");
                }
                allKeys.put(keyId, decodeKey(entry.getValue()));
                previousIds.add(keyId);
            }
        }
        previousIds.sort(String::compareTo);
        this.activeKeyId = activeKeyId;
        this.keys = Collections.unmodifiableMap(new LinkedHashMap<>(allKeys));
        this.activeKey = this.keys.get(activeKeyId);
        this.previousKeyIds = List.copyOf(previousIds);
    }

    private CredentialKeyRing(String activeKeyId, SecretKey activeKey) {
        this.activeKeyId = activeKeyId;
        this.activeKey = activeKey;
        this.keys = Collections.unmodifiableMap(new LinkedHashMap<>(Map.of(activeKeyId, activeKey)));
        this.previousKeyIds = List.of();
    }

    /**
     * 构造只含单个活动密钥的密钥环，供既有单密钥构造器与测试兼容使用。
     *
     * @param keyId 密钥 ID
     * @param key AES-256 密钥
     * @return 单密钥密钥环
     */
    public static CredentialKeyRing single(String keyId, SecretKey key) {
        validateKeyId(keyId);
        if (key == null) {
            throw new IllegalStateException("AES-GCM key must not be null");
        }
        if (!AES_ALGORITHM.equalsIgnoreCase(key.getAlgorithm())) {
            throw new IllegalStateException("AES-GCM key must use AES algorithm");
        }
        byte[] encoded = key.getEncoded();
        if (encoded == null || encoded.length != AES_256_KEY_BYTES) {
            throw new IllegalStateException("AES-GCM key must decode to exactly 32 bytes");
        }
        return new CredentialKeyRing(keyId, key);
    }

    /**
     * 获取当前用于加密新密文的活动密钥 ID。
     *
     * @return 活动密钥 ID
     */
    public String activeKeyId() {
        return activeKeyId;
    }

    /**
     * 获取活动密钥。
     *
     * @return 活动 AES-256 密钥
     */
    public SecretKey activeKey() {
        return activeKey;
    }

    /**
     * 按 keyId 查找密钥，未知或非法格式的 keyId 返回空。
     *
     * @param keyId 密钥 ID
     * @return 匹配的密钥
     */
    public Optional<SecretKey> findKey(String keyId) {
        return keyId == null ? Optional.empty() : Optional.ofNullable(keys.get(keyId));
    }

    /**
     * 获取按字母排序的不可变历史旧密钥 ID 列表。
     *
     * @return 历史旧密钥 ID 列表
     */
    public List<String> previousKeyIds() {
        return previousKeyIds;
    }

    private static void validateKeyId(String keyId) {
        if (keyId == null || !KEY_ID_PATTERN.matcher(keyId).matches()) {
            throw new IllegalStateException(
                    "AES-GCM key ID must match ^[a-z][a-z0-9_-]{0,15}$");
        }
    }

    private static SecretKey decodeKey(String base64) {
        if (base64 == null || base64.isBlank()) {
            throw new IllegalStateException("AES-GCM key must be valid Base64");
        }
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(base64.getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("AES-GCM key must be valid Base64", exception);
        }
        if (keyBytes.length != AES_256_KEY_BYTES) {
            throw new IllegalStateException("AES-GCM key must decode to exactly 32 bytes");
        }
        return new SecretKeySpec(keyBytes, AES_ALGORITHM);
    }
}
