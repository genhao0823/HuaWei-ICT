package cloide.server.module.system;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 平台数据库凭据从文件热重载到 HikariCP 连接池；只保存重载审计，不保存或返回密码。 */
@Service
public class DatabaseCredentialService {
    public record Rotation(String rotationId, long actorId, boolean changed, LocalDateTime rotatedAt) {}

    public record CredentialProblem(String reason) {}

    private static final String SELECT = """
            SELECT rotation_id,actor_id,changed,rotated_at
            FROM database_credential_rotations
            """;

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final Clock clock;
    private final String credentialFile;

    @Autowired
    public DatabaseCredentialService(DataSource dataSource, JdbcTemplate jdbc, ProjectAccess access, Clock clock,
            @Value("${cloide.database.credential-file:}") String credentialFile) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
        this.credentialFile = credentialFile == null ? "" : credentialFile;
    }

    public Rotation reload(UUID requestId) {
        access.requireAdmin();
        if (requestId == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        long actor = access.principal().id();
        Rotation existing = findByRequest(actor, requestId.toString());
        if (existing != null) {
            return existing;
        }
        boolean changed = applySecret();
        String rotationId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.update("""
                    INSERT INTO database_credential_rotations
                      (rotation_id,actor_id,request_id,changed,rotated_at)
                    VALUES (?,?,?,?,?)
                    """, rotationId, actor, requestId.toString(), changed ? 1 : 0, now);
        } catch (DuplicateKeyException raced) {
            Rotation again = findByRequest(actor, requestId.toString());
            if (again != null) {
                return again;
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return new Rotation(rotationId, actor, changed, now);
    }

    public List<Rotation> list() {
        access.requireAdmin();
        return jdbc.query(SELECT + " ORDER BY id DESC LIMIT 50", (rs, row) -> map(rs));
    }

    private boolean applySecret() {
        String secret = readSecret();
        if (!(dataSource instanceof HikariDataSource hikari)
                || !(hikari.getHikariConfigMXBean() instanceof HikariConfig config)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new CredentialProblem("datasource_not_hikari"));
        }
        String previous = config.getPassword();
        boolean changed = !secret.equals(previous);
        config.setPassword(secret);
        HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
        if (pool != null) {
            pool.softEvictConnections();
        }
        try (Connection connection = hikari.getConnection()) {
            if (!connection.isValid(2)) {
                throw new SQLException("database connection validation returned false");
            }
        } catch (SQLException | RuntimeException error) {
            config.setPassword(previous);
            if (pool != null) {
                pool.softEvictConnections();
            }
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new CredentialProblem("database_credential_rejected"));
        }
        return changed;
    }

    private String readSecret() {
        if (credentialFile == null || credentialFile.isBlank()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new CredentialProblem("credential_file_not_configured"));
        }
        String secret;
        try {
            Path path = Path.of(credentialFile);
            if (!path.isAbsolute()) {
                throw new IOException("credential file path must be absolute");
            }
            secret = Files.readString(path).strip();
        } catch (IOException | RuntimeException invalid) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new CredentialProblem("credential_file_unreadable"));
        }
        if (secret.isEmpty() || secret.length() > 256
                || secret.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT,
                    new CredentialProblem("credential_invalid"));
        }
        return secret;
    }

    private Rotation findByRequest(long actor, String requestId) {
        return jdbc.query(SELECT + " WHERE actor_id=? AND request_id=?", (rs, row) -> map(rs), actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private static Rotation map(java.sql.ResultSet rs) throws SQLException {
        Object raw = rs.getObject("changed");
        boolean changed = raw instanceof Boolean value ? value : raw instanceof Number number && number.intValue() != 0;
        return new Rotation(rs.getString("rotation_id"), rs.getLong("actor_id"), changed,
                rs.getObject("rotated_at", LocalDateTime.class));
    }
}
