package cloide.server.module.repository;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 记录 GitHub App 凭据核验结果；只保存公钥指纹和来源标记，不接触或返回秘密值。 */
@Service
public class GitHubCredentialService {
    public record Check(String checkId, long actorId, boolean appConfigured, boolean privateKeyReadable,
            String privateKeyFingerprint, boolean webhookSecretReady, List<String> webhookSecretSources,
            LocalDateTime checkedAt) {}

    private static final String SELECT = """
            SELECT check_id,actor_id,app_configured,private_key_readable,private_key_fingerprint,
                   webhook_secret_ready,webhook_secret_sources,checked_at
            FROM github_app_credential_checks
            """;

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final GitHubApp github;
    private final Clock clock;

    public GitHubCredentialService(JdbcTemplate jdbc, ProjectAccess access, GitHubApp github, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.github = github;
        this.clock = clock;
    }

    @Transactional
    public Check check(UUID requestId) {
        access.requireAdmin();
        if (requestId == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        long actor = access.principal().id();
        var existing = findByRequest(actor, requestId.toString());
        if (existing != null) {
            return existing;
        }
        GitHubApp.Credentials credentials = github.inspectCredentials();
        String checkId = UUID.randomUUID().toString();
        LocalDateTime checkedAt = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.update("""
                    INSERT INTO github_app_credential_checks
                      (check_id,actor_id,request_id,app_configured,private_key_readable,private_key_fingerprint,
                       webhook_secret_ready,webhook_secret_sources,checked_at)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, checkId, actor, requestId.toString(), credentials.appConfigured() ? 1 : 0,
                    credentials.privateKeyReadable() ? 1 : 0, credentials.privateKeyFingerprint(),
                    credentials.webhookSecretReady() ? 1 : 0,
                    String.join(",", credentials.webhookSecretSources()), checkedAt);
        } catch (DuplicateKeyException raced) {
            Check again = findByRequest(actor, requestId.toString());
            if (again != null) {
                return again;
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return findById(actor, checkId);
    }

    public List<Check> list() {
        access.requireAdmin();
        return jdbc.query(SELECT + " ORDER BY id DESC LIMIT 50", (rs, row) -> map(rs));
    }

    private Check findByRequest(long actor, String requestId) {
        return jdbc.query(SELECT + " WHERE actor_id=? AND request_id=?", (rs, row) -> map(rs), actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private Check findById(long actor, String checkId) {
        return jdbc.query(SELECT + " WHERE actor_id=? AND check_id=?", (rs, row) -> map(rs), actor, checkId)
                .stream().findFirst().orElse(null);
    }

    private static Check map(ResultSet rs) throws SQLException {
        String sources = rs.getString("webhook_secret_sources");
        List<String> labels = sources == null || sources.isBlank()
                ? List.of() : Arrays.stream(sources.split(",")).filter(s -> !s.isBlank()).toList();
        return new Check(rs.getString("check_id"), rs.getLong("actor_id"), bool(rs, "app_configured"),
                bool(rs, "private_key_readable"), rs.getString("private_key_fingerprint"),
                bool(rs, "webhook_secret_ready"), labels,
                rs.getObject("checked_at", LocalDateTime.class));
    }

    private static boolean bool(ResultSet rs, String column) throws SQLException {
        Object raw = rs.getObject(column);
        if (raw instanceof Boolean value) {
            return value;
        }
        return raw instanceof Number number && number.intValue() != 0;
    }
}
