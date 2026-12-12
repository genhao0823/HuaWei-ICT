package cloide.server.module.job;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Set;

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ProjectRun(String jobId, long projectId, long serverId, @JsonIgnore long createdBy,
        String repository, String commitSha, String snapshotId, String status, Integer exitCode, String output,
        OffsetDateTime createdAt, String cancelReason) {
    static final Set<String> TERMINAL = Set.of("succeeded", "failed", "cancelled", "uncertain");
    /** 作业截止时间：创建后 30 分钟，过了就不再派发。 */
    static final Duration DEADLINE = Duration.ofMinutes(30);
    /** 截止之后的宽限期，活跃作业超过它仍未回执则转 uncertain。 */
    static final Duration GRACE = Duration.ofMinutes(5);
    /** 服务端自动请求取消的原因：超过了截止时间。 */
    static final String CANCEL_DEADLINE_EXCEEDED = "deadline_exceeded";
    /** 服务端自动请求取消的原因：发起人已不能在这个节点上运行。 */
    static final String CANCEL_AUTHORIZATION_REVOKED = "authorization_revoked";
}
