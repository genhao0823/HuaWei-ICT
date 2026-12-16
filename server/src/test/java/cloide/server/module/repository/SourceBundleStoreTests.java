package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证源码 bundle 存储的落位、读取和目录要求（后端审计 #25）。
 */
class SourceBundleStoreTests {

    private static final String SHA = "a".repeat(64);

    /** 生成、落位、按摘要读回：读回的是同一个文件。 */
    @Test
    void storedBundleShouldBeReadableByDigest(@TempDir Path temp) throws IOException {
        SourceBundleStore store = new SourceBundleStore(temp.resolve("bundles").toString(), 1024);
        Path mirror = store.newMirror();
        Path bundleFile = mirror.resolve("bundle.git");
        Files.writeString(bundleFile, "bundle-content");
        String sha = sha256("bundle-content");

        long size = store.store(sha, bundleFile);

        assertEquals("bundle-content".length(), size);
        // 落位是原子移动：内容在摘要地址下可读，镜像里的原文件不再存在。
        assertEquals("bundle-content", Files.readString(store.open(sha)));
        assertTrue(Files.notExists(bundleFile));
    }

    /** 根目录不存在时首次使用会建好它，包括父目录。 */
    @Test
    void newMirrorShouldCreateTheRootDirectory(@TempDir Path temp) throws IOException {
        SourceBundleStore store = new SourceBundleStore(temp.resolve("deep/nested/bundles").toString(), 1024);

        Path mirror = store.newMirror();

        assertTrue(Files.isDirectory(mirror));
        assertTrue(mirror.startsWith(temp.resolve("deep/nested/bundles").toAbsolutePath()));
    }

    /**
     * 根目录按配置解析成绝对路径，不依赖进程工作目录。
     * 「工作目录不可写时同步失败」这个缺陷场景在本机（Windows）造不出来：只读属性不阻止建子目录，
     * 那一条在 Linux 容器里实测，见第四批日志的 compose 验收。
     */
    @Test
    void rootShouldBeResolvedFromTheConfiguredDirectory(@TempDir Path temp) throws IOException {
        SourceBundleStore store = new SourceBundleStore(temp.resolve("bundles").toString(), 1024);

        Path mirror = store.newMirror();

        assertTrue(mirror.startsWith(temp.resolve("bundles").toAbsolutePath()));
        assertTrue(mirror.isAbsolute());
    }

    /** 不存在的摘要按未找到处理，格式非法的摘要同样。 */
    @Test
    void openShouldRejectUnknownOrMalformedDigest(@TempDir Path temp) {
        SourceBundleStore store = new SourceBundleStore(temp.resolve("bundles").toString(), 1024);

        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> store.open(SHA)).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> store.open("not-a-sha")).getErrorCode());
    }

    /** 超过字节数上限的 bundle 不落位。 */
    @Test
    void storeShouldRejectOversizedBundle(@TempDir Path temp) throws IOException {
        SourceBundleStore store = new SourceBundleStore(temp.resolve("bundles").toString(), 4);
        Path bundleFile = store.newMirror().resolve("bundle.git");
        Files.writeString(bundleFile, "too-long");

        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                assertThrows(BusinessException.class, () -> store.store(SHA, bundleFile)).getErrorCode());
    }

    private static String sha256(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
