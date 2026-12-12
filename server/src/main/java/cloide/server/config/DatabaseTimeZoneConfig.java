package cloide.server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 启动时校验数据库时区（后端审计 #09），校验逻辑在 {@link DatabaseTimeZoneGuard}。
 *
 * <p>沿用 {@link AesGcmKeyConfig}、{@link JwtKeyConfig} 的写法：在 Bean 创建期校验，
 * 不满足就抛 {@link IllegalStateException}，应用拒绝启动。整上下文测试把 {@link JdbcTemplate}
 * 换成了替身，查询返回 0，自检按通过处理。</p>
 */
@Configuration
public class DatabaseTimeZoneConfig {

    /**
     * 校验应用连接池的会话时区与驱动连接时区。
     *
     * @param jdbcTemplate 应用连接池上的 JdbcTemplate
     * @return 自检结果
     */
    @Bean("databaseTimeZoneVerified")
    public DatabaseTimeZoneGuard.Verified databaseTimeZoneVerified(JdbcTemplate jdbcTemplate) {
        return DatabaseTimeZoneGuard.verify(jdbcTemplate);
    }
}
