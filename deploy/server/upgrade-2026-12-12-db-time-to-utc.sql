-- ---------------------------------------------------------------------------
-- 可选脚本：把升级前由数据库生成的时间列平移到 UTC（后端审计 #09，2026-12-12 起）
-- ---------------------------------------------------------------------------
--
-- 背景：从这个版本起，应用把数据库会话时区固定为 UTC，数据库生成的时间（列默认值
--       CURRENT_TIMESTAMP、ON UPDATE CURRENT_TIMESTAMP、SQL 里的 NOW()）都是 UTC。
--       升级前的部署如果 MySQL 默认时区是 Asia/Shanghai（Docker Compose 默认就是），
--       这些列存的是上海墙上时间，比真实时间快 8 小时。本脚本把它们减 8 小时。
--
-- 先判断要不要执行（用 mysql 客户端直接连库，不要经过应用）：
--     SELECT TIMESTAMPDIFF(HOUR, UTC_TIMESTAMP(), NOW());
--   返回 0        不需要执行。
--   返回 8        需要执行。
--   返回其它值    把下面的 INTERVAL 8 HOUR 改成对应的小时数再执行。只有该时区全年偏移固定
--                 才适用；有夏令时的时区不能整体平移，不要使用本脚本。
--
-- 数据层面的佐证（修复前大于 0，修复后等于 0；前提是表里有最近写入的行）：
--     SELECT COUNT(*) FROM metrics WHERE created_at > UTC_TIMESTAMP();
--
-- 处理范围：40 个「只由数据库生成、应用从不显式写入」的列，范围按当前代码确定。
--       应用自己写入的时间列本来就是 UTC，不在这里，也不能改。
--
-- 执行时机：必须在旧版本已经停止、新版本还没启动之间执行。
--       新版本写入的行已经是 UTC，脚本执行过之后不能再执行第二次，否则这些行会慢 8 小时。
--
-- 执行步骤（顺序不能变）：
--   1) 停止应用：systemctl stop cloide-server
--   2) 按《备份与恢复手册》完成数据库备份，并确认备份可用
--   3) mysql -u <用户> -p <库名> 进入交互式会话，执行：
--        SOURCE deploy/server/upgrade-2026-12-12-db-time-to-utc.sql;
--   4) 脚本开启事务，结尾没有 COMMIT。核对最后的预览结果：
--        有问题执行 ROLLBACK；不执行 COMMIT 就退出会话，同样回滚。
--   5) 确认无误后执行 COMMIT，再启动新版本。
--
-- 执行过本脚本后，不要再回滚到本次升级之前的 JAR：旧版本会继续按服务器时区写数据库时间，
--       和修复过的行口径不一。确需回滚时，连同数据库一起从备份恢复。
--
-- 大表：metrics、message_outbox、message_consume_records、ai_command_runs 可能有很多行。
--       开头的查询会列出各表行数。不想在一次事务里改这么多行，可以跳过它们的 UPDATE：
--       这几张表的时间只用于保留期清理，偏 8 小时只是多保留 8 小时。
--       跳过之后不要再单独补执行，除非同样停应用并备份。

SET SESSION SQL_SAFE_UPDATES = 0;

START TRANSACTION;

-- 执行前先看行数，决定是否跳过大表。
SELECT 'metrics' AS table_name, COUNT(*) AS rows_in_table FROM metrics
UNION ALL SELECT 'message_outbox', COUNT(*) FROM message_outbox
UNION ALL SELECT 'message_consume_records', COUNT(*) FROM message_consume_records
UNION ALL SELECT 'ai_command_runs', COUNT(*) FROM ai_command_runs;

-- 平移：每条只改一个列。显式赋值时 ON UPDATE CURRENT_TIMESTAMP 不会再次触发。
UPDATE ai_command_runs                SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE ai_user_provider_configs       SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE ai_user_provider_configs       SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE alert_notifications            SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE alert_notifications            SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE alert_records                  SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE alert_records                  SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE alert_rules                    SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE alert_rules                    SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE alert_states                   SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE alert_states                   SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE auth_bootstrap_state           SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE auth_bootstrap_state           SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE commands                       SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE commands                       SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE github_deliveries              SET received_at = received_at - INTERVAL 8 HOUR;
UPDATE message_consume_records        SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE message_consume_records        SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE message_outbox                 SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE message_outbox                 SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE metrics                        SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE metrics_ingestions             SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE oidc_account_mappings          SET assigned_at = assigned_at - INTERVAL 8 HOUR;
UPDATE project_coding_decisions       SET decided_at = decided_at - INTERVAL 8 HOUR;
UPDATE project_coding_tasks           SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE project_model_gateways         SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE project_model_gateways         SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE project_repository_bindings    SET linked_at = linked_at - INTERVAL 8 HOUR;
UPDATE projects                       SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE repository_idempotent_requests SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE repository_source_policies     SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE servers                        SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE servers                        SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE ssh_sessions                   SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE ssh_sessions                   SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE terminal_sessions              SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE terminal_sessions              SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE users                          SET created_at = created_at - INTERVAL 8 HOUR;
UPDATE users                          SET updated_at = updated_at - INTERVAL 8 HOUR;
UPDATE workspaces                     SET created_at = created_at - INTERVAL 8 HOUR;

-- 预览：每个列的行数和最早、最晚的时间。latest 不应晚于 UTC_TIMESTAMP()。
SELECT 'ai_command_runs.updated_at' AS shifted_column, COUNT(updated_at) AS non_null_values, MIN(updated_at) AS earliest, MAX(updated_at) AS latest FROM ai_command_runs
UNION ALL SELECT 'ai_user_provider_configs.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM ai_user_provider_configs
UNION ALL SELECT 'ai_user_provider_configs.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM ai_user_provider_configs
UNION ALL SELECT 'alert_notifications.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM alert_notifications
UNION ALL SELECT 'alert_notifications.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM alert_notifications
UNION ALL SELECT 'alert_records.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM alert_records
UNION ALL SELECT 'alert_records.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM alert_records
UNION ALL SELECT 'alert_rules.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM alert_rules
UNION ALL SELECT 'alert_rules.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM alert_rules
UNION ALL SELECT 'alert_states.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM alert_states
UNION ALL SELECT 'alert_states.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM alert_states
UNION ALL SELECT 'auth_bootstrap_state.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM auth_bootstrap_state
UNION ALL SELECT 'auth_bootstrap_state.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM auth_bootstrap_state
UNION ALL SELECT 'commands.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM commands
UNION ALL SELECT 'commands.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM commands
UNION ALL SELECT 'github_deliveries.received_at', COUNT(received_at), MIN(received_at), MAX(received_at) FROM github_deliveries
UNION ALL SELECT 'message_consume_records.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM message_consume_records
UNION ALL SELECT 'message_consume_records.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM message_consume_records
UNION ALL SELECT 'message_outbox.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM message_outbox
UNION ALL SELECT 'message_outbox.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM message_outbox
UNION ALL SELECT 'metrics.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM metrics
UNION ALL SELECT 'metrics_ingestions.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM metrics_ingestions
UNION ALL SELECT 'oidc_account_mappings.assigned_at', COUNT(assigned_at), MIN(assigned_at), MAX(assigned_at) FROM oidc_account_mappings
UNION ALL SELECT 'project_coding_decisions.decided_at', COUNT(decided_at), MIN(decided_at), MAX(decided_at) FROM project_coding_decisions
UNION ALL SELECT 'project_coding_tasks.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM project_coding_tasks
UNION ALL SELECT 'project_model_gateways.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM project_model_gateways
UNION ALL SELECT 'project_model_gateways.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM project_model_gateways
UNION ALL SELECT 'project_repository_bindings.linked_at', COUNT(linked_at), MIN(linked_at), MAX(linked_at) FROM project_repository_bindings
UNION ALL SELECT 'projects.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM projects
UNION ALL SELECT 'repository_idempotent_requests.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM repository_idempotent_requests
UNION ALL SELECT 'repository_source_policies.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM repository_source_policies
UNION ALL SELECT 'servers.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM servers
UNION ALL SELECT 'servers.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM servers
UNION ALL SELECT 'ssh_sessions.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM ssh_sessions
UNION ALL SELECT 'ssh_sessions.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM ssh_sessions
UNION ALL SELECT 'terminal_sessions.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM terminal_sessions
UNION ALL SELECT 'terminal_sessions.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM terminal_sessions
UNION ALL SELECT 'users.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM users
UNION ALL SELECT 'users.updated_at', COUNT(updated_at), MIN(updated_at), MAX(updated_at) FROM users
UNION ALL SELECT 'workspaces.created_at', COUNT(created_at), MIN(created_at), MAX(created_at) FROM workspaces;

-- 核对后执行 COMMIT;（或 ROLLBACK;）。本脚本故意不含 COMMIT。
