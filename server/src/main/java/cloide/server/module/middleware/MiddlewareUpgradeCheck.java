package cloide.server.module.middleware;

/** 一次升级前检查的记录。它不表示升级已经开始。 */
public record MiddlewareUpgradeCheck(long id, long projectId, long instanceId, long actorId,
        String backupOperationId, String restoreOperationId, String productImage, String recordedAt) {}
