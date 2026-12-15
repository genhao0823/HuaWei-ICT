package cloide.server.security;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 使用 AES-256-GCM 和服务器凭据上下文加密、解密敏感凭据。
 *
 * <p>密文信封格式为 {@code <keyId>:<base64(iv || ciphertext || tag)>}。加密始终使用
 * 密钥环中的活动密钥；解密按信封前缀选择活动或历史旧密钥，并对全部五条解密路径执行
 * 统一的严格前缀校验。</p>
 */
@Component
public class CredentialCipher {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private static final String AAD_TEMPLATE = "cloide:server:%d:credential:%s";

    /** 用户维度 AAD 模板：与服务器维度隔离，密文只能在其归属用户的 AI 场景下解密。 */
    private static final String USER_AAD_TEMPLATE = "cloide:user:%d:credential:%s";

    /** 用户维度当前唯一支持的凭据类型：管理员个人 AI 服务商 API Key。 */
    private static final String USER_CREDENTIAL_TYPE_AI_API_KEY = "ai_api_key";

    /** 项目维度 AAD：与用户/服务器/初始化令牌隔离，密文只能在其所属项目的编码网关场景下解密。 */
    private static final String PROJECT_AAD_TEMPLATE = "cloide:project:%d:credential:%s";

    /** 项目维度当前唯一支持的凭据类型：编码模型上游 API Key。 */
    private static final String PROJECT_CREDENTIAL_TYPE_MODEL_API_KEY = "model_api_key";

    /**
     * 系统维度固定 AAD：首管理员一次性初始化令牌（批次 8）。
     * 与服务器/用户维度严格隔离——同一密文换上下文均无法解密；
     * 初始化令牌是单行全局凭据，因此 AAD 不绑定任何可变 ID。
     */
    private static final String BOOTSTRAP_AAD = "cloide:bootstrap:token:v1";

    private static final int IV_BYTES = 12;

    private static final int TAG_BITS = 128;

    private static final Set<String> SUPPORTED_CREDENTIAL_TYPES = Set.of(
            "ssh_password", "ssh_private_key", "ssh_private_key_passphrase");

    private final CredentialKeyRing keyRing;

    private final SecureRandom secureRandom;

    /**
     * 使用指定 AES 密钥创建只含 v1 的兼容凭据密码器。
     *
     * @param secretKey AES-256-GCM 密钥
     */
    public CredentialCipher(
            // 按 Bean 名称选择 AES-GCM 密钥，避免误注入同为 SecretKey 的 JWT 签名密钥。
            @Qualifier("aesGcmKey") SecretKey secretKey) {
        this(CredentialKeyRing.single("v1", secretKey));
    }

    /**
     * 使用多版本密钥环创建凭据密码器。
     *
     * @param keyRing 已校验的凭据密钥环
     */
    @Autowired
    public CredentialCipher(CredentialKeyRing keyRing) {
        if (keyRing == null) {
            throw new IllegalArgumentException("Credential key ring must not be null");
        }
        this.keyRing = keyRing;
        this.secureRandom = new SecureRandom();
    }

    /**
     * 获取当前用于加密新密文的活动密钥 ID。
     *
     * @return 活动密钥 ID
     */
    public String activeKeyId() {
        return keyRing.activeKeyId();
    }

    /**
     * 获取按字母排序的不可变历史旧密钥 ID 列表（绝不包含密钥材料）。
     *
     * @return 历史旧密钥 ID 列表
     */
    public List<String> previousKeyIds() {
        return keyRing.previousKeyIds();
    }

    /**
     * 判断非空密文信封是否尚未使用当前活动密钥加密。
     *
     * @param envelope 密文信封
     * @return 非空白且不以 {@code activeKeyId:} 开头时返回 true
     */
    public boolean needsReencryption(String envelope) {
        return envelope != null && !envelope.isBlank()
                && !envelope.startsWith(keyRing.activeKeyId() + ":");
    }

    /**
     * 使用随机 IV 和服务器凭据上下文加密明文，并生成活动密钥信封。
     *
     * @param serverId 正数服务器 ID
     * @param credentialType 凭据类型
     * @param plaintext 非空凭据明文
     * @return 信封格式密文
     */
    public String encrypt(Long serverId, String credentialType, String plaintext) {
        validateContext(serverId, credentialType);
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("Credential plaintext must not be blank");
        }
        return encryptWithAad(AAD_TEMPLATE.formatted(serverId, credentialType), plaintext);
    }

    /**
     * 校验严格信封前缀和服务器凭据上下文后解密密文。
     *
     * @param serverId 正数服务器 ID
     * @param credentialType 凭据类型
     * @param envelope 密文信封
     * @return 凭据明文
     */
    public String decrypt(Long serverId, String credentialType, String envelope) {
        validateContext(serverId, credentialType);
        return decryptWithAad(AAD_TEMPLATE.formatted(serverId, credentialType), envelope);
    }

    /**
     * 校验严格信封前缀和服务器凭据上下文后解密密文，直接以 char[] 返回明文。
     *
     * <p>与 {@link #decrypt} 的差异：全程不创建 String——UTF-8 字节经
     * {@link java.nio.charset.CharBuffer} 直接解码为 char[]，并在返回前清零中间
     * 明文字节缓冲，消除"凭据以 String 驻留堆"的暴露面（2026-09-14 安全评审）。
     * 适用于密码/口令类短凭据；私钥因 SSHJ API 只接受 String 仍走 {@link #decrypt}。</p>
     *
     * @param serverId 正数服务器 ID
     * @param credentialType 凭据类型
     * @param envelope 密文信封
     * @return 凭据明文字符数组（调用方负责用后清零）
     */
    public char[] decryptToCharArray(Long serverId, String credentialType, String envelope) {
        validateContext(serverId, credentialType);
        ParsedEnvelope parsed = parseEnvelope(envelope);
        try {
            Cipher cipher = createCipher(Cipher.DECRYPT_MODE, parsed.key(),
                    AAD_TEMPLATE.formatted(serverId, credentialType), parsed.iv());
            byte[] plainBytes = cipher.doFinal(parsed.encryptedBytes());
            try {
                CharBuffer decoded = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(plainBytes));
                char[] chars = new char[decoded.remaining()];
                decoded.get(chars);
                return chars;
            } finally {
                // 返回前清零明文字节缓冲：byte[] 不再被引用后可被 GC 回收，降低堆转储暴露窗口。
                Arrays.fill(plainBytes, (byte) 0);
            }
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Credential decryption failed", exception);
        }
    }

    /**
     * 使用随机 IV 和用户凭据上下文加密明文（当前仅用于 AI API Key），并生成活动密钥信封。
     *
     * <p>AAD 与服务器维度严格隔离：同一密文换用户或换用途均无法解密。</p>
     *
     * @param userId 正数用户 ID
     * @param plaintext 非空凭据明文
     * @return 信封格式密文
     */
    public String encryptForUser(Long userId, String plaintext) {
        validateUserContext(userId);
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("Credential plaintext must not be blank");
        }
        return encryptWithAad(userAad(userId), plaintext);
    }

    /**
     * 校验严格信封前缀和用户凭据上下文后解密密文。
     *
     * @param userId 正数用户 ID
     * @param envelope 密文信封
     * @return 凭据明文
     */
    public String decryptForUser(Long userId, String envelope) {
        validateUserContext(userId);
        return decryptWithAad(userAad(userId), envelope);
    }

    /**
     * 使用随机 IV 和项目凭据上下文加密明文（编码模型上游 API Key），并生成活动密钥信封。
     *
     * <p>AAD 与用户、服务器、初始化令牌维度严格隔离：同一密文换项目或换用途均无法解密。</p>
     *
     * @param projectId 正数项目 ID
     * @param plaintext 非空凭据明文
     * @return 信封格式密文
     */
    public String encryptForProject(Long projectId, String plaintext) {
        validateProjectContext(projectId);
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("Credential plaintext must not be blank");
        }
        return encryptWithAad(projectAad(projectId), plaintext);
    }

    /**
     * 校验严格信封前缀和项目凭据上下文后解密密文。
     *
     * @param projectId 正数项目 ID
     * @param envelope 密文信封
     * @return 凭据明文
     */
    public String decryptForProject(Long projectId, String envelope) {
        validateProjectContext(projectId);
        return decryptWithAad(projectAad(projectId), envelope);
    }

    private String projectAad(Long projectId) {
        return PROJECT_AAD_TEMPLATE.formatted(projectId, PROJECT_CREDENTIAL_TYPE_MODEL_API_KEY);
    }

    private void validateProjectContext(Long projectId) {
        if (projectId == null || projectId <= 0) {
            throw new IllegalArgumentException("Project ID must be greater than zero");
        }
    }

    private String userAad(Long userId) {
        return USER_AAD_TEMPLATE.formatted(userId, USER_CREDENTIAL_TYPE_AI_API_KEY);
    }

    /**
     * 使用随机 IV 和系统维度固定上下文加密首管理员初始化令牌，并生成活动密钥信封。
     *
     * <p>与服务器/用户维度共用信封与加密通道，仅 AAD 不同：
     * 密文落库于 auth_bootstrap_state.bootstrap_token_cipher，明文只在
     * 启动横幅回显，其余任何日志/响应不得出现。</p>
     *
     * @param plaintext 非空初始化令牌明文
     * @return 信封格式密文
     */
    public String encryptForBootstrap(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("Bootstrap token plaintext must not be blank");
        }
        return encryptWithAad(BOOTSTRAP_AAD, plaintext);
    }

    /**
     * 校验严格信封前缀后按系统维度固定上下文解密首管理员初始化令牌。
     *
     * @param envelope 密文信封
     * @return 初始化令牌明文（调用方应即用即弃，不得写入日志）
     */
    public String decryptForBootstrap(String envelope) {
        return decryptWithAad(BOOTSTRAP_AAD, envelope);
    }

    private void validateUserContext(Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("User ID must be greater than zero");
        }
    }

    /** 使用活动密钥、随机 IV 和指定 AAD 加密明文，生成 {@code activeKeyId:...} 信封。 */
    private String encryptWithAad(String aad, String plaintext) {
        byte[] iv = new byte[IV_BYTES];
        secureRandom.nextBytes(iv);
        try {
            Cipher cipher = createCipher(Cipher.ENCRYPT_MODE, keyRing.activeKey(), aad, iv);
            byte[] encryptedBytes = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] envelopeBytes = new byte[iv.length + encryptedBytes.length];
            System.arraycopy(iv, 0, envelopeBytes, 0, iv.length);
            System.arraycopy(encryptedBytes, 0, envelopeBytes, iv.length, encryptedBytes.length);
            return keyRing.activeKeyId() + ":" + Base64.getEncoder().encodeToString(envelopeBytes);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Credential encryption failed", exception);
        }
    }

    /** 使用严格解析出的历史或活动密钥与指定 AAD 解密密文（全部解密路径共用）。 */
    private String decryptWithAad(String aad, String envelope) {
        ParsedEnvelope parsed = parseEnvelope(envelope);
        try {
            Cipher cipher = createCipher(Cipher.DECRYPT_MODE, parsed.key(), aad, parsed.iv());
            return new String(cipher.doFinal(parsed.encryptedBytes()), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Credential decryption failed", exception);
        }
    }

    /**
     * 严格解析并校验密文信封：必须带冒号且前缀是密钥环中的已知 keyId，否则统一拒绝。
     * 用户、项目、引导与服务器路径都经此方法，不允许任何路径绕过版本前缀校验（U29）。
     */
    private ParsedEnvelope parseEnvelope(String envelope) {
        if (envelope == null || envelope.isBlank()) {
            throw new IllegalArgumentException("Credential envelope version is invalid");
        }
        int separator = envelope.indexOf(':');
        if (separator <= 0) {
            throw new IllegalArgumentException("Credential envelope version is invalid");
        }
        String keyId = envelope.substring(0, separator);
        SecretKey key = keyRing.findKey(keyId).orElseThrow(
                () -> new IllegalArgumentException("Credential envelope version is invalid"));
        byte[] envelopeBytes;
        try {
            envelopeBytes = Base64.getDecoder().decode(envelope.substring(separator + 1));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Credential envelope payload must be valid Base64", exception);
        }
        if (envelopeBytes.length <= IV_BYTES) {
            throw new IllegalArgumentException("Credential envelope payload is invalid");
        }
        byte[] iv = new byte[IV_BYTES];
        byte[] encryptedBytes = new byte[envelopeBytes.length - IV_BYTES];
        System.arraycopy(envelopeBytes, 0, iv, 0, iv.length);
        System.arraycopy(envelopeBytes, iv.length, encryptedBytes, 0, encryptedBytes.length);
        return new ParsedEnvelope(key, iv, encryptedBytes);
    }

    /**
     * 创建绑定随机 IV 和 AAD 的 AES-GCM Cipher。
     *
     * @param mode 加密或解密模式
     * @param key 对应版本的 AES-256 密钥
     * @param aad 附加认证数据（服务器、用户或系统维度模板渲染结果）
     * @param iv 12 字节 GCM IV
     * @return 已初始化的 Cipher
     * @throws GeneralSecurityException JCA 初始化失败
     */
    private Cipher createCipher(int mode, SecretKey key, String aad, byte[] iv)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    /**
     * 拒绝无效服务器 ID 和不受支持的凭据类型，确保 AAD 契约固定。
     *
     * @param serverId 服务器 ID
     * @param credentialType 凭据类型
     */
    private void validateContext(Long serverId, String credentialType) {
        if (serverId == null || serverId <= 0) {
            throw new IllegalArgumentException("Server ID must be greater than zero");
        }
        if (credentialType == null || credentialType.isBlank()) {
            throw new IllegalArgumentException("Credential type must not be blank");
        }
        if (!SUPPORTED_CREDENTIAL_TYPES.contains(credentialType)) {
            throw new IllegalArgumentException("Credential type is unsupported");
        }
    }

    private record ParsedEnvelope(SecretKey key, byte[] iv, byte[] encryptedBytes) {
    }
}
