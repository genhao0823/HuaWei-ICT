package cloide.server.module.job;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Set;

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ProjectRun(String jobId, long projectId, long serverId, @JsonIgnore long createdBy,
        String repository, String commitSha, String snapshotId, String status, Integer exitCode, String output,
        OffsetDateTime createdAt, String cancelReason, int actionVersion, String parameterDigest,
        OffsetDateTime deadlineAt, String environment) {
    static final Set<String> TERMINAL = Set.of("succeeded", "failed", "cancelled", "uncertain");
    /** 当前作业协议。创建时写入，之后不随协议升级改写历史作业。 */
    static final int ACTION_VERSION = 1;
    /** 作业截止时间：创建后 30 分钟，过了就不再派发。新作业把这个时刻冻进 deadline_at。 */
    static final Duration DEADLINE = Duration.ofMinutes(30);
    /** 一个中控实例持有某节点派发权的时间。到期后其它实例可以接管。 */
    static final Duration DISPATCH_LEASE = Duration.ofSeconds(30);
    /** 截止之后的宽限期，活跃作业超过它仍未回执则转 uncertain。 */
    static final Duration GRACE = Duration.ofMinutes(5);
    /** 服务端自动请求取消的原因：超过了截止时间。 */
    static final String CANCEL_DEADLINE_EXCEEDED = "deadline_exceeded";
    /** 服务端自动请求取消的原因：发起人已不能在这个节点上运行。 */
    static final String CANCEL_AUTHORIZATION_REVOKED = "authorization_revoked";
    /** 服务端自动请求取消的原因：节点正在排空，这笔作业还没开始。 */
    static final String CANCEL_NODE_DRAINING = "node_draining";
    /** 环境没有单独设置上限时允许的未终态作业数。 */
    static final int OPEN_QUOTA = 4;
    /** 单个环境允许设置的最高上限。 */
    static final int MAX_QUOTA = 32;

    /** 已冻结的截止时间。迁移前的作业没有这一列的值，仍按创建时间加 30 分钟。 */
    OffsetDateTime deadline() {
        return deadlineAt != null ? deadlineAt : createdAt.plus(DEADLINE);
    }

    /**
     * 参数摘要只覆盖目标节点、仓库、提交和快照。请求号是幂等键，不参与摘要。
     * 摘要不含输出和密钥。
     */
    static String digest(RunRequest request) {
        String snapshot = request.snapshotId() == null ? "" : request.snapshotId();
        String canonical = request.serverId() + "\n" + request.repository() + "\n"
                + request.commitSha() + "\n" + snapshot;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
