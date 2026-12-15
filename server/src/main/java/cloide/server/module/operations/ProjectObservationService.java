package cloide.server.module.operations;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 只接受已认证节点为自身分配项目上报的应用观测；同一观测号重放参数一致返回原结果。 */
@Service
public class ProjectObservationService {
    public record Batch(@NotNull @Size(min = 1, max = 50) List<@Valid Observation> observations) {}

    public record Observation(@NotNull UUID observationId, @Positive long projectId,
            @NotBlank @Size(max = 20) String environment, @NotBlank @Size(max = 64) String service,
            @NotBlank @Pattern(regexp = "error_rate|backlog|node_log") String kind,
            @DecimalMin("0") @DecimalMax("1000000000") BigDecimal value,
            @Size(max = 4000) String text, @NotNull OffsetDateTime observedAt) {}

    public record Reported(int accepted, int replayed) {}

    private record Stored(long projectId, long serverId, String environment, String service, String kind,
            BigDecimal value, String logExcerpt, LocalDateTime observedAt) {}

    private static final Duration FUTURE_SKEW = Duration.ofMinutes(5);
    private static final Duration MAX_AGE = Duration.ofDays(30);
    private static final BigDecimal MAX_BACKLOG = BigDecimal.valueOf(1_000_000_000L);

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public ProjectObservationService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional
    public Reported report(long serverId, Batch batch) {
        if (serverId < 1 || batch == null || batch.observations() == null
                || batch.observations().isEmpty() || batch.observations().size() > 50) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Instant now = clock.instant();
        int accepted = 0;
        int replayed = 0;
        for (Observation observation : batch.observations()) {
            Validated checked = validate(serverId, observation, now);
            Integer assigned = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM project_nodes n JOIN servers s ON s.id=n.server_id AND s.deleted=0
                    WHERE n.project_id=? AND n.server_id=? AND n.environment=?
                    """, Integer.class, checked.projectId(), serverId, checked.environment());
            if (assigned == null || assigned == 0) {
                throw new BusinessException(ErrorCode.FORBIDDEN);
            }
            Stored existing = find(observation.observationId().toString());
            if (existing != null) {
                if (!matches(existing, serverId, checked)) {
                    throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
                }
                replayed++;
                continue;
            }
            try {
                jdbc.update("""
                        INSERT INTO project_runtime_observations
                          (observation_id,project_id,server_id,environment,service,kind,numeric_value,log_excerpt,
                           observed_at,created_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?)
                        """, observation.observationId().toString(), checked.projectId(), serverId,
                        checked.environment(), checked.service(), checked.kind(), checked.numericValue(),
                        checked.logExcerpt(), checked.observedAt(),
                        LocalDateTime.ofInstant(now, ZoneOffset.UTC));
                accepted++;
            } catch (DuplicateKeyException raced) {
                Stored again = find(observation.observationId().toString());
                if (again != null && matches(again, serverId, checked)) {
                    replayed++;
                    continue;
                }
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
        }
        return new Reported(accepted, replayed);
    }

    private Validated validate(long serverId, Observation observation, Instant now) {
        if (observation == null || observation.observationId() == null || observation.projectId() < 1
                || observation.observedAt() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (!List.of("dev", "test", "prod").contains(observation.environment())
                || observation.service() == null || observation.service().isBlank()
                || observation.service().chars().anyMatch(c -> c < 0x20)
                || observation.service().length() > 64) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Instant observed = observation.observedAt().toInstant();
        if (observed.isAfter(now.plus(FUTURE_SKEW)) || observed.isBefore(now.minus(MAX_AGE))) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        LocalDateTime observedUtc = LocalDateTime.ofInstant(observed, ZoneOffset.UTC);
        String kind = observation.kind();
        BigDecimal value = observation.value();
        String text = observation.text();
        if ("error_rate".equals(kind)) {
            if (value == null || value.compareTo(BigDecimal.ZERO) < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0
                    || value.stripTrailingZeros().scale() > 6 || notBlank(text)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            return new Validated(observation.projectId(), observation.environment(), observation.service(), kind,
                    value, null, observedUtc);
        }
        if ("backlog".equals(kind)) {
            if (value == null || value.compareTo(BigDecimal.ZERO) < 0 || value.compareTo(MAX_BACKLOG) > 0
                    || value.stripTrailingZeros().scale() > 0 || notBlank(text)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            return new Validated(observation.projectId(), observation.environment(), observation.service(), kind,
                    value, null, observedUtc);
        }
        if ("node_log".equals(kind)) {
            if (value != null || text == null || text.isBlank() || text.length() > 4000) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            String redacted = DiagnosisLogExcerpt.redact(text);
            if (redacted.isBlank()) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            return new Validated(observation.projectId(), observation.environment(), observation.service(), kind,
                    null, redacted, observedUtc);
        }
        throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private Stored find(String observationId) {
        return jdbc.query("""
                SELECT project_id,server_id,environment,service,kind,numeric_value,log_excerpt,observed_at
                FROM project_runtime_observations WHERE observation_id=?
                """, (rs, row) -> map(rs), observationId).stream().findFirst().orElse(null);
    }

    private static Stored map(ResultSet rs) throws SQLException {
        return new Stored(rs.getLong("project_id"), rs.getLong("server_id"), rs.getString("environment"),
                rs.getString("service"), rs.getString("kind"), rs.getBigDecimal("numeric_value"),
                rs.getString("log_excerpt"), rs.getObject("observed_at", LocalDateTime.class));
    }

    private static boolean matches(Stored existing, long serverId, Validated incoming) {
        return existing.projectId() == incoming.projectId() && existing.serverId() == serverId
                && Objects.equals(existing.environment(), incoming.environment())
                && Objects.equals(existing.service(), incoming.service())
                && Objects.equals(existing.kind(), incoming.kind())
                && Objects.equals(existing.logExcerpt(), incoming.logExcerpt())
                && Objects.equals(existing.observedAt(), incoming.observedAt())
                && (existing.value() == null ? incoming.numericValue() == null
                        : incoming.numericValue() != null && existing.value().compareTo(incoming.numericValue()) == 0);
    }

    private record Validated(long projectId, String environment, String service, String kind,
            BigDecimal numericValue, String logExcerpt, LocalDateTime observedAt) {}
}
