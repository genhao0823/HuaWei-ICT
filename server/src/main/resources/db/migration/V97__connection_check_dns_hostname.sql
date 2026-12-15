-- 连接检查允许备份回执上报 DNS 主机名，监听地址列放宽到域名最大长度。
-- 中控只做语法校验，节点拨测时解析并要求所有解析结果都是回环或内网地址。
ALTER TABLE project_connection_checks
    MODIFY COLUMN listen_host VARCHAR(253) NOT NULL COMMENT '冻结的监听地址或 DNS 主机名';
