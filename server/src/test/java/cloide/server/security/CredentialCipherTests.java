package cloide.server.security;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * 验证凭据 AES-GCM 信封、随机 IV、AAD 绑定和篡改检测规则。
 */
class CredentialCipherTests {

    private static final Long SERVER_ID = 42L;

    private static final String CREDENTIAL_TYPE = "ssh_password";

    private static final String PLAINTEXT = "credential-test-value";

    private static final String V1_KEY_BASE64 =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    private static final String V2_KEY_BASE64 = Base64.getEncoder().encodeToString(
            "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8));

    private static final String INVALID_VERSION_MESSAGE =
            "Credential envelope version is invalid";

    private CredentialCipher credentialCipher;

    /**
     * 在每个测试前使用固定 256 位测试密钥创建密码器。
     */
    @BeforeEach
    void setUp() {
        byte[] keyBytes = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        SecretKey secretKey = new SecretKeySpec(keyBytes, "AES");
        credentialCipher = new CredentialCipher(secretKey);
    }

    /**
     * 验证受支持凭据可以按 v1 信封正常加密并解密。
     */
    @Test
    void encryptAndDecryptShouldRestorePlaintext() {
        String envelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);

        assertTrue(envelope.startsWith("v1:"));
        assertEquals(PLAINTEXT, credentialCipher.decrypt(SERVER_ID, CREDENTIAL_TYPE, envelope));
    }

    /**
     * 验证相同明文和 AAD 因随机 IV 产生不同密文。
     */
    @Test
    void encryptShouldUseRandomIv() {
        String firstEnvelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);
        String secondEnvelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);

        assertNotEquals(firstEnvelope, secondEnvelope);
    }

    /**
     * 验证密文不能在其他服务器 ID 上解密。
     */
    @Test
    void decryptWithWrongServerIdShouldFail() {
        String envelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);

        assertThrows(
                IllegalStateException.class,
                () -> credentialCipher.decrypt(43L, CREDENTIAL_TYPE, envelope));
    }

    /**
     * 验证密文不能以其他凭据类型解密。
     */
    @Test
    void decryptWithWrongCredentialTypeShouldFail() {
        String envelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);

        assertThrows(
                IllegalStateException.class,
                () -> credentialCipher.decrypt(SERVER_ID, "ssh_private_key", envelope));
    }

    /**
     * 验证 GCM 标签能够拒绝被篡改的密文。
     */
    @Test
    void decryptTamperedEnvelopeShouldFail() {
        String envelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);
        byte[] payload = Base64.getDecoder().decode(envelope.substring("v1:".length()));
        payload[payload.length - 1] ^= 1;
        String tamperedEnvelope = "v1:" + Base64.getEncoder().encodeToString(payload);

        assertThrows(
                IllegalStateException.class,
                () -> credentialCipher.decrypt(SERVER_ID, CREDENTIAL_TYPE, tamperedEnvelope));
    }

    /**
     * 验证不在白名单中的凭据类型不能用于加密。
     */
    @Test
    void unsupportedCredentialTypeShouldFail() {
        assertThrows(
                IllegalArgumentException.class,
                () -> credentialCipher.encrypt(SERVER_ID, "api_token", PLAINTEXT));
    }

    /**
     * 验证空上下文和空敏感参数均被拒绝。
     */
    @Test
    void blankArgumentsShouldFail() {
        assertThrows(
                IllegalArgumentException.class,
                () -> credentialCipher.encrypt(null, CREDENTIAL_TYPE, PLAINTEXT));
        assertThrows(
                IllegalArgumentException.class,
                () -> credentialCipher.encrypt(SERVER_ID, " ", PLAINTEXT));
        assertThrows(
                IllegalArgumentException.class,
                () -> credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, " "));
        assertThrows(
                IllegalArgumentException.class,
                () -> credentialCipher.decrypt(SERVER_ID, CREDENTIAL_TYPE, " "));
    }

    /**
     * 验证 char[] 直解路径：解密结果与明文一致（2026-09-14 安全评审加固，
     * 全程不创建 String、中间字节缓冲就地清零——清零为内部行为，经代码评审确认）。
     */
    @Test
    void decryptToCharArrayShouldRestorePlaintext() {
        String envelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);

        char[] decrypted = credentialCipher.decryptToCharArray(SERVER_ID, CREDENTIAL_TYPE, envelope);

        assertArrayEquals(PLAINTEXT.toCharArray(), decrypted);
    }

    /** 验证 char[] 直解路径同样受 AAD 上下文约束：换服务器 ID 无法解密。 */
    @Test
    void decryptToCharArrayWithWrongServerIdShouldFail() {
        String envelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);

        assertThrows(
                IllegalStateException.class,
                () -> credentialCipher.decryptToCharArray(SERVER_ID + 1, CREDENTIAL_TYPE, envelope));
    }

    /** 32768 字节私钥加密后的 v1 信封仍远小于 MySQL TEXT 的 65535 字节容量。 */
    @Test
    void maxPrivateKeyEnvelopeShouldFitTextColumnCapacity() {
        String privateKey = "k".repeat(32768);

        String envelope = credentialCipher.encrypt(SERVER_ID, "ssh_private_key", privateKey);

        assertEquals(43731, envelope.length());
        assertTrue(envelope.length() <= 65535);
        assertEquals(privateKey, credentialCipher.decrypt(SERVER_ID, "ssh_private_key", envelope));
    }

    @Test
    void projectEnvelopeIsIsolatedFromUserAndOtherProjects() {
        String envelope = credentialCipher.encryptForProject(7L, "project-model-key");
        assertTrue(envelope.startsWith("v1:"));
        assertEquals("project-model-key", credentialCipher.decryptForProject(7L, envelope));
        assertThrows(IllegalStateException.class, () -> credentialCipher.decryptForProject(8L, envelope));
        assertThrows(IllegalStateException.class, () -> credentialCipher.decryptForUser(7L, envelope));
    }

    /** 旧单密钥构造器仍以 v1 为活动密钥且没有历史密钥。 */
    @Test
    void legacyConstructorShouldKeepV1Compatibility() {
        assertEquals("v1", credentialCipher.activeKeyId());
        assertEquals(List.of(), credentialCipher.previousKeyIds());
        assertFalse(credentialCipher.needsReencryption(credentialCipher.encrypt(
                SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT)));
        assertTrue(credentialCipher.needsReencryption("v0:payload"));
        assertFalse(credentialCipher.needsReencryption(" "));
    }

    /** 切换到 v2 并把 v1 放进 previousKeys 后，旧密文仍可读、新写入用 v2、未知 keyId 被拒。 */
    @Test
    void multiVersionKeyRingShouldDecryptOldEnvelopesAndEncryptWithActiveKey() {
        String serverV1 = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);
        String userV1 = credentialCipher.encryptForUser(7L, "user-api-key");
        String projectV1 = credentialCipher.encryptForProject(8L, "project-api-key");
        String bootstrapV1 = credentialCipher.encryptForBootstrap("bootstrap-token");
        CredentialCipher rotated = new CredentialCipher(new CredentialKeyRing(
                "v2", V2_KEY_BASE64, Map.of("v1", V1_KEY_BASE64)));

        assertEquals("v2", rotated.activeKeyId());
        assertEquals(List.of("v1"), rotated.previousKeyIds());
        assertEquals(PLAINTEXT, rotated.decrypt(SERVER_ID, CREDENTIAL_TYPE, serverV1));
        assertArrayEquals(PLAINTEXT.toCharArray(),
                rotated.decryptToCharArray(SERVER_ID, CREDENTIAL_TYPE, serverV1));
        assertEquals("user-api-key", rotated.decryptForUser(7L, userV1));
        assertEquals("project-api-key", rotated.decryptForProject(8L, projectV1));
        assertEquals("bootstrap-token", rotated.decryptForBootstrap(bootstrapV1));

        String serverV2 = rotated.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);
        String userV2 = rotated.encryptForUser(7L, "user-api-key");
        String projectV2 = rotated.encryptForProject(8L, "project-api-key");
        String bootstrapV2 = rotated.encryptForBootstrap("bootstrap-token");
        assertTrue(serverV2.startsWith("v2:"));
        assertTrue(userV2.startsWith("v2:"));
        assertTrue(projectV2.startsWith("v2:"));
        assertTrue(bootstrapV2.startsWith("v2:"));
        assertEquals(PLAINTEXT, rotated.decrypt(SERVER_ID, CREDENTIAL_TYPE, serverV2));
        assertTrue(rotated.needsReencryption(serverV1));
        assertFalse(rotated.needsReencryption(serverV2));

        CredentialCipher onlyV2 = new CredentialCipher(CredentialKeyRing.single(
                "v2", new SecretKeySpec("fedcba9876543210fedcba9876543210"
                        .getBytes(StandardCharsets.UTF_8), "AES")));
        assertThrows(IllegalArgumentException.class,
                () -> onlyV2.decrypt(SERVER_ID, CREDENTIAL_TYPE, serverV1));
        assertEquals(PLAINTEXT, onlyV2.decrypt(SERVER_ID, CREDENTIAL_TYPE, serverV2));
    }

    /** 修复 U29：全部五条解密路径对缺失、错误或未知版本前缀一律抛出版本非法。 */
    @Test
    void allDecryptPathsShouldRejectMissingWrongOrUnknownVersionPrefix() {
        String validEnvelope = credentialCipher.encrypt(SERVER_ID, CREDENTIAL_TYPE, PLAINTEXT);
        String payloadOnly = validEnvelope.substring("v1:".length());
        List<String> invalidEnvelopes = List.of(
                payloadOnly,
                "v1",
                ":payload",
                "v0:" + payloadOnly,
                "v2:" + payloadOnly,
                "V1:" + payloadOnly,
                "v1x:" + payloadOnly);

        for (String envelope : invalidEnvelopes) {
            assertVersionInvalid(() -> credentialCipher.decrypt(SERVER_ID, CREDENTIAL_TYPE, envelope));
            assertVersionInvalid(() -> credentialCipher.decryptToCharArray(
                    SERVER_ID, CREDENTIAL_TYPE, envelope));
            assertVersionInvalid(() -> credentialCipher.decryptForUser(7L, envelope));
            assertVersionInvalid(() -> credentialCipher.decryptForProject(8L, envelope));
            assertVersionInvalid(() -> credentialCipher.decryptForBootstrap(envelope));
        }
    }

    private static void assertVersionInvalid(Executable executable) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, executable);
        assertEquals(INVALID_VERSION_MESSAGE, error.getMessage());
    }
}
