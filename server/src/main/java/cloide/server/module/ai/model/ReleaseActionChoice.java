package cloide.server.module.ai.model;

/** 模型对一份已给出的发布名单所作的选择。发布编号是否在名单里由调用方再核对。 */
public record ReleaseActionChoice(String action, String releaseId, String summary, String rationale) {}
