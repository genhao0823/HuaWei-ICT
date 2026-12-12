package cloide.server.module.admin.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.GlobalExceptionHandler;
import cloide.server.module.admin.service.AdminUserServiceImpl;
import cloide.server.module.auth.mapper.UserMapper;
import cloide.server.module.auth.service.UserService;
import cloide.server.security.JwtAuthenticationFilter;
import cloide.server.security.JwtTokenService;
import cloide.server.security.RedisTokenBlacklist;
import cloide.server.security.SecurityErrorHandler;
import cloide.server.config.AppProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员审核流转的串联回归（后端审计 #08）：真实过滤器、真实控制器与服务、真实 Mapper XML。
 *
 * <p>users 表的数据访问归 auth 模块，这里让 {@link UserService} 的两个审核方法直接落到真实的
 * {@code UserMapper.xml}；令牌签发和 Redis 黑名单用替身。管理接口的角色拦截在安全链上，
 * 独立装配的 MockMvc 不含安全链，所以令牌那一侧只验证过滤器的审核状态回查。</p>
 */
class AdminUserReviewFlowTests {

    private static final Instant TOKEN_EXPIRY = Instant.parse("2030-01-01T00:00:00Z");

    private SqlSession session;

    private MockMvc mvc;

    private long adminId;

    private long zoeId;

    @BeforeEach
    void setUp() throws Exception {
        PooledDataSource dataSource = new PooledDataSource(
                "org.h2.Driver", "jdbc:h2:mem:admin_review_flow;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS users");
            statement.execute("""
                    CREATE TABLE users (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        username VARCHAR(64) NOT NULL,
                        password_hash VARCHAR(100),
                        role VARCHAR(20) NOT NULL,
                        review_status VARCHAR(20) NOT NULL,
                        reviewed_by BIGINT,
                        reviewed_at TIMESTAMP,
                        created_at TIMESTAMP,
                        updated_at TIMESTAMP
                    )
                    """);
        }
        Environment environment = new Environment("test", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        configuration.addMapper(UserMapper.class);
        try (var mapperXml = Resources.getResourceAsReader("mapper/auth/UserMapper.xml")) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration,
                    "mapper/auth/UserMapper.xml", configuration.getSqlFragments()).parse();
        }
        session = new SqlSessionFactoryBuilder().build(configuration).openSession(true);
        UserMapper mapper = session.getMapper(UserMapper.class);
        try (var stmt = session.getConnection().createStatement()) {
            stmt.executeUpdate("INSERT INTO users (username, password_hash, role, review_status, created_at) VALUES "
                    + "('root', 'hash', 'admin', 'approved', CURRENT_TIMESTAMP), "
                    + "('zoe', 'hash', 'user', 'approved', CURRENT_TIMESTAMP)");
        }
        adminId = idOf("root");
        zoeId = idOf("zoe");

        UserService userService = mock(UserService.class);
        when(userService.getReviewUserById(anyLong()))
                .thenAnswer(invocation -> mapper.selectAuthenticationUserById(invocation.getArgument(0)));
        when(userService.updateReviewStatus(any(), any(), any(), any())).thenAnswer(invocation -> mapper.updateReviewStatus(
                invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)) == 1);
        JwtTokenService jwtTokenService = mock(JwtTokenService.class);
        when(jwtTokenService.parseToken("admin-token"))
                .thenReturn(new JwtTokenService.ParsedToken(adminId, "root", "admin-jti", TOKEN_EXPIRY));
        when(jwtTokenService.parseToken("zoe-token"))
                .thenReturn(new JwtTokenService.ParsedToken(zoeId, "zoe", "zoe-jti", TOKEN_EXPIRY));
        // 未启用 Redis 黑名单：ObjectProvider 返回空。
        ObjectProvider<RedisTokenBlacklist> blacklist = mock(ObjectProvider.class);
        ObjectProvider<AppProperties> properties = mock(ObjectProvider.class);
        mvc = MockMvcBuilders
                .standaloneSetup(new AdminUserController(new AdminUserServiceImpl(userService)), new MeController())
                .setControllerAdvice(new GlobalExceptionHandler(60L))
                // 独立装配不含安全链，@AuthenticationPrincipal 的解析器要自己注册；
                // 不注册时它会被当成模型属性，从路径变量里绑定出一个假的 operator。
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .addFilters(new JwtAuthenticationFilter(jwtTokenService, mapper,
                        new SecurityErrorHandler(new ObjectMapper()), blacklist, properties))
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        session.close();
    }

    /** 拒绝一个已通过审核的普通用户就是停用：接口 200，状态落库，该用户手里的令牌随即 401。 */
    @Test
    void rejectingApprovedUserShouldDisableThemAndInvalidateTheirToken() throws Exception {
        mvc.perform(get("/probe/me").header("Authorization", "Bearer zoe-token")).andExpect(status().isOk());

        mvc.perform(put("/api/admin/users/" + zoeId + "/reject").header("Authorization", "Bearer admin-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.reviewStatus").value("rejected"));

        assertEquals("rejected", scalar("SELECT review_status FROM users WHERE id = " + zoeId));
        assertEquals(adminId, scalar("SELECT reviewed_by FROM users WHERE id = " + zoeId));
        mvc.perform(get("/probe/me").header("Authorization", "Bearer zoe-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
        // 已停用的用户再拒绝一次没有状态变化，返回 409。
        mvc.perform(put("/api/admin/users/" + zoeId + "/reject").header("Authorization", "Bearer admin-token"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(40900));
    }

    /** 被拒绝的用户重新通过审核：接口 200，令牌恢复可用。 */
    @Test
    void approvingRejectedUserShouldRestoreTheirToken() throws Exception {
        execute("UPDATE users SET review_status = 'rejected' WHERE id = " + zoeId);
        mvc.perform(get("/probe/me").header("Authorization", "Bearer zoe-token"))
                .andExpect(status().isUnauthorized());

        mvc.perform(put("/api/admin/users/" + zoeId + "/approve").header("Authorization", "Bearer admin-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.reviewStatus").value("approved"));

        assertEquals("approved", scalar("SELECT review_status FROM users WHERE id = " + zoeId));
        mvc.perform(get("/probe/me").header("Authorization", "Bearer zoe-token")).andExpect(status().isOk());
    }

    /** 批量拒绝与单个接口同口径：已通过审核的被停用，管理员不受影响并计入失败。 */
    @Test
    void batchRejectShouldDisableApprovedUsersOnly() throws Exception {
        mvc.perform(put("/api/admin/users/batch-reject")
                        .header("Authorization", "Bearer admin-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_ids\":[" + adminId + "," + zoeId + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.processed").value(1))
                .andExpect(jsonPath("$.data.failed").value(1))
                .andExpect(jsonPath("$.data.failed_ids[0]").value(adminId));

        assertEquals("approved", scalar("SELECT review_status FROM users WHERE id = " + adminId));
        assertEquals("rejected", scalar("SELECT review_status FROM users WHERE id = " + zoeId));
        mvc.perform(get("/probe/me").header("Authorization", "Bearer zoe-token"))
                .andExpect(status().isUnauthorized());
    }

    /** 只用来验证令牌是否仍被过滤器接受；真实接口的角色拦截在安全链上，不在这里重复。 */
    @RestController
    static class MeController {

        @GetMapping("/probe/me")
        String me() {
            return "ok";
        }
    }

    private long idOf(String username) throws Exception {
        return (Long) scalar("SELECT id FROM users WHERE username = '" + username + "'");
    }

    private Object scalar(String sql) throws Exception {
        try (var stmt = session.getConnection().createStatement(); var rs = stmt.executeQuery(sql)) {
            rs.next();
            return rs.getObject(1);
        }
    }

    private void execute(String sql) throws Exception {
        try (var stmt = session.getConnection().createStatement()) {
            stmt.executeUpdate(sql);
        }
    }
}
