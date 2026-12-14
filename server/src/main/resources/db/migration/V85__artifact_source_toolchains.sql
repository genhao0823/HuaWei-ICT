-- 制品登记时记下源节点当时上报的工具链标签。人工上传、未上报和损坏的报告保持空，不按节点当前报告回填。
ALTER TABLE project_artifacts
    ADD COLUMN source_toolchains VARCHAR(4096) NULL COMMENT '源节点登记时上报的工具链标签 JSON 数组；人工上传和未上报时为空';
