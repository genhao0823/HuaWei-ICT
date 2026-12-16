package cloide.server.module.auth.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import cloide.server.common.sql.SqlLikeEscaper;
import cloide.server.security.JwtAuthenticationFilter;
import cloide.server.security.JwtTokenService;
import cloide.server.security.RedisTokenBlacklist;
import cloide.server.security.SecurityErrorHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 验证待审核用户分页/搜索、审核流转 Mapper 的真实参数绑定：keyword 模糊过滤 +
 * MyBatis-Plus 分页拦截器的 COUNT/LIMIT。
 */
class UserMapperMybatisTests {

    private static final LocalDateTime REVIEWED_AT = LocalDateTime.of(2026, 1, 1, 0, 0);

    private SqlSessionFactory sqlSessionFactory;

    @BeforeEach
    void setUp() throws Exception {
        PooledDataSource dataSource = new PooledDataSource(
                "org.h2.Driver", "jdbc:h2:mem:user_mapper;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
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
        // 与生产 MybatisPlusConfig 同款分页拦截器，方言按测试库使用 H2。
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.H2));
        configuration.addInterceptor(interceptor);
        configuration.addMapper(UserMapper.class);
        try (var mapperXml = Resources.getResourceAsReader("mapper/auth/UserMapper.xml")) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(mapperXml, configuration,
                    "mapper/auth/UserMapper.xml", configuration.getSqlFragments()).parse();
        }
        sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    /** 无关键字分页：status=pending 过滤 + LIMIT 分页。 */
    @Test
    void pageUsersWithPendingStatusShouldLimitRows() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertPending(mapper, "alice");
            insertPending(mapper, "bob");
            insertPending(mapper, "carol");
            insertReview(mapper, "zoe");

            Page<cloide.server.module.auth.entity.UserEntity> pager = new Page<>(1, 2);
            List<cloide.server.module.auth.entity.UserEntity> page =
                    mapper.selectPageUsers(pager, "pending", null);

            assertEquals(2, page.size());
            // 管理视图统一 created_at DESC:后插入的 carol/bob 在前。
            assertEquals("carol", page.get(0).getUsername());
            assertEquals("bob", page.get(1).getUsername());
            assertEquals(3, pager.getTotal()); // zoe 已审核不计入 pending
        }
    }

    /** status=approved 过滤：只返回已审核用户。 */
    @Test
    void pageUsersWithApprovedStatusShouldFilter() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertPending(mapper, "alice");
            insertReview(mapper, "zoe");

            Page<cloide.server.module.auth.entity.UserEntity> pager = new Page<>(1, 20);
            List<cloide.server.module.auth.entity.UserEntity> page =
                    mapper.selectPageUsers(pager, "approved", null);

            assertEquals(1, page.size());
            assertEquals("zoe", page.get(0).getUsername());
            assertEquals(1, pager.getTotal());
        }
    }

    /** status 为空时不过滤：全部普通用户计入 total。 */
    @Test
    void pageUsersWithoutStatusShouldReturnAll() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertPending(mapper, "alice");
            insertReview(mapper, "zoe");

            Page<cloide.server.module.auth.entity.UserEntity> pager = new Page<>(1, 20);
            mapper.selectPageUsers(pager, null, null);

            assertEquals(2, pager.getTotal());
        }
    }

    /** keyword 模糊过滤：匹配中断且仅返回匹配数。 */
    @Test
    void pageUsersWithKeywordShouldFilterByUsername() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertPending(mapper, "alice");
            insertPending(mapper, "bob");

            Page<cloide.server.module.auth.entity.UserEntity> pager = new Page<>(1, 20);
            List<cloide.server.module.auth.entity.UserEntity> page =
                    mapper.selectPageUsers(pager, null, "li");

            assertEquals(1, page.size());
            assertEquals("alice", page.get(0).getUsername());
            assertEquals(1, pager.getTotal());
        }
    }

    /** %、!、_ 经业务层转义后都只能匹配字面值，不能继续充当 LIKE 模式。 */
    @ParameterizedTest
    @MethodSource("literalLikeKeywords")
    void pageUsersWithEscapedKeywordShouldMatchMetacharactersLiterally(
            String literal, String matchingUsername, String nonMatchingUsername) throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertPending(mapper, matchingUsername);
            insertPending(mapper, nonMatchingUsername);

            Page<cloide.server.module.auth.entity.UserEntity> pager = new Page<>(1, 20);
            List<cloide.server.module.auth.entity.UserEntity> page = mapper.selectPageUsers(
                    pager, null, SqlLikeEscaper.escape(literal));

            assertEquals(List.of(matchingUsername), page.stream().map(
                    cloide.server.module.auth.entity.UserEntity::getUsername).toList());
            assertEquals(1, pager.getTotal());
        }
    }

    private static java.util.stream.Stream<Arguments> literalLikeKeywords() {
        return java.util.stream.Stream.of(
                Arguments.of("%", "alice%admin", "alice-admin"),
                Arguments.of("!", "bob!admin", "bob-admin"),
                Arguments.of("_", "carol_admin", "carol-admin"));
    }

    /** 后端审计 #08：审核可以撤回，已通过审核的普通用户可以被拒绝（停用）。 */
    @Test
    void updateReviewStatusShouldAllowApprovedToBeRejected() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertReview(mapper, "zoe");

            assertEquals(1, mapper.updateReviewStatus(idOf("zoe"), "rejected", 1L, REVIEWED_AT));
            assertEquals("rejected", reviewStatusOf("zoe"));
        }
    }

    /** 后端审计 #08：被拒绝的用户可以重新通过审核。 */
    @Test
    void updateReviewStatusShouldAllowRejectedToBeApproved() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertPending(mapper, "zoe");
            execute("UPDATE users SET review_status = 'rejected' WHERE username = 'zoe'");

            assertEquals(1, mapper.updateReviewStatus(idOf("zoe"), "approved", 1L, REVIEWED_AT));
            assertEquals("approved", reviewStatusOf("zoe"));
        }
    }

    /** 后端审计 #08：目标状态与当前状态相同时更新 0 行，接口据此返回冲突。 */
    @Test
    void updateReviewStatusShouldNotTouchUserAlreadyInTargetStatus() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertReview(mapper, "zoe");
            insertPending(mapper, "amy");
            execute("UPDATE users SET review_status = 'rejected' WHERE username = 'amy'");

            assertEquals(0, mapper.updateReviewStatus(idOf("zoe"), "approved", 1L, REVIEWED_AT));
            assertEquals(0, mapper.updateReviewStatus(idOf("amy"), "rejected", 1L, REVIEWED_AT));
            assertEquals(1, mapper.updateReviewStatus(idOf("amy"), "approved", 1L, REVIEWED_AT));
        }
    }

    /** 审核接口只作用于普通用户，管理员不受影响。 */
    @Test
    void updateReviewStatusShouldIgnoreAdminRole() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertPending(mapper, "root");
            execute("UPDATE users SET role = 'admin' WHERE username = 'root'");

            assertEquals(0, mapper.updateReviewStatus(idOf("root"), "rejected", 1L, REVIEWED_AT));
            assertEquals("pending", reviewStatusOf("root"));
        }
    }

    /**
     * 后端审计 #08 的串联回归：管理员用真实 SQL 撤销一个已通过审核的用户后，
     * 该用户手里还没过期的 Token 被真实过滤器拒绝。过滤器每个请求都回查审核状态，
     * 所以停用立即生效，不依赖 Token 是否登出或过期。
     */
    @Test
    void revokingApprovedUserShouldInvalidateExistingTokenImmediately() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper mapper = session.getMapper(UserMapper.class);
            insertReview(mapper, "zoe");
            long userId = idOf("zoe");
            JwtTokenService jwtTokenService = mock(JwtTokenService.class);
            when(jwtTokenService.parseToken("zoe-token")).thenReturn(new JwtTokenService.ParsedToken(
                    userId, "zoe", "token-id", Instant.parse("2030-01-01T00:00:00Z")));
            JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtTokenService, mapper,
                    new SecurityErrorHandler(new ObjectMapper()), emptyProvider(), emptyProvider());
            try {
                assertEquals(200, authenticate(filter).getStatus());
                assertNotNull(SecurityContextHolder.getContext().getAuthentication());

                assertEquals(1, mapper.updateReviewStatus(userId, "rejected", 1L, REVIEWED_AT));

                assertEquals(401, authenticate(filter).getStatus());
            } finally {
                SecurityContextHolder.clearContext();
            }
        }
    }

    private MockHttpServletResponse authenticate(JwtAuthenticationFilter filter) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer zoe-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (servletRequest, servletResponse) -> { });
        return response;
    }

    /** 未启用 Redis 黑名单：ObjectProvider 返回空。 */
    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> emptyProvider() {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private long idOf(String username) throws Exception {
        return scalar("SELECT id FROM users WHERE username = '" + username + "'");
    }

    private String reviewStatusOf(String username) throws Exception {
        return text("SELECT review_status FROM users WHERE username = '" + username + "'");
    }

    private void execute(String sql) throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true);
                var stmt = session.getConnection().createStatement()) {
            stmt.executeUpdate(sql);
        }
    }

    private long scalar(String sql) throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true);
                var stmt = session.getConnection().createStatement();
                var rs = stmt.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private String text(String sql) throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true);
                var stmt = session.getConnection().createStatement();
                var rs = stmt.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private void insertPending(UserMapper mapper, String username) throws Exception {
        // 纯 MyBatis 环境无 MyBatis-Plus 注入器（BaseMapper.insert 无绑定），用 JDBC 原生插入。
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            try (var stmt = session.getConnection().createStatement()) {
                int rows = stmt.executeUpdate("INSERT INTO users (username, password_hash, role, review_status, created_at)"
                        + " VALUES ('" + username + "', 'hash', 'user', 'pending', CURRENT_TIMESTAMP)");
                if (rows != 1) {
                    throw new IllegalStateException("insert failed for " + username + ", rows=" + rows);
                }
            }
        }
    }

    private void insertReview(UserMapper mapper, String username) throws Exception {
        insertPending(mapper, username);
        // 模拟已审核用户：直接改状态。
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            try (var stmt = session.getConnection().createStatement()) {
                stmt.executeUpdate("UPDATE users SET review_status = 'approved' WHERE username = '" + username + "'");
            }
        }
    }
}
