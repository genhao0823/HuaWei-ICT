package cloide.server.module.server.service;

import org.springframework.jdbc.core.JdbcTemplate;

/** 节点是否正在排空。各派发入口共用这一次读取，不把新列加进 servers。 */
public final class ServerDrains {
    /** 尚未开始的工作被取消时写下的原因。 */
    public static final String REASON = "node_draining";

    private ServerDrains() {
    }

    public static boolean active(JdbcTemplate jdbc, long serverId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM server_drains WHERE server_id=?", Integer.class, serverId);
        return count != null && count > 0;
    }
}
