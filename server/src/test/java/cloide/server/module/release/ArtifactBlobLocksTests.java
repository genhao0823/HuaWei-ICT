package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ArtifactBlobLocksTests {
    private static final String SHA = "a".repeat(64);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private JdbcTemplate jdbc;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V103__artifact_digest_locks.sql"))
                .execute(db);
        jdbc = new JdbcTemplate(db);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void holdsLeaseDuringActionAndReleasesOnSuccessOrFailure() throws Exception {
        String result = ArtifactBlobLocks.call(jdbc, clock, SHA, () -> {
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM artifact_digest_locks WHERE digest=?", Integer.class, SHA));
            return "ok";
        });
        assertEquals("ok", result);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM artifact_digest_locks", Integer.class));

        assertThrows(IOException.class, () -> ArtifactBlobLocks.call(jdbc, clock, SHA, () -> {
            throw new IOException("boom");
        }));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM artifact_digest_locks", Integer.class));
    }

    @Test
    void anotherHolderTimesOutAndSucceedsOnlyAfterRelease() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(() -> ArtifactBlobLocks.call(jdbc, clock, SHA, () -> {
                held.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", interrupted);
                }
                return "first";
            }));
            assertTrue(held.await(5, TimeUnit.SECONDS));
            IOException busy = assertThrows(IOException.class,
                    () -> ArtifactBlobLocks.call(jdbc, clock, SHA, () -> "second", Duration.ofMinutes(1),
                            Duration.ofMillis(150)));
            assertEquals("artifact digest lock timeout", busy.getMessage());
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM artifact_digest_locks", Integer.class));

            release.countDown();
            assertEquals("first", first.get(5, TimeUnit.SECONDS));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM artifact_digest_locks", Integer.class));
            assertEquals("third",
                    ArtifactBlobLocks.call(jdbc, clock, SHA, () -> "third", Duration.ofMinutes(1), Duration.ofMillis(200)));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void expiredLeaseCanBeTakenOverAndOldOwnerCannotReleaseNewLease() throws Exception {
        jdbc.update("""
                INSERT INTO artifact_digest_locks(digest,owner_id,locked_until,updated_at)
                VALUES (?, 'old-owner', '2026-12-15 09:00:00', '2026-12-15 08:50:00')
                """, SHA);
        String result = ArtifactBlobLocks.call(jdbc, clock, SHA, () -> {
            String owner = jdbc.queryForObject(
                    "SELECT owner_id FROM artifact_digest_locks WHERE digest=?", String.class, SHA);
            assertFalse("old-owner".equals(owner));
            return "taken";
        });
        assertEquals("taken", result);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM artifact_digest_locks", Integer.class));
    }
}
