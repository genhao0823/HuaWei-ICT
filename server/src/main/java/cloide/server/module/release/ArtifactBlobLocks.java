package cloide.server.module.release;

import java.io.IOException;

/**
 * 按内容摘要串行化制品字节的写入、删除和共享引用核对。
 *
 * <p>制品字节按 SHA-256 内容寻址，多项目和重复上传可能共享同一份字节。上传在 {@code put} 之后才写
 * 制品行，清理则先删行再在没有其他行引用时删字节；同一个 JVM 内对同一摘要加锁，避免删字节和
 * 新登记之间互相踩踏。多实例中控共享写同一摘要时仍需要跨进程锁，当前单实例部署范围内不覆盖。</p>
 */
final class ArtifactBlobLocks {
    private static final Object[] STRIPES = new Object[64];

    static {
        for (int i = 0; i < STRIPES.length; i++) {
            STRIPES[i] = new Object();
        }
    }

    @FunctionalInterface
    interface Action<T> {
        T run() throws IOException;
    }

    private ArtifactBlobLocks() {
    }

    static <T> T call(String sha256, Action<T> action) throws IOException {
        synchronized (STRIPES[Math.floorMod(sha256.hashCode(), STRIPES.length)]) {
            return action.run();
        }
    }
}
