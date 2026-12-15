-- A3：工作区保存相对 HEAD 的已跟踪差异，供所有者在换基线前查阅。未跟踪文件内容不入库。
ALTER TABLE workspaces
    ADD COLUMN working_tree_diff MEDIUMTEXT NULL COMMENT '相对 HEAD 的已跟踪差异，应用层上限 65536 字符；未采集为空';
ALTER TABLE workspaces
    ADD COLUMN working_tree_diff_truncated TINYINT(1) NULL COMMENT '1 表示差异被截断或不是完整原文，0 表示已采全，空表示未采集';
