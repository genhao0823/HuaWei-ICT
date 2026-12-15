package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.common.GlobalExceptionHandler;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import cloide.server.security.CredentialCipher;
import cloide.server.security.CredentialKeyRing;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 使用真实 H2 四张密文表、真实 CredentialCipher 与真实事务验证企业凭据主密钥轮换。
 */
class CredentialKeyRotationTests {

    private static final long ADMIN = 7L;
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-12-15T13:00:00Z"), ZoneOffset.UTC);
    private static final String V1_KEY_BASE64 =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final String V2_KEY_BASE64 = Base64.getEncoder().encodeToString(
            "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8));
    private static final String SERVER_PASSWORD_11 = "ssh-pass-11";
    private static final String SERVER_PRIVATE_KEY_11 = "private-key-11";
    private static final String SERVER_PASSPHRASE_11 = "passphrase-11";
    private static final String SERVER_PASSWORD_12 = "ssh-pass-12";
    private static final String USER_KEY_OLD = "user-key-old";
    private static final String USER_KEY_CURRENT = "user-key-current";
    private static final String GATEWAY_KEY_OLD = "gateway-key-old";
    private static final String GATEWAY_KEY_CURRENT = "gateway-key-current";
    private static final String BOOTSTRAP_KEY_OLD = "bootstrap-token-old";

    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private ProjectAccess access;
    private CredentialCipher v1Cipher;
    private CredentialCipher v2Cipher;
    private CredentialCipher v2OnlyCipher;
    private CredentialKeyRotationService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE servers(
                  id BIGINT PRIMARY KEY,
                  ssh_password_encrypted TEXT,
                  ssh_private_key_encrypted TEXT,
                  ssh_private_key_passphrase_encrypted TEXT)
                """);
        jdbc.execute("""
                CREATE TABLE ai_user_provider_configs(
                  id BIGINT PRIMARY KEY,
                  user_id BIGINT NOT NULL,
                  api_key_ciphertext VARCHAR(1024) NOT NULL)
                """);
        jdbc.execute("""
                CREATE TABLE project_model_gateways(
                  project_id BIGINT PRIMARY KEY,
                  api_key_ciphertext VARCHAR(1024) NOT NULL)
                """);
        jdbc.execute("""
                CREATE TABLE auth_bootstrap_state(
                  id BIGINT PRIMARY KEY,
                  bootstrap_token_cipher VARCHAR(512) NULL)
                """);
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V110__credential_key_reencryptions.sql")).execute(db);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(db));
        access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ADMIN, "admin", "admin", "approved", null, null));
        v1Cipher = new CredentialCipher(CredentialKeyRing.single("v1",
                new SecretKeySpec("0123456789abcdef0123456789abcdef"
                        .getBytes(StandardCharsets.UTF_8), "AES")));
        v2Cipher = new CredentialCipher(new CredentialKeyRing(
                "v2", V2_KEY_BASE64, Map.of("v1", V1_KEY_BASE64)));
        v2OnlyCipher = new CredentialCipher(CredentialKeyRing.single("v2",
                new SecretKeySpec("fedcba9876543210fedcba9876543210"
                        .getBytes(StandardCharsets.UTF_8), "AES")));
        service = service(v2Cipher);
    }

    @AfterEach
    void close() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    /** 验证 status() 对四表按活动密钥统计待重加密行数且不误算空值与已为活动密钥的行。 */
    @Test
    void statusShouldCountPendingRowsAcrossFourTables() {
        seedMixedData();

        CredentialKeyRotationService.Status status = service.status();

        assertEquals("v2", status.activeKeyId());
        assertEquals(java.util.List.of("v1"), status.previousKeyIds());
        assertEquals(2, status.serversPending());
        assertEquals(1, status.aiConfigsPending());
        assertEquals(1, status.modelGatewaysPending());
        assertEquals(1, status.bootstrapPending());
        assertEquals(5, status.totalPending());
    }

    /** 验证四表从 v1 重加密到 v2 后，移除 v1 旧密钥仍能解密全部明文；审计幂等且 list 倒序。 */
    @Test
    void reencryptShouldRotateAllFourTablesAndReplayIdempotently() {
        seedMixedData();
        String oldServerPassword = ciphertext("servers", "ssh_password_encrypted", "id", 11);
        String oldAiKey = ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 21);
        String oldGatewayKey = ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 31);
        String oldBootstrap = ciphertext("auth_bootstrap_state", "bootstrap_token_cipher", "id", 1);
        UUID requestId = UUID.randomUUID();

        CredentialKeyRotationService.Reencryption result = service.reencrypt(requestId);

        assertEquals(ADMIN, result.actorId());
        assertEquals("v2", result.targetKeyId());
        assertEquals(2, result.serversReencrypted());
        assertEquals(1, result.aiConfigsReencrypted());
        assertEquals(1, result.modelGatewaysReencrypted());
        assertEquals(1, result.bootstrapReencrypted());
        assertEquals(2, result.alreadyCurrent());
        assertEquals(LocalDateTime.of(2026, 12, 15, 13, 0, 0), result.executedAt());
        assertNotNull(result.reencryptionId());

        String newServerPassword = ciphertext("servers", "ssh_password_encrypted", "id", 11);
        String newAiKey = ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 21);
        String newGatewayKey = ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 31);
        String newBootstrap = ciphertext("auth_bootstrap_state", "bootstrap_token_cipher", "id", 1);
        for (String envelope : java.util.List.of(newServerPassword, ciphertext(
                "servers", "ssh_private_key_encrypted", "id", 11), ciphertext(
                "servers", "ssh_private_key_passphrase_encrypted", "id", 11), ciphertext(
                "servers", "ssh_password_encrypted", "id", 12), newAiKey, ciphertext(
                "ai_user_provider_configs", "api_key_ciphertext", "id", 22), newGatewayKey,
                ciphertext("project_model_gateways", "api_key_ciphertext", "project_id", 32),
                newBootstrap)) {
            assertTrue(envelope.startsWith("v2:"));
        }
        assertTrue(!oldServerPassword.equals(newServerPassword));
        assertTrue(!oldAiKey.equals(newAiKey));
        assertTrue(!oldGatewayKey.equals(newGatewayKey));
        assertTrue(!oldBootstrap.equals(newBootstrap));

        // 移除 v1 旧密钥后，所有密文必须仍按原 AAD 解密出原明文。
        CredentialKeyRotationService withoutV1 = service(v2OnlyCipher);
        assertEquals(SERVER_PASSWORD_11, v2OnlyCipher.decrypt(11L, "ssh_password",
                ciphertext("servers", "ssh_password_encrypted", "id", 11)));
        assertEquals(SERVER_PRIVATE_KEY_11, v2OnlyCipher.decrypt(11L, "ssh_private_key",
                ciphertext("servers", "ssh_private_key_encrypted", "id", 11)));
        assertEquals(SERVER_PASSPHRASE_11, v2OnlyCipher.decrypt(11L, "ssh_private_key_passphrase",
                ciphertext("servers", "ssh_private_key_passphrase_encrypted", "id", 11)));
        assertEquals(SERVER_PASSWORD_12, v2OnlyCipher.decrypt(12L, "ssh_password",
                ciphertext("servers", "ssh_password_encrypted", "id", 12)));
        assertEquals(USER_KEY_OLD, v2OnlyCipher.decryptForUser(501L, newAiKey));
        assertEquals(USER_KEY_CURRENT, v2OnlyCipher.decryptForUser(502L, ciphertext(
                "ai_user_provider_configs", "api_key_ciphertext", "id", 22)));
        assertEquals(GATEWAY_KEY_OLD, v2OnlyCipher.decryptForProject(31L, newGatewayKey));
        assertEquals(GATEWAY_KEY_CURRENT, v2OnlyCipher.decryptForProject(32L, ciphertext(
                "project_model_gateways", "api_key_ciphertext", "project_id", 32)));
        assertEquals(BOOTSTRAP_KEY_OLD, v2OnlyCipher.decryptForBootstrap(newBootstrap));
        assertEquals(0, withoutV1.status().totalPending());
        assertEquals(java.util.List.of(), withoutV1.status().previousKeyIds());

        // 同一管理员与 requestId 重放返回原审计记录，不重复改写也不新增审计。
        CredentialKeyRotationService.Reencryption replay = service.reencrypt(requestId);
        assertEquals(result, replay);
        assertEquals(1, auditCount());
        assertEquals(newServerPassword,
                ciphertext("servers", "ssh_password_encrypted", "id", 11));
        assertEquals(newBootstrap,
                ciphertext("auth_bootstrap_state", "bootstrap_token_cipher", "id", 1));
        assertEquals(java.util.List.of(result), service.list());
    }

    /** 验证第二轮重加密计数 alreadyCurrent、四个重写计数为 0 且密文不再变化。 */
    @Test
    void secondRoundShouldCountAlreadyCurrentWithoutRewritingCiphertexts() {
        seedMixedData();
        CredentialKeyRotationService.Reencryption first = service.reencrypt(UUID.randomUUID());
        String server11Password = ciphertext("servers", "ssh_password_encrypted", "id", 11);
        String server12Password = ciphertext("servers", "ssh_password_encrypted", "id", 12);
        String ai21 = ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 21);
        String ai22 = ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 22);
        String gateway31 = ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 31);
        String gateway32 = ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 32);
        String bootstrap1 = ciphertext("auth_bootstrap_state", "bootstrap_token_cipher", "id", 1);

        CredentialKeyRotationService.Reencryption second = service.reencrypt(UUID.randomUUID());

        assertEquals(0, second.serversReencrypted());
        assertEquals(0, second.aiConfigsReencrypted());
        assertEquals(0, second.modelGatewaysReencrypted());
        assertEquals(0, second.bootstrapReencrypted());
        // 服务器 11 三列 + 服务器 12 一列 + AI 两行 + 网关两行 + 引导令牌一行。
        assertEquals(9, second.alreadyCurrent());
        assertEquals(server11Password,
                ciphertext("servers", "ssh_password_encrypted", "id", 11));
        assertEquals(server12Password,
                ciphertext("servers", "ssh_password_encrypted", "id", 12));
        assertEquals(ai21, ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 21));
        assertEquals(ai22, ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 22));
        assertEquals(gateway31, ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 31));
        assertEquals(gateway32, ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 32));
        assertEquals(bootstrap1, ciphertext("auth_bootstrap_state", "bootstrap_token_cipher", "id", 1));
        assertEquals(2, auditCount());
        assertEquals(java.util.List.of(second.reencryptionId(), first.reencryptionId()),
                service.list().stream().map(
                        CredentialKeyRotationService.Reencryption::reencryptionId).toList());
    }

    /** 验证缺少旧密钥时返回非敏感冲突原因且整笔事务回滚，不产生半轮换与审计。 */
    @Test
    void missingPreviousKeyShouldRollbackAllChangesWithNonSensitiveConflict() {
        seedMixedData();
        String serverPassword = ciphertext("servers", "ssh_password_encrypted", "id", 11);
        String aiKey = ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 21);
        String gatewayKey = ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 31);
        String bootstrap = ciphertext("auth_bootstrap_state", "bootstrap_token_cipher", "id", 1);
        CredentialKeyRotationService withoutV1 = service(v2OnlyCipher);

        BusinessException error = assertThrows(BusinessException.class,
                () -> withoutV1.reencrypt(UUID.randomUUID()));

        assertEquals(ErrorCode.RESOURCE_CONFLICT, error.getErrorCode());
        CredentialKeyRotationService.ReencryptionProblem problem =
                (CredentialKeyRotationService.ReencryptionProblem) error.getData();
        assertEquals("credential_decrypt_failed", problem.reason());
        assertTrue(!error.getMessage().contains("v1:"));
        assertEquals(serverPassword, ciphertext("servers", "ssh_password_encrypted", "id", 11));
        assertEquals(aiKey, ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 21));
        assertEquals(gatewayKey, ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 31));
        assertEquals(bootstrap, ciphertext("auth_bootstrap_state", "bootstrap_token_cipher", "id", 1));
        assertEquals(0, auditCount());
    }

    /** 验证后置表密文损坏时，前面已改写的服务器/AI/网关行也随事务整体回滚。 */
    @Test
    void corruptLaterTableCiphertextShouldRollbackEarlierTableUpdates() {
        seedMixedData();
        String serverPassword = ciphertext("servers", "ssh_password_encrypted", "id", 11);
        String aiKey = ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 21);
        String gatewayKey = ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 31);
        byte[] corruptPayload = new byte[16];
        String corrupt = "v1:" + Base64.getEncoder().encodeToString(corruptPayload);
        jdbc.update("UPDATE auth_bootstrap_state SET bootstrap_token_cipher=? WHERE id=1", corrupt);

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.reencrypt(UUID.randomUUID()));

        assertEquals(ErrorCode.RESOURCE_CONFLICT, error.getErrorCode());
        assertEquals("credential_decrypt_failed",
                ((CredentialKeyRotationService.ReencryptionProblem) error.getData()).reason());
        assertEquals(serverPassword, ciphertext("servers", "ssh_password_encrypted", "id", 11));
        assertEquals(aiKey, ciphertext("ai_user_provider_configs", "api_key_ciphertext", "id", 21));
        assertEquals(gatewayKey, ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", 31));
        assertEquals(corrupt, ciphertext("auth_bootstrap_state", "bootstrap_token_cipher", "id", 1));
        assertEquals(0, auditCount());
    }

    /** 验证空 requestId 返回参数错误，非管理员所有入口在服务层与 HTTP 层均返回 403。 */
    @Test
    void invalidRequestAndNonAdminEntriesShouldBeRejected() throws Exception {
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                assertThrows(BusinessException.class, () -> service.reencrypt(null)).getErrorCode());
        assertEquals(0, auditCount());

        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(access).requireAdmin();
        assertEquals(ErrorCode.FORBIDDEN,
                assertThrows(BusinessException.class, service::status).getErrorCode());
        assertEquals(ErrorCode.FORBIDDEN,
                assertThrows(BusinessException.class,
                        () -> service.reencrypt(UUID.randomUUID())).getErrorCode());
        assertEquals(ErrorCode.FORBIDDEN,
                assertThrows(BusinessException.class, service::list).getErrorCode());

        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                        new CredentialKeyRotationController(service))
                .setControllerAdvice(new GlobalExceptionHandler(60L))
                .build();
        mvc.perform(get("/api/admin/credential-keys/status"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
        mvc.perform(post("/api/admin/credential-keys/reencrypt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
        mvc.perform(get("/api/admin/credential-keys/reencryptions"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
    }

    private CredentialKeyRotationService service(CredentialCipher cipher) {
        return new CredentialKeyRotationService(jdbc, access, cipher, transactions, CLOCK);
    }

    private void seedMixedData() {
        jdbc.update("""
                INSERT INTO servers(id, ssh_password_encrypted, ssh_private_key_encrypted,
                                    ssh_private_key_passphrase_encrypted)
                VALUES (?, ?, ?, ?)
                """, 11L,
                v1Cipher.encrypt(11L, "ssh_password", SERVER_PASSWORD_11),
                v1Cipher.encrypt(11L, "ssh_private_key", SERVER_PRIVATE_KEY_11),
                v1Cipher.encrypt(11L, "ssh_private_key_passphrase", SERVER_PASSPHRASE_11));
        jdbc.update("""
                INSERT INTO servers(id, ssh_password_encrypted, ssh_private_key_encrypted,
                                    ssh_private_key_passphrase_encrypted)
                VALUES (?, ?, NULL, NULL)
                """, 12L, v1Cipher.encrypt(12L, "ssh_password", SERVER_PASSWORD_12));
        jdbc.update("""
                INSERT INTO servers(id, ssh_password_encrypted, ssh_private_key_encrypted,
                                    ssh_private_key_passphrase_encrypted)
                VALUES (?, NULL, NULL, NULL)
                """, 13L);
        jdbc.update("""
                INSERT INTO ai_user_provider_configs(id, user_id, api_key_ciphertext)
                VALUES (?, ?, ?)
                """, 21L, 501L, v1Cipher.encryptForUser(501L, USER_KEY_OLD));
        jdbc.update("""
                INSERT INTO ai_user_provider_configs(id, user_id, api_key_ciphertext)
                VALUES (?, ?, ?)
                """, 22L, 502L, v2Cipher.encryptForUser(502L, USER_KEY_CURRENT));
        jdbc.update("""
                INSERT INTO project_model_gateways(project_id, api_key_ciphertext)
                VALUES (?, ?)
                """, 31L, v1Cipher.encryptForProject(31L, GATEWAY_KEY_OLD));
        jdbc.update("""
                INSERT INTO project_model_gateways(project_id, api_key_ciphertext)
                VALUES (?, ?)
                """, 32L, v2Cipher.encryptForProject(32L, GATEWAY_KEY_CURRENT));
        jdbc.update("""
                INSERT INTO auth_bootstrap_state(id, bootstrap_token_cipher)
                VALUES (1, ?), (2, NULL)
                """, v1Cipher.encryptForBootstrap(BOOTSTRAP_KEY_OLD));
    }

    private String ciphertext(String table, String column, String keyColumn, long key) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM " + table + " WHERE " + keyColumn + "=?",
                String.class, key);
    }

    private int auditCount() {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM credential_key_reencryptions", Integer.class);
    }
}
