package cloide.server.module.job;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.time.OffsetDateTime;

/** 一个项目环境当前的作业配额。source 为 default 时还没有人改过，updatedBy 和 updatedAt 为空。 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record JobQuota(long projectId, String environment, int maxOpen, int open, String source,
        Long updatedBy, OffsetDateTime updatedAt) { }
