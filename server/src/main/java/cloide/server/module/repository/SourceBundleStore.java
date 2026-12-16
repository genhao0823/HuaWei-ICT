package cloide.server.module.repository;

import cloide.server.client.storage.S3CompatibleObjectClient;
import cloide.server.client.storage.S3ObjectStorageConfig;
import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 源码 bundle 的 SHA-256 寻址存储，支持默认本地目录与可选 S3/OBS 兼容对象存储。
 *
 * <p>S3 模式把配置目录作为受保护的临时镜像、暂存和实例本地内容寻址缓存根目录。
 * 远端字节只有在完整校验体积与摘要后才会原子落入缓存，Range 下载因此可以复用本地
 * 已核验文件而不再次回源。任何远端网络 I/O 都由调用方放在数据库事务之外。</p>
 *
 * <p>根目录取 {@code cloide.source-sync.directory}（环境变量 {@code SOURCE_BUNDLE_DIRECTORY}）。
 * 默认值是相对路径，按进程工作目录解析；官方部署显式把它设为持久可写目录。</p>
 */
@Component
public class SourceBundleStore {
    private static final String CONFIG_PREFIX = "cloide.source-sync.s3";
    private final Path root;
    private final long maxBytes;
    private final S3CompatibleObjectClient s3Client;

    /** 本地存储构造器：保留既有独立调用方与单测的配置和路径语义。 */
    public SourceBundleStore(String directory, long maxBytes) {
        this.root = absoluteRoot(directory);
        this.maxBytes = checkedMaxBytes(maxBytes);
        this.s3Client = null;
    }

    /** S3/OBS 兼容存储构造器：测试可直接注入回环客户端与独立空缓存目录。 */
    public SourceBundleStore(S3CompatibleObjectClient s3Client, Path cacheRoot, long maxBytes) {
        if (s3Client == null) throw new IllegalArgumentException("s3Client must not be null");
        if (cacheRoot == null) throw new IllegalArgumentException("cacheRoot must not be null");
        this.root = cacheRoot.toAbsolutePath().normalize();
        this.maxBytes = checkedMaxBytes(maxBytes);
        this.s3Client = s3Client;
    }

    /**
     * Spring 启动装配。源码端点留空时整套继承制品连接参数，只使用独立 prefix；
     * 一旦显式配置源码端点，其余连接参数也只取源码侧，避免混拼两套凭据。
     */
    @Autowired
    public SourceBundleStore(
            @Value("${cloide.source-sync.storage:local}") String storage,
            @Value("${cloide.source-sync.directory:./data/source-bundles}") String directory,
            @Value("${cloide.source-sync.max-bytes:134217728}") long maxBytes,
            @Value("${cloide.source-sync.s3.endpoint:}") String sourceEndpoint,
            @Value("${cloide.source-sync.s3.region:cn-north-4}") String sourceRegion,
            @Value("${cloide.source-sync.s3.bucket:}") String sourceBucket,
            @Value("${cloide.source-sync.s3.prefix:source-bundles}") String sourcePrefix,
            @Value("${cloide.source-sync.s3.access-key:}") String sourceAccessKey,
            @Value("${cloide.source-sync.s3.secret-key:}") String sourceSecretKey,
            @Value("${cloide.source-sync.s3.path-style:false}") boolean sourcePathStyle,
            @Value("${cloide.source-sync.s3.allow-insecure-http:false}") boolean sourceAllowInsecureHttp,
            @Value("${cloide.source-sync.s3.connect-timeout-seconds:10}") int sourceConnectTimeoutSeconds,
            @Value("${cloide.source-sync.s3.request-timeout-seconds:120}") int sourceRequestTimeoutSeconds,
            @Value("${cloide.artifacts.s3.endpoint:}") String artifactEndpoint,
            @Value("${cloide.artifacts.s3.region:cn-north-4}") String artifactRegion,
            @Value("${cloide.artifacts.s3.bucket:}") String artifactBucket,
            @Value("${cloide.artifacts.s3.access-key:}") String artifactAccessKey,
            @Value("${cloide.artifacts.s3.secret-key:}") String artifactSecretKey,
            @Value("${cloide.artifacts.s3.path-style:false}") boolean artifactPathStyle,
            @Value("${cloide.artifacts.s3.allow-insecure-http:false}") boolean artifactAllowInsecureHttp,
            @Value("${cloide.artifacts.s3.connect-timeout-seconds:10}") int artifactConnectTimeoutSeconds,
            @Value("${cloide.artifacts.s3.request-timeout-seconds:120}") int artifactRequestTimeoutSeconds) {
        this.root = absoluteRoot(directory);
        this.maxBytes = checkedMaxBytes(maxBytes);
        String mode = storage == null ? "local" : storage.trim().toLowerCase(Locale.ROOT);
        if ("local".equals(mode)) {
            this.s3Client = null;
            return;
        }
        if (!"s3".equals(mode)) {
            throw new IllegalArgumentException("unsupported cloide.source-sync.storage: " + storage);
        }
        boolean inheritArtifacts = sourceEndpoint == null || sourceEndpoint.isBlank();
        String endpoint = inheritArtifacts ? artifactEndpoint : sourceEndpoint;
        String region = inheritArtifacts ? artifactRegion : sourceRegion;
        String bucket = inheritArtifacts ? artifactBucket : sourceBucket;
        String accessKey = inheritArtifacts ? artifactAccessKey : sourceAccessKey;
        String secretKey = inheritArtifacts ? artifactSecretKey : sourceSecretKey;
        boolean pathStyle = inheritArtifacts ? artifactPathStyle : sourcePathStyle;
        boolean allowInsecureHttp = inheritArtifacts ? artifactAllowInsecureHttp : sourceAllowInsecureHttp;
        int connectTimeout = inheritArtifacts ? artifactConnectTimeoutSeconds : sourceConnectTimeoutSeconds;
        int requestTimeout = inheritArtifacts ? artifactRequestTimeoutSeconds : sourceRequestTimeoutSeconds;
        var config = S3ObjectStorageConfig.forPrefix(CONFIG_PREFIX, endpoint, region, bucket, sourcePrefix,
                accessKey, secretKey, pathStyle, allowInsecureHttp, connectTimeout, requestTimeout);
        this.s3Client = new S3CompatibleObjectClient(config);
    }

    public String storageBackend() {
        return s3Client == null ? "local" : "s3";
    }

    /** 在同一文件系统创建受保护的临时裸镜像目录，供 fetch 与 bundle 生成使用。 */
    public Path newMirror() throws IOException {
        Files.createDirectories(root);
        return Files.createTempDirectory(root, ".mirror-");
    }

    /**
     * 校验来源常规文件、真实体积与实际 SHA-256 后落位。本地模式保留同文件系统原子移动；
     * S3 模式先构造已核验暂存文件，远端不存在时上传，存在时完整回读复核，再原子安装缓存。
     */
    public long store(String sha, Path bundleFile) throws IOException {
        validateSha(sha, ErrorCode.INVALID_REQUEST_PARAMETER);
        if (s3Client == null) {
            VerifiedFile verified = verifyRegularFile(bundleFile, sha, null,
                    ErrorCode.INVALID_REQUEST_PARAMETER);
            Path target = path(sha);
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                verifyRegularFile(target, sha, verified.size(), ErrorCode.RESOURCE_CONFLICT);
                return verified.size();
            }
            return installVerified(bundleFile, target, sha, verified.size()).size();
        }

        try (StagedFile upload = stageUpload(sha, bundleFile)) {
            String key = s3Key(sha);
            if (s3Client.exists(key)) {
                // 同摘要重复生成不能靠 HEAD 静默复用：必须完整回读，拒绝远端篡改。
                try (StagedFile ignored = fetchRemote(sha, upload.size())) {
                    // fetchRemote 已完成体积、上限与完整 SHA-256 校验。
                }
            } else {
                s3Client.putObject(key, upload.file(), upload.size(), sha);
            }
            Path target = path(sha);
            return installVerified(upload.file(), target, sha, upload.size()).size();
        }
    }

    /** 打开已落位 bundle；本地未命中且启用 S3 时，先完整回源核验并安装缓存。 */
    public Path open(String sha) throws IOException {
        return open(sha, null);
    }

    /**
     * 若给出 expectedBytes，本地缓存和回源结果都必须严格匹配。只有安全的常规文件路径
     * 才会返回；远端 404、篡改、超限或 I/O 失败均不会留下可供 Controller 使用的路径。
     */
    public Path open(String sha, Long expectedBytes) throws IOException {
        validateSha(sha, ErrorCode.RESOURCE_NOT_FOUND);
        if (expectedBytes != null && (expectedBytes <= 0 || expectedBytes > maxBytes)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        Path target = path(sha);
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            if (expectedBytes != null || s3Client != null) {
                verifyCachedSize(target, expectedBytes);
            }
            return target;
        }
        if (s3Client == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        try (StagedFile downloaded = fetchRemote(sha, expectedBytes)) {
            return installVerified(downloaded.file(), target, sha, downloaded.size()).path();
        }
    }

    /** 删除实例缓存与远端对象；任一侧失败仍尽力清理另一侧，404 幂等成功。 */
    public void delete(String sha) throws IOException {
        validateSha(sha, ErrorCode.INVALID_REQUEST_PARAMETER);
        IOException failure = null;
        if (s3Client != null) {
            try {
                s3Client.deleteObject(s3Key(sha));
            } catch (IOException ex) {
                failure = ex;
            }
        }
        Path target = path(sha);
        try {
            Files.deleteIfExists(target);
            try {
                Files.deleteIfExists(target.getParent());
            } catch (DirectoryNotEmptyException sharedPrefix) {
                // 同一 sha2 目录还有其他 bundle，保留目录即可。
            }
        } catch (IOException ex) {
            if (failure == null) failure = ex;
            else failure.addSuppressed(ex);
        }
        if (failure != null) throw failure;
    }

    public long maxBytes() {
        return maxBytes;
    }

    private StagedFile stageUpload(String sha, Path bundleFile) throws IOException {
        if (!Files.isRegularFile(bundleFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        Files.createDirectories(stagingRoot());
        Path staging = Files.createTempFile(stagingRoot(), ".s3-upload-", ".bundle");
        try {
            StagedFile result;
            try (FileChannel source = FileChannel.open(bundleFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long declared = source.size();
                if (declared <= 0 || declared > maxBytes) {
                    throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
                }
                try (InputStream input = Channels.newInputStream(source)) {
                    VerifiedFile verified = streamToVerifiedFile(input, staging, sha, null,
                            ErrorCode.INVALID_REQUEST_PARAMETER);
                    if (source.size() != verified.size()) {
                        throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
                    }
                    result = new StagedFile(staging, verified.size());
                }
            }
            return result;
        } catch (IOException | RuntimeException ex) {
            deleteAfterFailure(staging, ex);
            throw ex;
        }
    }

    private StagedFile fetchRemote(String sha, Long expectedBytes) throws IOException {
        Files.createDirectories(stagingRoot());
        Path staging = Files.createTempFile(stagingRoot(), ".s3-download-", ".bundle");
        try {
            try (InputStream remote = s3Client.getObject(s3Key(sha))) {
                VerifiedFile verified = streamToVerifiedFile(remote, staging, sha, expectedBytes,
                        ErrorCode.RESOURCE_CONFLICT);
                return new StagedFile(staging, verified.size());
            }
        } catch (IOException | RuntimeException ex) {
            deleteAfterFailure(staging, ex);
            throw ex;
        }
    }

    /** 写入过程中即限制体积，避免坏对象先占满磁盘；成功返回前已 force 并关闭输出。 */
    private VerifiedFile streamToVerifiedFile(InputStream input, Path destination, String expectedSha,
            Long expectedBytes, ErrorCode errorCode) throws IOException {
        long limit = expectedBytes == null ? maxBytes : Math.min(maxBytes, expectedBytes);
        MessageDigest digest = digest();
        long size = 0;
        byte[] buffer = new byte[65536];
        try (FileChannel output = FileChannel.open(destination, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            for (int count; (count = input.read(buffer)) != -1;) {
                if (count > limit - size) throw new BusinessException(errorCode);
                digest.update(buffer, 0, count);
                var chunk = java.nio.ByteBuffer.wrap(buffer, 0, count);
                while (chunk.hasRemaining()) output.write(chunk);
                size += count;
            }
            output.force(true);
        }
        if (size <= 0 || expectedBytes != null && size != expectedBytes
                || !expectedSha.equals(HexFormat.of().formatHex(digest.digest()))) {
            throw new BusinessException(errorCode);
        }
        return new VerifiedFile(destination, size);
    }

    private VerifiedFile verifyRegularFile(Path file, String expectedSha, Long expectedBytes,
            ErrorCode errorCode) throws IOException {
        if (file == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new BusinessException(errorCode);
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long declared = channel.size();
            if (declared <= 0 || declared > maxBytes || expectedBytes != null && declared != expectedBytes) {
                throw new BusinessException(errorCode);
            }
            MessageDigest digest = digest();
            long actual = 0;
            byte[] buffer = new byte[65536];
            long finalSize;
            try (InputStream input = Channels.newInputStream(channel)) {
                for (int count; (count = input.read(buffer)) != -1;) {
                    digest.update(buffer, 0, count);
                    actual += count;
                }
                // Channels.newInputStream 关闭时会连带关闭 channel，必须在流仍打开时取最终体积。
                finalSize = channel.size();
            }
            if (actual != declared || finalSize != declared
                    || !expectedSha.equals(HexFormat.of().formatHex(digest.digest()))) {
                throw new BusinessException(errorCode);
            }
            return new VerifiedFile(file, declared);
        }
    }

    private void verifyCachedSize(Path target, Long expectedBytes) throws IOException {
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            if (size <= 0 || size > maxBytes || expectedBytes != null && size != expectedBytes) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
        }
    }

    /** 原子安装已核验文件；并发赢家已落位时完整复核后复用，自身暂存由 try-with-resources 清理。 */
    private VerifiedFile installVerified(Path staging, Path target, String sha, long size) throws IOException {
        Files.createDirectories(target.getParent());
        try {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            return new VerifiedFile(target, size);
        } catch (IOException duplicate) {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw duplicate;
            try {
                return verifyRegularFile(target, sha, size, ErrorCode.RESOURCE_CONFLICT);
            } catch (BusinessException conflict) {
                // 已核验远端字节不能静默变成普通 I/O 重试：赢家损坏仍须明确返回 40900。
                conflict.addSuppressed(duplicate);
                throw conflict;
            } catch (IOException invalidWinner) {
                invalidWinner.addSuppressed(duplicate);
                throw invalidWinner;
            }
        }
    }

    private Path stagingRoot() {
        return root.resolve(".staging");
    }

    private Path path(String sha) {
        return root.resolve(sha.substring(0, 2)).resolve(sha);
    }

    private String s3Key(String sha) {
        return s3Client.objectKey(sha.substring(0, 2) + "/" + sha + "/bundle.git");
    }

    private static Path absoluteRoot(String directory) {
        return Path.of(directory).toAbsolutePath().normalize();
    }

    private static long checkedMaxBytes(long maxBytes) {
        if (maxBytes <= 0) throw new IllegalArgumentException("source bundle size limit must be positive");
        return maxBytes;
    }

    private static void validateSha(String sha, ErrorCode errorCode) {
        if (sha == null || !sha.matches("[0-9a-f]{64}")) throw new BusinessException(errorCode);
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void deleteAfterFailure(Path staging, Exception original) {
        try {
            Files.deleteIfExists(staging);
        } catch (IOException cleanup) {
            original.addSuppressed(cleanup);
        }
    }

    private record VerifiedFile(Path path, long size) { }

    /** close 只删除尚未原子移动的暂存文件；异常时由 try-with-resources 自动记为 suppressed。 */
    private static final class StagedFile implements AutoCloseable {
        private final Path file;
        private final long size;

        private StagedFile(Path file, long size) {
            this.file = file;
            this.size = size;
        }

        private Path file() {
            return file;
        }

        private long size() {
            return size;
        }

        @Override
        public void close() throws IOException {
            Files.deleteIfExists(file);
        }
    }
}
