package cloide.server.module.system;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.CredentialCipher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 企业凭据主密钥多版本轮换：统计尚未使用活动密钥的存量密文，并在单事务内按固定顺序
 * 重加密服务器、用户 AI 配置、项目模型网关和首管理员初始化令牌四张表。
 *
 * <p>只记录不含密钥或凭据内容的审计；任何存量密文无法解密都会使整笔事务回滚。</p>
 */
@Service
public class CredentialKeyRotationService {

    public record Status(String activeKeyId, List<String> previousKeyIds, long serversPending,
            long aiConfigsPending, long modelGatewaysPending, long bootstrapPending,
            long totalPending) {
    }

    public record Reencryption(String reencryptionId, long actorId, String targetKeyId,
            long serversReencrypted, long aiConfigsReencrypted, long modelGatewaysReencrypted,
            long bootstrapReencrypted, long alreadyCurrent, LocalDateTime executedAt) {
    }

    /** 仅暴露稳定的非敏感失败原因，不携带密文、明文或底层异常消息。 */
    public record ReencryptionProblem(String reason) {
    }

    private static final String SELECT = """
            SELECT reencryption_id, actor_id, target_key_id, servers_reencrypted,
                   ai_configs_reencrypted, model_gateways_reencrypted, bootstrap_reencrypted,
                   already_current, executed_at
            FROM credential_key_reencryptions
            """;

    private static final String CREDENTIAL_DECRYPT_FAILED = "credential_decrypt_failed";

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final CredentialCipher cipher;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public CredentialKeyRotationService(JdbcTemplate jdbc, ProjectAccess access,
            CredentialCipher cipher, TransactionTemplate transactions, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.cipher = cipher;
        this.transactions = transactions;
        this.clock = clock;
    }

    /**
     * 只读统计四张密文表中尚未使用活动密钥加密的行数。
     *
     * @return 活动/历史密钥 ID 与各表待重加密行数
     */
    public Status status() {
        access.requireAdmin();
        long serversPending = jdbc.query("""
                SELECT ssh_password_encrypted, ssh_private_key_encrypted,
                       ssh_private_key_passphrase_encrypted
                FROM servers
                """, rs -> {
            long pending = 0;
            while (rs.next()) {
                if (cipher.needsReencryption(rs.getString(1))
                        || cipher.needsReencryption(rs.getString(2))
                        || cipher.needsReencryption(rs.getString(3))) {
                    pending++;
                }
            }
            return pending;
        });
        long aiConfigsPending = countPendingCiphertexts(
                "SELECT api_key_ciphertext FROM ai_user_provider_configs");
        long modelGatewaysPending = countPendingCiphertexts(
                "SELECT api_key_ciphertext FROM project_model_gateways");
        long bootstrapPending = countPendingCiphertexts(
                "SELECT bootstrap_token_cipher FROM auth_bootstrap_state");
        return new Status(cipher.activeKeyId(), cipher.previousKeyIds(), serversPending,
                aiConfigsPending, modelGatewaysPending, bootstrapPending,
                serversPending + aiConfigsPending + modelGatewaysPending + bootstrapPending);
    }

    /**
     * 在单个事务中按固定顺序锁定并重加密四张表，同事务写入审计；同一管理员与请求号幂等。
     *
     * @param requestId 调用方幂等请求号
     * @return 本次或原幂等请求的审计记录
     */
    public Reencryption reencrypt(UUID requestId) {
        access.requireAdmin();
        if (requestId == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        long actor = access.principal().id();
        String requestText = requestId.toString();
        Reencryption existing = findByRequest(actor, requestText, false);
        if (existing != null) {
            return existing;
        }
        try {
            return transactions.execute(status -> reencryptInTransaction(actor, requestText));
        } catch (DuplicateKeyException raced) {
            // 并发重放撞唯一键后整笔回滚，再以 FOR UPDATE 当前读收敛到已提交的原审计记录。
            Reencryption converged = transactions.execute(
                    status -> findByRequest(actor, requestText, true));
            if (converged != null) {
                return converged;
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    /**
     * 仅管理员按 id 倒序读取最近 50 条重加密审计。
     *
     * @return 审计记录列表
     */
    public List<Reencryption> list() {
        access.requireAdmin();
        return jdbc.query(SELECT + " ORDER BY id DESC LIMIT 50", (rs, row) -> map(rs));
    }

    private Reencryption reencryptInTransaction(long actor, String requestText) {
        Reencryption existing = findByRequest(actor, requestText, true);
        if (existing != null) {
            return existing;
        }
        Counters counters = new Counters();

        List<ServerRow> servers = jdbc.query("""
                SELECT id, ssh_password_encrypted, ssh_private_key_encrypted,
                       ssh_private_key_passphrase_encrypted
                FROM servers ORDER BY id FOR UPDATE
                """, (rs, row) -> new ServerRow(rs.getLong("id"),
                rs.getString("ssh_password_encrypted"),
                rs.getString("ssh_private_key_encrypted"),
                rs.getString("ssh_private_key_passphrase_encrypted")));
        for (ServerRow row : servers) {
            String password = reencryptServerValue(row.id(), "ssh_password", row.password(), counters);
            String privateKey = reencryptServerValue(row.id(), "ssh_private_key", row.privateKey(), counters);
            String passphrase = reencryptServerValue(row.id(), "ssh_private_key_passphrase",
                    row.passphrase(), counters);
            if (!java.util.Objects.equals(password, row.password())
                    || !java.util.Objects.equals(privateKey, row.privateKey())
                    || !java.util.Objects.equals(passphrase, row.passphrase())) {
                jdbc.update("""
                        UPDATE servers
                        SET ssh_password_encrypted=?, ssh_private_key_encrypted=?,
                            ssh_private_key_passphrase_encrypted=?
                        WHERE id=?
                        """, password, privateKey, passphrase, row.id());
                counters.serversReencrypted++;
            }
        }

        List<UserAiRow> aiConfigs = jdbc.query("""
                SELECT id, user_id, api_key_ciphertext
                FROM ai_user_provider_configs ORDER BY id FOR UPDATE
                """, (rs, row) -> new UserAiRow(rs.getLong("id"), rs.getLong("user_id"),
                rs.getString("api_key_ciphertext")));
        for (UserAiRow row : aiConfigs) {
            String oldCiphertext = row.ciphertext();
            if (!hasText(oldCiphertext)) {
                continue;
            }
            if (cipher.needsReencryption(oldCiphertext)) {
                String plaintext = decryptOrFail(
                        () -> cipher.decryptForUser(row.userId(), oldCiphertext));
                String updated = cipher.encryptForUser(row.userId(), plaintext);
                jdbc.update("""
                        UPDATE ai_user_provider_configs SET api_key_ciphertext=? WHERE id=?
                        """, updated, row.id());
                counters.aiConfigsReencrypted++;
            } else {
                counters.alreadyCurrent++;
            }
        }

        List<GatewayRow> gateways = jdbc.query("""
                SELECT project_id, api_key_ciphertext
                FROM project_model_gateways ORDER BY project_id FOR UPDATE
                """, (rs, row) -> new GatewayRow(rs.getLong("project_id"),
                rs.getString("api_key_ciphertext")));
        for (GatewayRow row : gateways) {
            String oldCiphertext = row.ciphertext();
            if (!hasText(oldCiphertext)) {
                continue;
            }
            if (cipher.needsReencryption(oldCiphertext)) {
                String plaintext = decryptOrFail(
                        () -> cipher.decryptForProject(row.projectId(), oldCiphertext));
                String updated = cipher.encryptForProject(row.projectId(), plaintext);
                jdbc.update("""
                        UPDATE project_model_gateways SET api_key_ciphertext=? WHERE project_id=?
                        """, updated, row.projectId());
                counters.modelGatewaysReencrypted++;
            } else {
                counters.alreadyCurrent++;
            }
        }

        List<BootstrapRow> bootstrapRows = jdbc.query("""
                SELECT id, bootstrap_token_cipher
                FROM auth_bootstrap_state ORDER BY id FOR UPDATE
                """, (rs, row) -> new BootstrapRow(rs.getLong("id"),
                rs.getString("bootstrap_token_cipher")));
        for (BootstrapRow row : bootstrapRows) {
            String oldCiphertext = row.ciphertext();
            if (!hasText(oldCiphertext)) {
                continue;
            }
            if (cipher.needsReencryption(oldCiphertext)) {
                String plaintext = decryptOrFail(
                        () -> cipher.decryptForBootstrap(oldCiphertext));
                String updated = cipher.encryptForBootstrap(plaintext);
                jdbc.update("""
                        UPDATE auth_bootstrap_state SET bootstrap_token_cipher=? WHERE id=?
                        """, updated, row.id());
                counters.bootstrapReencrypted++;
            } else {
                counters.alreadyCurrent++;
            }
        }

        String reencryptionId = UUID.randomUUID().toString();
        // DATETIME(6) 只保存微秒精度；返回与落库值保持一致，确保幂等重放记录完全相等。
        LocalDateTime executedAt = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.MICROS);
        jdbc.update("""
                INSERT INTO credential_key_reencryptions
                  (reencryption_id, actor_id, request_id, target_key_id, servers_reencrypted,
                   ai_configs_reencrypted, model_gateways_reencrypted, bootstrap_reencrypted,
                   already_current, executed_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, reencryptionId, actor, requestText, cipher.activeKeyId(),
                counters.serversReencrypted, counters.aiConfigsReencrypted,
                counters.modelGatewaysReencrypted, counters.bootstrapReencrypted,
                counters.alreadyCurrent, executedAt);
        return new Reencryption(reencryptionId, actor, cipher.activeKeyId(),
                counters.serversReencrypted, counters.aiConfigsReencrypted,
                counters.modelGatewaysReencrypted, counters.bootstrapReencrypted,
                counters.alreadyCurrent, executedAt);
    }

    private String reencryptServerValue(Long serverId, String credentialType,
            String oldEnvelope, Counters counters) {
        if (!hasText(oldEnvelope)) {
            return oldEnvelope;
        }
        if (!cipher.needsReencryption(oldEnvelope)) {
            counters.alreadyCurrent++;
            return oldEnvelope;
        }
        String plaintext = decryptOrFail(
                () -> cipher.decrypt(serverId, credentialType, oldEnvelope));
        return cipher.encrypt(serverId, credentialType, plaintext);
    }

    private String decryptOrFail(Supplier<String> decrypt) {
        try {
            return decrypt.get();
        } catch (IllegalArgumentException | IllegalStateException failure) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new ReencryptionProblem(CREDENTIAL_DECRYPT_FAILED));
        }
    }

    private long countPendingCiphertexts(String sql) {
        Long pending = jdbc.query(sql, rs -> {
            long count = 0;
            while (rs.next()) {
                if (cipher.needsReencryption(rs.getString(1))) {
                    count++;
                }
            }
            return count;
        });
        return pending == null ? 0 : pending;
    }

    private Reencryption findByRequest(long actor, String requestId, boolean forUpdate) {
        String sql = SELECT + " WHERE actor_id=? AND request_id=?"
                + (forUpdate ? " FOR UPDATE" : "");
        return jdbc.query(sql, (rs, row) -> map(rs), actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static Reencryption map(ResultSet rs) throws SQLException {
        return new Reencryption(
                rs.getString("reencryption_id"),
                rs.getLong("actor_id"),
                rs.getString("target_key_id"),
                rs.getLong("servers_reencrypted"),
                rs.getLong("ai_configs_reencrypted"),
                rs.getLong("model_gateways_reencrypted"),
                rs.getLong("bootstrap_reencrypted"),
                rs.getLong("already_current"),
                rs.getObject("executed_at", LocalDateTime.class));
    }

    private static final class Counters {
        private long serversReencrypted;
        private long aiConfigsReencrypted;
        private long modelGatewaysReencrypted;
        private long bootstrapReencrypted;
        private long alreadyCurrent;
    }

    private record ServerRow(long id, String password, String privateKey, String passphrase) {
    }

    private record UserAiRow(long id, long userId, String ciphertext) {
    }

    private record GatewayRow(long projectId, String ciphertext) {
    }

    private record BootstrapRow(long id, String ciphertext) {
    }
}
