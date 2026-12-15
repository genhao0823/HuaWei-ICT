-- 发布上声明的库结构步骤。中控不执行这些 SQL，只按声明拒绝乱序的收缩和收缩之后的回滚。
ALTER TABLE project_releases
    ADD COLUMN migration_phase VARCHAR(16) NOT NULL DEFAULT 'none' COMMENT 'none 不改结构，expand 只加兼容列，contract 收缩旧结构';
