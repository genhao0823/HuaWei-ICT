-- A3：未跟踪文件只保存路径和 lstat 字节数。文件内容不入库。旧上报留空，表示当时没有采集大小。
ALTER TABLE workspaces
    ADD COLUMN working_tree_untracked_files TEXT NULL COMMENT '未跟踪文件的路径和字节数，JSON 数组，未采集为空';
