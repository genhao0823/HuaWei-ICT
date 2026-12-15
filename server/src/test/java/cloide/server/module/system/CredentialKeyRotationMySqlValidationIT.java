package cloide.server.module.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.security.AuthenticatedUser;
import cloide.server.security.CredentialCipher;
import cloide.server.security.CredentialKeyRing;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "cloide.ai.enabled=false",
        "cloide.security.aes-gcm-key-id=v2",
        "cloide.security.aes-gcm-key=ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=",
        "cloide.security.aes-gcm-previous-keys.v1=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@ContextConfiguration(initializers = CredentialKeyRotationMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class CredentialKeyRotationMySqlValidationIT {

    private static final long ACTOR = 910020001L;
    private static final long SERVER_ID = 910020002L;
    private static final long AI_CONFIG_ID = 910020003L;
    private static final long AI_USER_ID = 910020004L;
    private static final long PROJECT_ID = 910020005L;
    private static final long BOOTSTRAP_ID = 910020006L;
    private static final String V2_PREFIX = "v2:";

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CredentialKeyRotationService service;

    @Autowired
    private CredentialCipher cipher;

    private List<ServerCiphertextRow> existingServers = List.of();
    private List<AiCiphertextRow> existingAiConfigs = List.of();
    private List<GatewayCiphertextRow> existingGateways = List.of();
    private List<BootstrapCiphertextRow> existingBootstrapStates = List.of();

    @BeforeEach
    void setUp() {
        cleanup();
        snapshotExistingCiphertexts();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        new AuthenticatedUser(ACTOR, "admin", "admin", "approved", null, null),
                        null, List.of()));
    }

    @AfterEach
    void tearDown() {
        cleanup();
        SecurityContextHolder.clearContext();
    }

    /** 验证 V110 在真实 MySQL 上建表、列类型/注释与唯一/普通索引符合迁移契约。 */
    @Test
    void v110CreatesCredentialKeyReencryptionAuditTableOnMySql() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '110' AND success = 1",
                Integer.class));
        assertEquals(11, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'credential_key_reencryptions'
                """, Integer.class));
        assertEquals(11, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'credential_key_reencryptions'
                  AND column_comment <> ''
                """, Integer.class));
        assertEquals("char(36)", columnType("reencryption_id"));
        assertEquals("char(36)", columnType("request_id"));
        assertEquals("varchar(16)", columnType("target_key_id"));
        assertEquals("datetime(6)", columnType("executed_at"));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'credential_key_reencryptions'
                  AND index_name IN ('uk_cred_reenc_id', 'uk_cred_reenc_actor_req')
                  AND non_unique = 0
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'credential_key_reencryptions'
                  AND index_name = 'idx_cred_reenc_executed' AND non_unique = 1
                """, Integer.class));
    }

    /** 验证真实 MySQL 上四张表从 v1 重加密到 v2、审计落库与同请求号幂等重放。 */
    @Test
    void reencryptsFourTablesOnRealMySqlAndKeepsAuditIdempotent() {
        CredentialKeyRotationService.Status baseline = service.status();
        assertEquals("v2", cipher.activeKeyId());
        assertEquals(List.of("v1"), cipher.previousKeyIds());
        seedFourTables(false);
        CredentialKeyRotationService.Status seeded = service.status();
        assertEquals(baseline.serversPending() + 1, seeded.serversPending());
        assertEquals(baseline.aiConfigsPending() + 1, seeded.aiConfigsPending());
        assertEquals(baseline.modelGatewaysPending() + 1, seeded.modelGatewaysPending());
        assertEquals(baseline.bootstrapPending() + 1, seeded.bootstrapPending());
        assertEquals(baseline.totalPending() + 4, seeded.totalPending());

        UUID requestId = UUID.randomUUID();
        CredentialKeyRotationService.Reencryption result = service.reencrypt(requestId);

        assertEquals(ACTOR, result.actorId());
        assertEquals("v2", result.targetKeyId());
        assertTrue(result.serversReencrypted() >= 1);
        assertTrue(result.aiConfigsReencrypted() >= 1);
        assertTrue(result.modelGatewaysReencrypted() >= 1);
        assertTrue(result.bootstrapReencrypted() >= 1);
        assertEquals(result, service.list().getFirst());
        assertEquals(0, service.status().totalPending());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM credential_key_reencryptions
                WHERE actor_id = ? AND request_id = ?
                """, Integer.class, ACTOR, requestId.toString()));

        CredentialCipher v2Only = activeOnlyCipher();
        String serverPassword = ciphertext("servers", "ssh_password_encrypted", "id", SERVER_ID);
        String serverKey = ciphertext("servers", "ssh_private_key_encrypted", "id", SERVER_ID);
        String serverPassphrase = ciphertext("servers",
                "ssh_private_key_passphrase_encrypted", "id", SERVER_ID);
        String aiKey = ciphertext("ai_user_provider_configs", "api_key_ciphertext",
                "id", AI_CONFIG_ID);
        String gatewayKey = ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", PROJECT_ID);
        String bootstrap = ciphertext("auth_bootstrap_state", "bootstrap_token_cipher",
                "id", BOOTSTRAP_ID);
        for (String envelope : List.of(serverPassword, serverKey, serverPassphrase, aiKey,
                gatewayKey, bootstrap)) {
            assertTrue(envelope.startsWith("v2:"));
        }
        assertEquals("mysql-pass-1", v2Only.decrypt(SERVER_ID, "ssh_password", serverPassword));
        assertEquals("mysql-key-1", v2Only.decrypt(SERVER_ID, "ssh_private_key", serverKey));
        assertEquals("mysql-passphrase-1", v2Only.decrypt(
                SERVER_ID, "ssh_private_key_passphrase", serverPassphrase));
        assertEquals("mysql-user-api-key", v2Only.decryptForUser(AI_USER_ID, aiKey));
        assertEquals("mysql-gateway-api-key", v2Only.decryptForProject(PROJECT_ID, gatewayKey));
        assertEquals("mysql-bootstrap-token", v2Only.decryptForBootstrap(bootstrap));

        CredentialKeyRotationService.Reencryption replay = service.reencrypt(requestId);
        assertEquals(result, replay);
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM credential_key_reencryptions WHERE actor_id = ?
                """, Integer.class, ACTOR));
        assertEquals(serverPassword,
                ciphertext("servers", "ssh_password_encrypted", "id", SERVER_ID));
        assertEquals(aiKey, ciphertext("ai_user_provider_configs", "api_key_ciphertext",
                "id", AI_CONFIG_ID));
        assertEquals(gatewayKey, ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", PROJECT_ID));
        assertEquals(bootstrap, ciphertext("auth_bootstrap_state", "bootstrap_token_cipher",
                "id", BOOTSTRAP_ID));

        cleanup();
        assertExistingCiphertextsRestoredToLegacyV1();
    }

    /** 验证后置表密文损坏时真实 MySQL 事务整体回滚，且清理后不留审计或半轮换数据。 */
    @Test
    void failedDecryptionRollsBackAllFourTablesAndCleanupLeavesNoAudit() {
        CredentialKeyRotationService.Status baseline = service.status();
        seedFourTables(true);
        String serverPassword = ciphertext("servers", "ssh_password_encrypted", "id", SERVER_ID);
        String aiKey = ciphertext("ai_user_provider_configs", "api_key_ciphertext",
                "id", AI_CONFIG_ID);
        String gatewayKey = ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", PROJECT_ID);
        String bootstrap = ciphertext("auth_bootstrap_state", "bootstrap_token_cipher",
                "id", BOOTSTRAP_ID);

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.reencrypt(UUID.randomUUID()));

        assertEquals(ErrorCode.RESOURCE_CONFLICT, error.getErrorCode());
        assertEquals("credential_decrypt_failed",
                ((CredentialKeyRotationService.ReencryptionProblem) error.getData()).reason());
        assertTrue(serverPassword.startsWith("v1:"));
        assertEquals(serverPassword,
                ciphertext("servers", "ssh_password_encrypted", "id", SERVER_ID));
        assertEquals(aiKey, ciphertext("ai_user_provider_configs", "api_key_ciphertext",
                "id", AI_CONFIG_ID));
        assertEquals(gatewayKey, ciphertext("project_model_gateways", "api_key_ciphertext",
                "project_id", PROJECT_ID));
        assertEquals(bootstrap, ciphertext("auth_bootstrap_state", "bootstrap_token_cipher",
                "id", BOOTSTRAP_ID));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM credential_key_reencryptions WHERE actor_id = ?",
                Integer.class, ACTOR));
        assertEquals(baseline.totalPending() + 4, service.status().totalPending());

        cleanup();
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM credential_key_reencryptions WHERE actor_id = ?",
                Integer.class, ACTOR));
        assertEquals(baseline.totalPending(), service.status().totalPending());
    }

    private void cleanup() {
        if (jdbc == null) {
            return;
        }
        jdbc.update("DELETE FROM credential_key_reencryptions WHERE actor_id = ?", ACTOR);
        jdbc.update("DELETE FROM servers WHERE id = ?", SERVER_ID);
        jdbc.update("DELETE FROM ai_user_provider_configs WHERE id = ?", AI_CONFIG_ID);
        jdbc.update("DELETE FROM project_model_gateways WHERE project_id = ?", PROJECT_ID);
        jdbc.update("DELETE FROM auth_bootstrap_state WHERE id = ?", BOOTSTRAP_ID);
        restoreExistingCiphertexts();
        convertRemainingV2CiphertextsToLegacyV1();
    }

    /**
     * 共享 CI 验证库会被其他 IT 复用；先快照非本测试主键的既有密文行，
     * 避免全库重加密把其他用例的数据永久留在 v2 密钥下。
     */
    private void snapshotExistingCiphertexts() {
        existingServers = jdbc.query("""
                SELECT id, ssh_password_encrypted, ssh_private_key_encrypted,
                       ssh_private_key_passphrase_encrypted
                FROM servers
                WHERE id <> ?
                  AND (ssh_password_encrypted IS NOT NULL
                       OR ssh_private_key_encrypted IS NOT NULL
                       OR ssh_private_key_passphrase_encrypted IS NOT NULL)
                """, (rs, row) -> new ServerCiphertextRow(
                rs.getLong("id"), rs.getString("ssh_password_encrypted"),
                rs.getString("ssh_private_key_encrypted"),
                rs.getString("ssh_private_key_passphrase_encrypted")), SERVER_ID);
        existingAiConfigs = jdbc.query("""
                SELECT id, api_key_ciphertext FROM ai_user_provider_configs
                WHERE id <> ? AND api_key_ciphertext IS NOT NULL AND api_key_ciphertext <> ''
                """, (rs, row) -> new AiCiphertextRow(
                rs.getLong("id"), rs.getString("api_key_ciphertext")), AI_CONFIG_ID);
        existingGateways = jdbc.query("""
                SELECT project_id, api_key_ciphertext FROM project_model_gateways
                WHERE project_id <> ? AND api_key_ciphertext IS NOT NULL
                  AND api_key_ciphertext <> ''
                """, (rs, row) -> new GatewayCiphertextRow(
                rs.getLong("project_id"), rs.getString("api_key_ciphertext")), PROJECT_ID);
        existingBootstrapStates = jdbc.query("""
                SELECT id, bootstrap_token_cipher FROM auth_bootstrap_state
                WHERE id <> ? AND bootstrap_token_cipher IS NOT NULL
                  AND bootstrap_token_cipher <> ''
                """, (rs, row) -> new BootstrapCiphertextRow(
                rs.getLong("id"), rs.getString("bootstrap_token_cipher")), BOOTSTRAP_ID);
    }

    private void restoreExistingCiphertexts() {
        for (ServerCiphertextRow snapshot : existingServers) {
            ServerCiphertextRow current = jdbc.query("""
                    SELECT id, ssh_password_encrypted, ssh_private_key_encrypted,
                           ssh_private_key_passphrase_encrypted
                    FROM servers WHERE id = ?
                    """, (rs, row) -> new ServerCiphertextRow(
                    rs.getLong("id"), rs.getString("ssh_password_encrypted"),
                    rs.getString("ssh_private_key_encrypted"),
                    rs.getString("ssh_private_key_passphrase_encrypted")), snapshot.id())
                    .stream().findFirst().orElse(null);
            if (current != null && !current.equals(snapshot)) {
                jdbc.update("""
                        UPDATE servers
                        SET ssh_password_encrypted=?, ssh_private_key_encrypted=?,
                            ssh_private_key_passphrase_encrypted=?
                        WHERE id=?
                        """, snapshot.password(), snapshot.privateKey(), snapshot.passphrase(),
                        snapshot.id());
            }
        }
        for (AiCiphertextRow snapshot : existingAiConfigs) {
            String current = jdbc.queryForObject(
                    "SELECT api_key_ciphertext FROM ai_user_provider_configs WHERE id = ?",
                    String.class, snapshot.id());
            if (!snapshot.ciphertext().equals(current)) {
                jdbc.update("""
                        UPDATE ai_user_provider_configs SET api_key_ciphertext=? WHERE id=?
                        """, snapshot.ciphertext(), snapshot.id());
            }
        }
        for (GatewayCiphertextRow snapshot : existingGateways) {
            String current = jdbc.queryForObject(
                    "SELECT api_key_ciphertext FROM project_model_gateways WHERE project_id = ?",
                    String.class, snapshot.projectId());
            if (!snapshot.ciphertext().equals(current)) {
                jdbc.update("""
                        UPDATE project_model_gateways SET api_key_ciphertext=? WHERE project_id=?
                        """, snapshot.ciphertext(), snapshot.projectId());
            }
        }
        for (BootstrapCiphertextRow snapshot : existingBootstrapStates) {
            String current = jdbc.queryForObject(
                    "SELECT bootstrap_token_cipher FROM auth_bootstrap_state WHERE id = ?",
                    String.class, snapshot.id());
            if (!snapshot.ciphertext().equals(current)) {
                jdbc.update("""
                        UPDATE auth_bootstrap_state SET bootstrap_token_cipher=? WHERE id=?
                        """, snapshot.ciphertext(), snapshot.id());
            }
        }
    }

    /**
     * 兜底：本类若在空库上首个运行，Spring 启动期的 BootstrapTokenServiceImpl 会用
     * 当前 v2 配置生成 auth_bootstrap_state 行；清理时用当前密钥环解密并改回与应用
     * 默认 application-test.yml 一致的 v1 密钥，防止后续默认 v1 的 IT 无法解密。
     */
    private void convertRemainingV2CiphertextsToLegacyV1() {
        CredentialCipher legacy = legacyCipher();
        List<ServerCiphertextRow> servers = jdbc.query("""
                SELECT id, ssh_password_encrypted, ssh_private_key_encrypted,
                       ssh_private_key_passphrase_encrypted
                FROM servers
                """, (rs, row) -> new ServerCiphertextRow(
                rs.getLong("id"), rs.getString("ssh_password_encrypted"),
                rs.getString("ssh_private_key_encrypted"),
                rs.getString("ssh_private_key_passphrase_encrypted")));
        for (ServerCiphertextRow row : servers) {
            String password = toLegacyV1(row.password(),
                    value -> cipher.decrypt(row.id(), "ssh_password", value),
                    value -> legacy.encrypt(row.id(), "ssh_password", value));
            String privateKey = toLegacyV1(row.privateKey(),
                    value -> cipher.decrypt(row.id(), "ssh_private_key", value),
                    value -> legacy.encrypt(row.id(), "ssh_private_key", value));
            String passphrase = toLegacyV1(row.passphrase(),
                    value -> cipher.decrypt(row.id(), "ssh_private_key_passphrase", value),
                    value -> legacy.encrypt(row.id(), "ssh_private_key_passphrase", value));
            if (!java.util.Objects.equals(password, row.password())
                    || !java.util.Objects.equals(privateKey, row.privateKey())
                    || !java.util.Objects.equals(passphrase, row.passphrase())) {
                jdbc.update("""
                        UPDATE servers
                        SET ssh_password_encrypted=?, ssh_private_key_encrypted=?,
                            ssh_private_key_passphrase_encrypted=?
                        WHERE id=?
                        """, password, privateKey, passphrase, row.id());
            }
        }
        List<AiLegacyRow> aiConfigs = jdbc.query("""
                SELECT id, user_id, api_key_ciphertext FROM ai_user_provider_configs
                """, (rs, row) -> new AiLegacyRow(
                rs.getLong("id"), rs.getLong("user_id"), rs.getString("api_key_ciphertext")));
        for (AiLegacyRow row : aiConfigs) {
            if (isV2Ciphertext(row.ciphertext())) {
                String plaintext = cipher.decryptForUser(row.userId(), row.ciphertext());
                String updated = legacy.encryptForUser(row.userId(), plaintext);
                jdbc.update("""
                        UPDATE ai_user_provider_configs SET api_key_ciphertext=? WHERE id=?
                        """, updated, row.id());
            }
        }
        List<GatewayLegacyRow> gateways = jdbc.query("""
                SELECT project_id, api_key_ciphertext FROM project_model_gateways
                """, (rs, row) -> new GatewayLegacyRow(
                rs.getLong("project_id"), rs.getString("api_key_ciphertext")));
        for (GatewayLegacyRow row : gateways) {
            if (isV2Ciphertext(row.ciphertext())) {
                String plaintext = cipher.decryptForProject(row.projectId(), row.ciphertext());
                String updated = legacy.encryptForProject(row.projectId(), plaintext);
                jdbc.update("""
                        UPDATE project_model_gateways SET api_key_ciphertext=? WHERE project_id=?
                        """, updated, row.projectId());
            }
        }
        List<BootstrapCiphertextRow> bootstrapRows = jdbc.query("""
                SELECT id, bootstrap_token_cipher FROM auth_bootstrap_state
                """, (rs, row) -> new BootstrapCiphertextRow(
                rs.getLong("id"), rs.getString("bootstrap_token_cipher")));
        for (BootstrapCiphertextRow row : bootstrapRows) {
            if (isV2Ciphertext(row.ciphertext())) {
                String plaintext = cipher.decryptForBootstrap(row.ciphertext());
                String updated = legacy.encryptForBootstrap(plaintext);
                jdbc.update("""
                        UPDATE auth_bootstrap_state SET bootstrap_token_cipher=? WHERE id=?
                        """, updated, row.id());
            }
        }
    }

    private static String toLegacyV1(String current, java.util.function.Function<String, String> decrypt,
            java.util.function.Function<String, String> encrypt) {
        return isV2Ciphertext(current) ? encrypt.apply(decrypt.apply(current)) : current;
    }

    private static boolean isV2Ciphertext(String ciphertext) {
        return ciphertext != null && !ciphertext.isBlank()
                && ciphertext.startsWith(V2_PREFIX);
    }

    private void assertExistingCiphertextsRestoredToLegacyV1() {
        CredentialCipher legacy = legacyCipher();
        List<String> bootstrapCiphertexts = jdbc.queryForList("""
                SELECT bootstrap_token_cipher FROM auth_bootstrap_state
                WHERE bootstrap_token_cipher IS NOT NULL AND bootstrap_token_cipher <> ''
                """, String.class);
        for (String envelope : bootstrapCiphertexts) {
            assertFalse(envelope.startsWith(V2_PREFIX));
            legacy.decryptForBootstrap(envelope);
        }
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM auth_bootstrap_state
                WHERE bootstrap_token_cipher LIKE 'v2:%'
                """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM servers
                WHERE ssh_password_encrypted LIKE 'v2:%'
                   OR ssh_private_key_encrypted LIKE 'v2:%'
                   OR ssh_private_key_passphrase_encrypted LIKE 'v2:%'
                """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_user_provider_configs
                WHERE api_key_ciphertext LIKE 'v2:%'
                """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_model_gateways
                WHERE api_key_ciphertext LIKE 'v2:%'
                """, Integer.class));
    }

    private void seedFourTables(boolean corruptBootstrap) {
        CredentialCipher legacy = legacyCipher();
        jdbc.update("""
                INSERT INTO servers(id, name, host, ssh_host, ssh_port, ssh_user, ssh_auth_type,
                    ssh_password_encrypted, ssh_private_key_encrypted,
                    ssh_private_key_passphrase_encrypted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, SERVER_ID, "cred-reenc-validation", "validation-cred-reenc.local",
                "127.0.0.1", 22, "root", "password",
                legacy.encrypt(SERVER_ID, "ssh_password", "mysql-pass-1"),
                legacy.encrypt(SERVER_ID, "ssh_private_key", "mysql-key-1"),
                legacy.encrypt(SERVER_ID, "ssh_private_key_passphrase", "mysql-passphrase-1"));
        jdbc.update("""
                INSERT INTO ai_user_provider_configs(id, user_id, base_url, api_key_ciphertext, model)
                VALUES (?, ?, ?, ?, ?)
                """, AI_CONFIG_ID, AI_USER_ID, "http://127.0.0.1:8080/v1",
                legacy.encryptForUser(AI_USER_ID, "mysql-user-api-key"), "test-model");
        jdbc.update("""
                INSERT INTO project_model_gateways(project_id, request_id, updated_by, model,
                    base_url, api_key_ciphertext, source_files_json, max_input_tokens,
                    max_output_tokens, max_rounds, request_timeout_seconds, lease_ttl_seconds)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, PROJECT_ID, UUID.randomUUID().toString(), ACTOR, "test-model",
                "http://127.0.0.1:8080/v1",
                legacy.encryptForProject(PROJECT_ID, "mysql-gateway-api-key"),
                "[\"**/*\"]", 10000, 2000, 4, 30, 300);
        String bootstrap = corruptBootstrap
                ? "v1:" + Base64.getEncoder().encodeToString(new byte[16])
                : legacy.encryptForBootstrap("mysql-bootstrap-token");
        jdbc.update("""
                INSERT INTO auth_bootstrap_state(id, admin_initialized, bootstrap_token_cipher)
                VALUES (?, ?, ?)
                """, BOOTSTRAP_ID, 0, bootstrap);
    }

    private static CredentialCipher legacyCipher() {
        return new CredentialCipher(CredentialKeyRing.single("v1",
                new SecretKeySpec("0123456789abcdef0123456789abcdef"
                        .getBytes(StandardCharsets.UTF_8), "AES")));
    }

    private static CredentialCipher activeOnlyCipher() {
        return new CredentialCipher(CredentialKeyRing.single("v2",
                new SecretKeySpec("fedcba9876543210fedcba9876543210"
                        .getBytes(StandardCharsets.UTF_8), "AES")));
    }

    private String columnType(String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'credential_key_reencryptions'
                  AND column_name = ?
                """, String.class, column);
    }

    private String ciphertext(String table, String column, String keyColumn, long key) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM " + table + " WHERE " + keyColumn + "=?",
                String.class, key);
    }

    private record ServerCiphertextRow(long id, String password, String privateKey,
            String passphrase) {
    }

    private record AiCiphertextRow(long id, String ciphertext) {
    }

    private record GatewayCiphertextRow(long projectId, String ciphertext) {
    }

    private record BootstrapCiphertextRow(long id, String ciphertext) {
    }

    private record AiLegacyRow(long id, long userId, String ciphertext) {
    }

    private record GatewayLegacyRow(long projectId, String ciphertext) {
    }

    static final class TargetDatabaseGuard
            implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            if (!"true".equalsIgnoreCase(System.getenv("RUN_MYSQL_VALIDATION_TESTS"))) {
                throw new IllegalStateException(
                        "MySQL validation requires RUN_MYSQL_VALIDATION_TESTS=true");
            }
            String host = System.getenv("DB_HOST");
            String database = System.getenv("DB_NAME");
            if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                throw new IllegalStateException("MySQL validation requires a local DB_HOST");
            }
            if (database == null || database.isBlank() || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException(
                        "MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
