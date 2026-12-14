-- 制品登记时记下源节点当时上报的架构。人工上传和更早的行保持空，不按节点当前报告回填。
ALTER TABLE project_artifacts
    ADD COLUMN source_arch VARCHAR(64) NULL COMMENT '源节点登记时上报的架构；人工上传和未上报时为空';
