package cloide.server.module.server.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import cloide.server.common.BusinessException;
import cloide.server.common.sql.SqlLikeEscaper;
import cloide.server.module.server.entity.ServerEntity;
import cloide.server.websocket.AgentAuthenticationServiceImpl;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/**
 * 在显式隔离 MySQL 下执行 ServerMapper XML，验证排序、分页和软删除过滤的真实数据库行为。
 */
@ActiveProfiles("test")
@SpringBootTest
@ContextConfiguration(initializers = ServerMapperMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ServerMapperMySqlValidationIT {

    private static final String TEST_PREFIX = "j2-sort-validation";
    private static final String LIKE_TEST_PREFIX = "j2-like-validation";
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 7, 23, 10, 0);

    @Autowired
    private ServerMapper serverMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 验证六个白名单字段的升降序均由真实 XML 执行，而不是由 Mockito 模拟。 */
    @Test
    void selectActiveServersShouldHonorEveryWhitelistedSortFieldAndDirection() {
        withTestRows(() -> {
            assertOrder("id", "asc", List.of("alpha", "bravo", "charlie"));
            assertOrder("id", "desc", List.of("charlie", "bravo", "alpha"));
            assertOrder("name", "asc", List.of("alpha", "bravo", "charlie"));
            assertOrder("name", "desc", List.of("charlie", "bravo", "alpha"));
            assertOrder("host", "asc", List.of("charlie", "alpha", "bravo"));
            assertOrder("host", "desc", List.of("bravo", "alpha", "charlie"));
            assertOrder("status", "asc", List.of("bravo", "alpha", "charlie"));
            assertOrder("status", "desc", List.of("charlie", "alpha", "bravo"));
            assertOrder("created_at", "asc", List.of("charlie", "alpha", "bravo"));
            assertOrder("created_at", "desc", List.of("bravo", "alpha", "charlie"));
            assertOrder("updated_at", "asc", List.of("alpha", "charlie", "bravo"));
            assertOrder("updated_at", "desc", List.of("bravo", "charlie", "alpha"));
        });
    }

    /** 验证排序在分页前执行，并且不同页面不重复、不遗漏。 */
    @Test
    void selectActiveServersShouldSortBeforeApplyingPagination() {
        withTestRows(() -> {
            List<String> firstPage = names(serverMapper.selectActiveServers(
                    new Page<>(1, 2), TEST_PREFIX, "name", "asc"));
            Page<ServerEntity> secondPager = new Page<>(2, 2);
            List<String> secondPage = names(serverMapper.selectActiveServers(
                    secondPager, TEST_PREFIX, "name", "asc"));

            assertEquals(List.of("alpha", "bravo"), firstPage);
            assertEquals(List.of("charlie"), secondPage);
            assertEquals(3L, secondPager.getTotal());
        });
    }

    /** 验证关键词查询与列表 count 使用相同的未软删除数据集。 */
    @Test
    void keywordSortingShouldExcludeSoftDeletedRows() {
        withTestRows(() -> {
            Page<ServerEntity> pager = new Page<>(1, 20);
            List<ServerEntity> result = serverMapper.selectActiveServers(pager, "j2-sort", "name", "asc");

            assertEquals(3L, pager.getTotal());
            assertEquals(3, result.size());
            assertTrue(result.stream().noneMatch(row -> Boolean.TRUE.equals(row.getDeleted())));
            assertFalse(result.stream().anyMatch(row -> row.getName().contains("deleted")));
        });
    }

    /** 验证 %、!、_ 分别命中名称、host、描述时只按字面搜索，且 COUNT 与列表一致。 */
    @Test
    void keywordSearchShouldTreatEscapedMetacharactersLiterally() {
        withLiteralKeywordRows(() -> {
            assertLiteralKeywordMatch(LIKE_TEST_PREFIX + "-percent%name", LIKE_TEST_PREFIX + "-percent%name");
            assertLiteralKeywordMatch(LIKE_TEST_PREFIX + "-bang!host.example", LIKE_TEST_PREFIX + "-percentXname");
            assertLiteralKeywordMatch(
                    LIKE_TEST_PREFIX + "-description_with_underscore", LIKE_TEST_PREFIX + "-underscore-name");
        });
    }

    /**
     * 验证轮换宽限期真实 SQL 语义（2026-09-14 联调缺陷回归，
     * 见 Bug-fix/2026-09-14-agent-token-rotate-500-and-grace-column.md）：
     * prev 列必须保存旧哈希（SET 求值顺序缺陷回归防线），grace_until 必须晚于轮换时间。
     */
    @Test
    void rotateAgentTokenShouldPreservePreviousHashAndRegisterGraceWindow() {
        withTestRows(() -> {
            Long id = jdbcTemplate.queryForObject(
                    "SELECT id FROM servers WHERE name = ?", Long.class, TEST_PREFIX + "-alpha");
            String oldHash = "sha256:" + "a".repeat(64);
            LocalDateTime registeredAt = LocalDateTime.of(2026, 7, 23, 10, 0);
            jdbcTemplate.update(
                    "UPDATE servers SET agent_token_hash = ?, agent_token_created_at = ? WHERE id = ?",
                    oldHash, registeredAt, id);

            LocalDateTime rotatedAt = LocalDateTime.of(2026, 7, 23, 11, 0);
            String newHash = "sha256:" + "b".repeat(64);
            LocalDateTime graceUntil = rotatedAt.plusSeconds(300);

            assertEquals(1, serverMapper.rotateAgentToken(id, newHash, rotatedAt, graceUntil));

            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT agent_token_hash, agent_token_hash_prev, agent_token_grace_until,"
                            + " agent_token_rotated_at, agent_token_revoked_at FROM servers WHERE id = ?", id);
            // 71 字符摘要必须完整落库（V36 列宽修复回归），且 prev 为旧哈希而非新哈希。
            assertEquals(newHash, row.get("agent_token_hash"));
            assertEquals(oldHash, row.get("agent_token_hash_prev"));
            assertEquals(graceUntil, row.get("agent_token_grace_until"));
            assertEquals(rotatedAt, row.get("agent_token_rotated_at"));
            assertNull(row.get("agent_token_revoked_at"));

            // revoke 必须清空宽限两列和当前摘要：撤销后旧 Token 立即失效，也不会被后续发牌挪进宽限列。
            LocalDateTime revokedAt = rotatedAt.plusMinutes(1);
            assertEquals(1, serverMapper.revokeAgentToken(id, revokedAt));
            row = jdbcTemplate.queryForMap(
                    "SELECT agent_token_hash, agent_token_hash_prev, agent_token_grace_until, agent_token_revoked_at"
                            + " FROM servers WHERE id = ?", id);
            assertNull(row.get("agent_token_hash"));
            assertNull(row.get("agent_token_hash_prev"));
            assertNull(row.get("agent_token_grace_until"));
            assertEquals(revokedAt, row.get("agent_token_revoked_at"));
        });
    }

    /**
     * 后端审计 #04：被撤销的 Token 不能复活。用真实认证服务走完整链路：注册、认证、撤销后旧 Token 被拒，
     * 已撤销的节点 rotate 不落库，重新接入只能走 register，发牌后旧 Token 仍被拒。
     */
    @Test
    void revokeShouldClearHashAndNeverReviveOldToken() {
        withTestRows(() -> {
            Long id = jdbcTemplate.queryForObject(
                    "SELECT id FROM servers WHERE name = ?", Long.class, TEST_PREFIX + "-alpha");
            AgentAuthenticationServiceImpl authentication = new AgentAuthenticationServiceImpl(serverMapper);
            LocalDateTime registeredAt = LocalDateTime.of(2026, 11, 25, 10, 0);

            assertEquals(1, serverMapper.registerAgentToken(id, "agent-revive", hashOf("leaked-token"), registeredAt));
            assertEquals(id, authentication.authenticate(id, "leaked-token").getId());

            LocalDateTime revokedAt = registeredAt.plusMinutes(1);
            assertEquals(1, serverMapper.revokeAgentToken(id, revokedAt));
            assertThrows(BusinessException.class, () -> authentication.authenticate(id, "leaked-token"));
            Map<String, Object> revoked = tokenRow(id);
            assertNull(revoked.get("agent_token_hash"));
            assertNull(revoked.get("agent_token_hash_prev"));
            assertNull(revoked.get("agent_token_grace_until"));
            assertEquals(revokedAt, revoked.get("agent_token_revoked_at"));

            // 已撤销的节点 rotate 不落库：否则旧摘要被挪进宽限列、revoked_at 被清空，泄露的 Token 会复活。
            LocalDateTime rotateAttempt = registeredAt.plusMinutes(2);
            assertEquals(0, serverMapper.rotateAgentToken(id, hashOf("rotated-token"), rotateAttempt,
                    rotateAttempt.plusSeconds(300)));
            assertEquals(revokedAt, tokenRow(id).get("agent_token_revoked_at"));
            assertThrows(BusinessException.class, () -> authentication.authenticate(id, "leaked-token"));

            assertEquals(1, serverMapper.registerAgentToken(id, "agent-revive", hashOf("new-token"),
                    registeredAt.plusMinutes(3)));
            assertEquals(id, authentication.authenticate(id, "new-token").getId());
            assertThrows(BusinessException.class, () -> authentication.authenticate(id, "leaked-token"));
            assertNull(tokenRow(id).get("agent_token_revoked_at"));
        });
    }

    /**
     * 升级前撤销的行仍是“摘要非空且 revoked_at 非空”。它们同样只能走 register 重新发牌，
     * 否则升级后两个发牌入口都会对它们返回冲突，节点再也拿不到 Token。
     */
    @Test
    void revokedRowLeftByEarlierVersionsShouldRegisterAgainButNotRotate() {
        withTestRows(() -> {
            Long id = jdbcTemplate.queryForObject(
                    "SELECT id FROM servers WHERE name = ?", Long.class, TEST_PREFIX + "-alpha");
            LocalDateTime revokedAt = LocalDateTime.of(2026, 11, 1, 0, 0);
            jdbcTemplate.update(
                    "UPDATE servers SET agent_token_hash = ?, agent_token_revoked_at = ? WHERE id = ?",
                    hashOf("leaked-token"), revokedAt, id);

            LocalDateTime rotateAttempt = revokedAt.plusDays(1);
            assertEquals(0, serverMapper.rotateAgentToken(id, hashOf("rotated-token"), rotateAttempt,
                    rotateAttempt.plusSeconds(300)));
            Map<String, Object> untouched = tokenRow(id);
            assertEquals(hashOf("leaked-token"), untouched.get("agent_token_hash"));
            assertEquals(revokedAt, untouched.get("agent_token_revoked_at"));

            assertEquals(1, serverMapper.registerAgentToken(id, "agent-revive", hashOf("new-token"),
                    revokedAt.plusDays(2)));
            Map<String, Object> reissued = tokenRow(id);
            assertEquals(hashOf("new-token"), reissued.get("agent_token_hash"));
            assertNull(reissued.get("agent_token_revoked_at"));
        });
    }

    /** 验证真实软删除会保留记录、写入删除字段，并在 active 条件下幂等失效。 */
    @Test
    void softDeleteShouldSetDeletionFieldsAndBeIdempotentForActiveCondition() {
        withTestRows(() -> {
            Long id = jdbcTemplate.queryForObject(
                    "SELECT id FROM servers WHERE name = ?", Long.class, TEST_PREFIX + "-alpha");
            LocalDateTime deletedAt = LocalDateTime.of(2026, 7, 23, 12, 0);
            String deleteToken = UUID.randomUUID().toString();

            assertEquals(1, serverMapper.softDeleteActiveServer(id, deletedAt, deleteToken));
            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT id, deleted, deleted_at, delete_token FROM servers WHERE id = ?", id);
            assertEquals(id, ((Number) row.get("id")).longValue());
            assertEquals(Boolean.TRUE, row.get("deleted"));
            assertEquals(deletedAt, row.get("deleted_at"));
            assertEquals(deleteToken, row.get("delete_token"));
            assertEquals(0, serverMapper.softDeleteActiveServer(id, deletedAt.plusMinutes(1), "second-token"));
        });
    }

    /** 验证详情、状态、SSH、主机密钥和 Agent Token 的 active 查询均过滤软删除行。 */
    @Test
    void allActiveServerReadsShouldExcludeSoftDeletedRow() {
        withTestRows(() -> {
            Long id = jdbcTemplate.queryForObject(
                    "SELECT id FROM servers WHERE name = ?", Long.class, TEST_PREFIX + "-alpha");
            assertEquals(1, serverMapper.softDeleteActiveServer(id, CREATED_AT, UUID.randomUUID().toString()));

            assertNull(serverMapper.selectActiveServerById(id));
            assertNull(serverMapper.selectActiveServerWithCredentialsById(id));
            assertNull(serverMapper.selectActiveServerStatusById(id));
            assertNull(serverMapper.selectActiveServerHostKeyById(id));
            assertNull(serverMapper.selectActiveServerSshById(id));
            assertNull(serverMapper.selectActiveServerAgentTokenById(id));
        });
    }

    /**
     * 准备测试数据、执行断言，结束后清理。清理按名称前缀物理删除，不依赖事务回滚：
     * 这里没有 Spring 事务，START TRANSACTION 和后面的语句可能被连接池分到不同连接，
     * 插入被自动提交后 ROLLBACK 不起作用，残留行会让后面的用例撞唯一键。
     */
    private void withTestRows(Runnable assertion) {
        deleteTestRows();
        try {
            insertRows();
            assertion.run();
        } finally {
            deleteTestRows();
        }
    }

    /** 字面搜索夹具不复用排序前缀，且每一行新增 host 都与其他有效行不同。 */
    private void withLiteralKeywordRows(Runnable assertion) {
        deleteLiteralKeywordRows();
        try {
            insertLiteralKeywordRows();
            assertion.run();
        } finally {
            deleteLiteralKeywordRows();
        }
    }

    private void deleteLiteralKeywordRows() {
        jdbcTemplate.update("DELETE FROM servers WHERE name LIKE ?", LIKE_TEST_PREFIX + "-%");
    }

    private void insertLiteralKeywordRows() {
        insertLiteralKeywordRow("percent%name", "percent-host.example", "percent-description");
        insertLiteralKeywordRow("percentXname", "bang!host.example", "bang-description");
        insertLiteralKeywordRow("underscore-name", "underscore-host.example", "description_with_underscore");
        insertLiteralKeywordRow("plain-name", "plain-host.example", "descriptionXwithXunderscore");
    }

    private void insertLiteralKeywordRow(String name, String host, String description) {
        jdbcTemplate.update("""
                INSERT INTO servers
                (name, host, description, status, ssh_host, ssh_port, ssh_user, ssh_auth_type,
                 agent_status, deleted, deleted_at, delete_token, created_at, updated_at)
                VALUES (?, ?, ?, 'offline', ?, 22, 'j2-test', 'password', 'offline', 0, NULL, 'ACTIVE', ?, ?)
                """, LIKE_TEST_PREFIX + "-" + name, LIKE_TEST_PREFIX + "-" + host,
                LIKE_TEST_PREFIX + "-" + description,
                LIKE_TEST_PREFIX + "-" + host, CREATED_AT, CREATED_AT);
    }

    private void assertLiteralKeywordMatch(String literal, String expectedName) {
        Page<ServerEntity> pager = new Page<>(1, 20);
        List<ServerEntity> result = serverMapper.selectActiveServers(
                pager, SqlLikeEscaper.escape(literal), "name", "asc");

        assertEquals(List.of(expectedName), result.stream().map(ServerEntity::getName).toList());
        assertEquals(1L, pager.getTotal());
    }

    /** 只删除本类的夹具行；上一个用例若在清理前中断，这里一并清掉。 */
    private void deleteTestRows() {
        jdbcTemplate.update("DELETE FROM servers WHERE name LIKE ?", TEST_PREFIX + "-%");
    }

    /** 插入三条有效记录和一条软删除记录，字段顺序故意交叉。 */
    private void insertRows() {
        insert("alpha", "10.0.0.20", "online", CREATED_AT.plusMinutes(2), CREATED_AT.plusMinutes(1), false);
        insert("bravo", "10.0.0.30", "offline", CREATED_AT.plusMinutes(3), CREATED_AT.plusMinutes(3), false);
        insert("charlie", "10.0.0.10", "unknown", CREATED_AT, CREATED_AT.plusMinutes(2), false);
        insert("deleted", "10.0.0.40", "online", CREATED_AT.plusMinutes(4), CREATED_AT.plusMinutes(4), true);
    }

    /** 插入单条最小服务器记录，避免写入 SSH 凭据和 Agent Token。 */
    private void insert(String name, String host, String status, LocalDateTime createdAt,
            LocalDateTime updatedAt, boolean deleted) {
        jdbcTemplate.update("""
                INSERT INTO servers
                (name, host, description, status, ssh_host, ssh_port, ssh_user, ssh_auth_type,
                 agent_status, deleted, deleted_at, delete_token, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 22, 'j2-test', 'password', 'offline', ?, ?, ?, ?, ?)
                """, TEST_PREFIX + "-" + name, TEST_PREFIX + "-" + host, TEST_PREFIX,
                status, host, deleted, deleted ? createdAt : null, deleted ? "j2-deleted" : "ACTIVE",
                createdAt, updatedAt);
    }

    /** 生成与生产一致的 sha256: 前缀十六进制摘要。 */
    private String hashOf(String token) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "sha256:" + java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** 读取一行的令牌生命周期字段。 */
    private Map<String, Object> tokenRow(Long id) {
        return jdbcTemplate.queryForMap(
                "SELECT agent_token_hash, agent_token_hash_prev, agent_token_grace_until, agent_token_revoked_at"
                        + " FROM servers WHERE id = ?", id);
    }

    /** 按真实 Mapper 返回的主键顺序断言排序结果。 */
    private void assertOrder(String sortBy, String sortOrder, List<String> expected) {
        assertEquals(expected, names(serverMapper.selectActiveServers(new Page<>(1, 20), TEST_PREFIX, sortBy, sortOrder)));
    }


    /** 将 Mapper 实体结果转换为测试记录名称顺序，避免依赖自增 ID。 */
    private List<String> names(List<ServerEntity> rows) {
        return rows.stream().map(ServerEntity::getName)
                .map(name -> name.substring(TEST_PREFIX.length() + 1)).toList();
    }

    /** 在 Spring 创建数据源之前校验真实 MySQL 验收目标。 */
    static final class TargetDatabaseGuard
            implements org.springframework.context.ApplicationContextInitializer<
                    org.springframework.context.ConfigurableApplicationContext> {

        @Override
        public void initialize(org.springframework.context.ConfigurableApplicationContext applicationContext) {
            if (!"true".equalsIgnoreCase(System.getenv("RUN_MYSQL_VALIDATION_TESTS"))) {
                throw new IllegalStateException("MySQL validation requires RUN_MYSQL_VALIDATION_TESTS=true");
            }
            String host = System.getenv("DB_HOST");
            String database = System.getenv("DB_NAME");
            if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                throw new IllegalStateException("MySQL validation requires a local DB_HOST");
            }
            if (database == null || database.isBlank()
                    || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException("MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
