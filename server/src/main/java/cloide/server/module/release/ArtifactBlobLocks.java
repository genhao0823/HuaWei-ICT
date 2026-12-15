package cloide.server.module.release;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 按内容摘要串行化制品字节的写入、删除和共享引用核对。
 *
 * <p>制品字节按 SHA-256 内容寻址，多项目和重复上传可能共享同一份字节。上传在 {@code put} 之后才写
 * 制品行，清理则先删行再在没有其他行引用时删字节；同一个摘要通过数据库租约在多个中控进程间串行，
 * 持有者异常退出后租约到期可被接管。单轮操作默认租约 10 分钟、等待 30 秒。</p>
 */
final class ArtifactBlobLocks {
    static final Duration LEASE = Duration.ofMinutes(10);
    static final Duration WAIT = Duration.ofSeconds(30);
    private static final long POLL_MILLIS = 25L;
    private static final Logger LOG = LoggerFactory.getLogger(ArtifactBlobLocks.class);

    @FunctionalInterface
    interface Action<T> {
        T run() throws IOException;
    }

    private ArtifactBlobLocks() {
    }

    static <T> T call(JdbcTemplate jdbc, Clock clock, String sha256, Action<T> action) throws IOException {
        return call(jdbc, clock, sha256, action, LEASE, WAIT);
    }

    static <T> T call(JdbcTemplate jdbc, Clock clock, String sha256, Action<T> action, Duration lease, Duration wait)
            throws IOException {
        String owner = UUID.randomUUID().toString();
        acquire(jdbc, clock, sha256, owner, lease, wait);
        try {
            return action.run();
        } finally {
            release(jdbc, sha256, owner);
        }
    }

    private static void acquire(JdbcTemplate jdbc, Clock clock, String sha256, String owner, Duration lease,
            Duration wait) throws IOException {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            LocalDateTime until = now.plus(lease);
            int updated = jdbc.update("""
                    UPDATE artifact_digest_locks SET owner_id=?, locked_until=?, updated_at=?
                    WHERE digest=? AND locked_until <= ?
                    """, owner, until, now, sha256, now);
            if (updated == 1) {
                return;
            }
            try {
                jdbc.update("""
                        INSERT INTO artifact_digest_locks(digest,owner_id,locked_until,updated_at)
                        VALUES (?,?,?,?)
                        """, sha256, owner, until, now);
                return;
            } catch (DuplicateKeyException busy) {
                if (System.nanoTime() >= deadline) {
                    throw new IOException("artifact digest lock timeout");
                }
                try {
                    Thread.sleep(POLL_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("artifact digest lock interrupted", interrupted);
                }
            }
        }
    }

    private static void release(JdbcTemplate jdbc, String sha256, String owner) {
        try {
            jdbc.update("DELETE FROM artifact_digest_locks WHERE digest=? AND owner_id=?", sha256, owner);
        } catch (RuntimeException failed) {
            LOG.warn("artifact digest lock release failed for {}", sha256, failed);
        }
    }
}
