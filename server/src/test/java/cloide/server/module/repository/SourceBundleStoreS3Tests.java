package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cloide.server.client.storage.S3CompatibleObjectClient;
import cloide.server.client.storage.S3ObjectStorageConfig;
import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.websocket.AgentAuthenticationService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** 完全离线的源码 bundle S3 契约与进程内双实例 Controller 集成测试。 */
class SourceBundleStoreS3Tests {
    private static final String ACCESS_KEY = "TEST-SOURCE-AK";
    private static final String SECRET_KEY = "TEST-SOURCE-SK";
    private static final String SYNC_ID = "11111111-1111-1111-1111-111111111111";
    private static final String GRANT_ID = "22222222-2222-2222-2222-222222222222";
    private static final String GRANT_SECRET = "deterministic-test-grant-secret";

    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final Map<String, Integer> forcedGetStatuses = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Request> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void uploadDownloadAndRangeReuseVerifiedSharedObject(@TempDir Path temp) throws Exception {
        startS3();
        Path cacheA = temp.resolve("instance-a/cache");
        Path cacheB = temp.resolve("instance-b/cache");
        SourceBundleStore instanceA = store(cacheA, 4096);
        SourceBundleStore instanceB = store(cacheB, 4096);
        byte[] content = "git-bundle-shared-across-control-plane-instances".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(content);
        Path producer = temp.resolve("producer/bundle.git");
        Files.createDirectories(producer.getParent());
        Files.write(producer, content);

        assertEquals("s3", instanceA.storageBackend());
        assertEquals(content.length, instanceA.store(sha, producer));
        String expectedObject = objectPath(sha);
        assertArrayEquals(content, objects.get(expectedObject));
        assertEquals(1, requestCount("PUT"));
        Request put = requests.stream().filter(r -> r.method().equals("PUT")).findFirst().orElseThrow();
        assertEquals(expectedObject, put.path());
        assertEquals(sha, put.payloadSha());
        assertTrue(put.authorization().startsWith("AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY + "/"));
        assertTrue(put.authorization().contains(
                "SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date"));
        assertTrue(put.authorization().matches(".* Signature=[0-9a-f]{64}"));
        assertArrayEquals(content, put.body());
        assertTrue(Files.isRegularFile(cachePath(cacheA, sha)));

        int beforeDownload = requestCount("GET");
        Path downloaded = instanceB.open(sha, (long) content.length);
        assertEquals(cachePath(cacheB, sha), downloaded);
        assertArrayEquals(content, Files.readAllBytes(downloaded));
        assertEquals(beforeDownload + 1, requestCount("GET"));

        // 第二个空缓存实例只回源一次；Range 续传直接读取已经核验的本地内容寻址文件。
        int offset = 7;
        try (FileChannel channel = FileChannel.open(downloaded, StandardOpenOption.READ)) {
            channel.position(offset);
            ByteBuffer suffix = ByteBuffer.allocate(content.length - offset);
            while (suffix.hasRemaining()) channel.read(suffix);
            assertArrayEquals(Arrays.copyOfRange(content, offset, content.length), suffix.array());
        }
        assertSameLocalBytesWithoutRemoteGet(instanceB, sha, content, beforeDownload + 1);
        assertStagingEmpty(cacheA);
        assertStagingEmpty(cacheB);
    }

    @Test
    void duplicateStoreRechecksRemoteAndTamperingFailsClosed(@TempDir Path temp) throws Exception {
        startS3();
        Path cacheA = temp.resolve("a");
        Path cacheB = temp.resolve("b");
        SourceBundleStore instanceA = store(cacheA, 1024);
        SourceBundleStore instanceB = store(cacheB, 1024);
        byte[] content = "immutable-shared-source-bundle".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(content);
        Path first = temp.resolve("first.git");
        Path second = temp.resolve("second.git");
        Files.write(first, content);
        Files.write(second, content);

        instanceA.store(sha, first);
        instanceA.store(sha, second);
        assertEquals(1, requestCount("PUT"), "重复 store 通过 HEAD+完整 GET 复核幂等，不重复上传");
        assertEquals(1, requestCount("GET"));

        byte[] sameLengthTamper = content.clone();
        sameLengthTamper[0] ^= 1;
        objects.put(objectPath(sha), sameLengthTamper);

        BusinessException remoteOpen = assertThrows(BusinessException.class,
                () -> instanceB.open(sha, (long) content.length));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, remoteOpen.getErrorCode());
        assertTrue(Files.notExists(cachePath(cacheB, sha)));

        Path third = temp.resolve("third.git");
        Files.write(third, content);
        BusinessException repeatedStore = assertThrows(BusinessException.class,
                () -> instanceA.store(sha, third));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, repeatedStore.getErrorCode());
        assertArrayEquals(content, Files.readAllBytes(cachePath(cacheA, sha)),
                "原有已核验缓存不能被此次失败的远端复核覆盖");
        assertTrue(Files.notExists(cachePath(cacheB, sha)), "篡改字节不得落入新实例缓存");
        assertEquals(1, requestCount("PUT"));
        assertStagingEmpty(cacheA);
        assertStagingEmpty(cacheB);
    }

    @Test
    void missingOversizedExpectedSizeAndTransportFailuresCleanStaging(@TempDir Path temp) throws Exception {
        startS3();
        Path cache = temp.resolve("cache");
        SourceBundleStore store = store(cache, 16);
        byte[] content = "0123456789".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(content);
        String key = objectPath(sha);

        assertEquals(ErrorCode.RESOURCE_NOT_FOUND,
                assertThrows(BusinessException.class, () -> store.open(sha)).getErrorCode());
        assertTrue(Files.notExists(cachePath(cache, sha)));

        objects.put(key, content);
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> store.open(sha, 9L)).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> store.open(sha, 11L)).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> store.open(sha, 0L)).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> store.open(sha, 17L)).getErrorCode());

        String oversizedSha = sha256("this-remote-object-is-over-sixteen-bytes".getBytes(StandardCharsets.UTF_8));
        objects.put(objectPath(oversizedSha), "this-remote-object-is-over-sixteen-bytes".getBytes(StandardCharsets.UTF_8));
        assertEquals(ErrorCode.RESOURCE_CONFLICT,
                assertThrows(BusinessException.class, () -> store.open(oversizedSha)).getErrorCode());

        forcedGetStatuses.put(key, 400);
        IOException transport = assertThrows(IOException.class, () -> store.open(sha));
        assertTrue(transport.getMessage().contains("400"));
        assertFalse(transport.getMessage().contains(SECRET_KEY));
        assertTrue(Files.notExists(cachePath(cache, sha)));
        assertStagingEmpty(cache);
    }

    @Test
    void storeRejectsWrongDigestEmptyOversizedAndNonRegularSourcesBeforeRemoteIO(@TempDir Path temp) throws Exception {
        startS3();
        Path cache = temp.resolve("cache");
        SourceBundleStore store = store(cache, 8);
        byte[] content = "12345678".getBytes(StandardCharsets.UTF_8);
        Path input = temp.resolve("input.git");
        Files.write(input, content);

        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> store.store(sha256("different"), input)).getErrorCode());

        Path empty = temp.resolve("empty.git");
        Files.createFile(empty);
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> store.store(sha256(new byte[0]), empty)).getErrorCode());

        Path oversized = temp.resolve("oversized.git");
        Files.write(oversized, "123456789".getBytes(StandardCharsets.UTF_8));
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> store.store(sha256("123456789"), oversized)).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> store.store(sha256(content), temp)).getErrorCode());
        assertTrue(objects.isEmpty());
        assertTrue(requests.isEmpty(), "本地来源不可信时不能发出 HEAD/PUT/GET");
        assertStagingEmpty(cache);
    }

    @Test
    void deleteIsIdempotentForRemoteObjectAndLocalCache(@TempDir Path temp) throws Exception {
        startS3();
        Path cache = temp.resolve("cache");
        SourceBundleStore store = store(cache, 128);
        byte[] content = "delete-source-bundle".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(content);
        Path input = temp.resolve("delete.git");
        Files.write(input, content);
        store.store(sha, input);
        assertTrue(objects.containsKey(objectPath(sha)));
        assertTrue(Files.isRegularFile(cachePath(cache, sha)));

        store.delete(sha);

        assertFalse(objects.containsKey(objectPath(sha)));
        assertTrue(Files.notExists(cachePath(cache, sha)));
        assertDoesNotThrow(() -> store.delete(sha));
        assertEquals(2, requestCount("DELETE"), "第二次 DELETE 收到 404，仍按幂等成功处理");
        assertStagingEmpty(cache);
    }

    @Test
    void configurationRejectsUnknownModeInheritsConnectionButNotPrefixAndNeverMixesCredentials(
            @TempDir Path temp) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> configuredStore("nfs", temp.resolve("bad"),
                "", "cn-north-4", "", "source-bundles", "SOURCE-AK", "SOURCE-SK",
                "", "cloide-source", "ARTIFACT-AK", "ARTIFACT-SK"));
        assertEquals("local", new SourceBundleStore(temp.resolve("local").toString(), 1024).storageBackend());

        startS3();
        Path inheritedCache = temp.resolve("inherited");
        SourceBundleStore inherited = configuredStore("s3", inheritedCache,
                "", "cn-north-4", "", "source-bundles", "SOURCE-AK", "SOURCE-SK",
                endpoint(), "cloide-source", "ARTIFACT-AK", "ARTIFACT-SK");
        assertEquals("s3", inherited.storageBackend());
        byte[] content = "inherit-artifacts-with-independent-prefix".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(content);
        Path input = temp.resolve("inherit.git");
        Files.write(input, content);
        inherited.store(sha, input);
        assertArrayEquals(content, objects.get(objectPath(sha)));
        assertTrue(objects.keySet().stream().noneMatch(key -> key.contains("/artifacts/")));

        IllegalArgumentException missingSourceCredential = assertThrows(IllegalArgumentException.class,
                () -> configuredStore("s3", temp.resolve("explicit"),
                        endpoint(), "cn-north-4", "cloide-source", "source-bundles", "", "",
                        "https://artifacts.invalid", "artifact-bucket", "ARTIFACT-AK", "ARTIFACT-SK"));
        assertTrue(missingSourceCredential.getMessage().contains("cloide.source-sync.s3.access-key"));
        assertFalse(missingSourceCredential.getMessage().contains("cloide.artifacts.s3.access-key"));
        assertFalse(missingSourceCredential.getMessage().contains("ARTIFACT-SK"));

        var sourceConfig = S3ObjectStorageConfig.forPrefix("cloide.source-sync.s3", endpoint(), "cn-north-4",
                "cloide-source", "source-bundles", "AK-NOT-IN-TOSTRING", "SK-NOT-IN-TOSTRING",
                true, true, 5, 15);
        assertFalse(sourceConfig.toString().contains("AK-NOT-IN-TOSTRING"));
        assertFalse(sourceConfig.toString().contains("SK-NOT-IN-TOSTRING"));
        assertStagingEmpty(inheritedCache);
    }

    @Test
    void invalidConcurrentWinnerRemainsResourceConflictAndNeverGetsReturned(@TempDir Path temp) throws Exception {
        startS3();
        Path cache = temp.resolve("cache");
        SourceBundleStore store = store(cache, 128);
        byte[] content = "verified-remote-wins-before-corrupt-race".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(content);
        objects.put(objectPath(sha), content);
        Path target = cachePath(cache, sha);

        // 确定性模拟“本地未命中检查后、原子移动前”出现损坏赢家，避免依赖 OS 或线程调度。
        try (MockedStatic<Files> files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.move(any(Path.class), eq(target), eq(StandardCopyOption.ATOMIC_MOVE)))
                    .thenAnswer(invocation -> {
                        Files.createDirectories(target.getParent());
                        Files.write(target, "corrupt-concurrent-winner".getBytes(StandardCharsets.UTF_8));
                        throw new FileAlreadyExistsException(target.toString());
                    });
            BusinessException conflict = assertThrows(BusinessException.class,
                    () -> store.open(sha, (long) content.length));
            assertEquals(ErrorCode.RESOURCE_CONFLICT, conflict.getErrorCode());
            assertInstanceOf(FileAlreadyExistsException.class, conflict.getSuppressed()[0]);
        }
        assertStagingEmpty(cache);
    }

    @Test
    void instanceBControllerDownloadsAndResumesAfterInstanceAUploadAndRevocationStopsRemoteIO(
            @TempDir Path temp) throws Exception {
        startS3();
        byte[] content = "controller-end-to-end-shared-git-bundle-payload".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(content);
        Path producer = temp.resolve("instance-a.git");
        Files.write(producer, content);
        SourceBundleStore instanceA = store(temp.resolve("instance-a-cache"), 4096);
        instanceA.store(sha, producer);

        AtomicBoolean transactionActive = new AtomicBoolean();
        SourceBundleStore instanceB = new SourceBundleStore(newClient(), temp.resolve("instance-b-empty-cache"), 4096) {
            @Override
            public Path open(String bundleSha, Long expectedBytes) throws IOException {
                assertFalse(transactionActive.get(), "S3 回源和本地缓存打开必须发生在事务提交之后");
                return super.open(bundleSha, expectedBytes);
            }
        };
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        TransactionStatus transactionStatus = mock(TransactionStatus.class);
        when(transactions.getTransaction(any())).thenReturn(transactionStatus);
        TransactionTemplate tx = new TransactionTemplate(transactions) {
            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> action) {
                transactionActive.set(true);
                try {
                    // super 在返回前完成 commit；finally 的 false 因而代表事务与行锁已释放。
                    super.executeWithoutResult(action);
                } finally {
                    transactionActive.set(false);
                }
            }
        };

        SourceSyncStore rows = mock(SourceSyncStore.class);
        RepositoryService repositories = mock(RepositoryService.class);
        ProjectAccess access = mock(ProjectAccess.class);
        LocalDateTime now = LocalDateTime.ofInstant(Instant.parse("2026-12-16T08:00:00Z"), ZoneOffset.UTC);
        SourceSync sync = new SourceSync(SYNC_ID, 1, 8, "33333333-3333-3333-3333-333333333333",
                2, 5, 1, "c".repeat(40), "t".repeat(40), "transferring", sha, (long) content.length,
                1, null, now.plusHours(2), now, now);
        when(rows.readForNode(2, SYNC_ID)).thenReturn(sync);
        when(rows.lockForNode(2, SYNC_ID)).thenReturn(sync);
        when(rows.lockGrantRow(GRANT_ID, 2, SYNC_ID)).thenReturn(Optional.of(
                new SourceSyncStore.GrantRow(SourceIdentityService.digest(GRANT_SECRET), now.plusMinutes(30))));
        when(access.canRun(anyLong(), anyLong(), anyLong())).thenReturn(true);
        @SuppressWarnings("unchecked")
        ObjectProvider<SourceSyncChannel> channel = mock(ObjectProvider.class);
        SourceSyncService service = new SourceSyncService(rows, mock(SourceIdentityService.class), repositories,
                mock(SourceBundleService.class), instanceB, mock(cloide.server.module.project.service.NodeCapabilities.class),
                access, tx, Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC), channel);
        SourceAgentController controller = new SourceAgentController(mock(AgentAuthenticationService.class), service);
        String grant = GRANT_ID + "." + GRANT_SECRET;

        int beforeFull = requestCount("GET");
        ResponseEntity<InputStreamResource> full = controller.content(SYNC_ID, 2, "node-token", grant, null);
        assertEquals(HttpStatus.OK, full.getStatusCode());
        assertEquals(content.length, full.getHeaders().getContentLength());
        assertEquals("bytes", full.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES));
        assertArrayEquals(content, responseBytes(full));
        assertEquals(beforeFull + 1, requestCount("GET"));
        assertTrue(Files.isRegularFile(cachePath(temp.resolve("instance-b-empty-cache"), sha)));

        int offset = 11;
        int beforeRange = requestCount("GET");
        ResponseEntity<InputStreamResource> range = controller.content(
                SYNC_ID, 2, "node-token", grant, "bytes=" + offset + "-");
        assertEquals(HttpStatus.PARTIAL_CONTENT, range.getStatusCode());
        assertEquals("bytes " + offset + "-" + (content.length - 1) + "/" + content.length,
                range.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertEquals(content.length - offset, range.getHeaders().getContentLength());
        assertArrayEquals(Arrays.copyOfRange(content, offset, content.length), responseBytes(range));
        assertEquals(beforeRange, requestCount("GET"), "Range 命中已核验缓存，不应回源");

        int beforeRevocation = requests.size();
        when(access.canRun(anyLong(), anyLong(), anyLong())).thenReturn(false);
        BusinessException revoked = assertThrows(BusinessException.class,
                () -> controller.content(SYNC_ID, 2, "node-token", grant, null));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, revoked.getErrorCode());
        verify(rows).complete(eq(SYNC_ID), eq("cancelled"), eq("access_revoked"), any());
        verify(rows).deleteGrantsForSync(SYNC_ID);

        // 同步作废后授权行已经删除；旧 grant 的 Range 重试同样不能触发本地打开或 S3 回源。
        when(rows.lockGrantRow(GRANT_ID, 2, SYNC_ID)).thenReturn(Optional.empty());
        BusinessException removedGrant = assertThrows(BusinessException.class, () -> controller.content(
                SYNC_ID, 2, "node-token", grant, "bytes=" + offset + "-"));
        assertEquals(ErrorCode.UNAUTHORIZED, removedGrant.getErrorCode());
        assertEquals(beforeRevocation, requests.size(), "撤权后的全量与 Range 请求都必须零对象存储 I/O");
        assertFalse(transactionActive.get());
        assertStagingEmpty(temp.resolve("instance-a-cache"));
        assertStagingEmpty(temp.resolve("instance-b-empty-cache"));
    }

    private void assertSameLocalBytesWithoutRemoteGet(SourceBundleStore store, String sha,
            byte[] content, int expectedGets) throws Exception {
        assertArrayEquals(content, Files.readAllBytes(store.open(sha, (long) content.length)));
        assertEquals(expectedGets, requestCount("GET"));
    }

    private SourceBundleStore store(Path cache, long maxBytes) {
        return new SourceBundleStore(newClient(), cache, maxBytes);
    }

    private S3CompatibleObjectClient newClient() {
        return new S3CompatibleObjectClient(new S3ObjectStorageConfig(endpoint(), "cn-north-4", "cloide-source",
                "source-bundles", ACCESS_KEY, SECRET_KEY, true, true, 5, 15));
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private SourceBundleStore configuredStore(String storage, Path cache,
            String sourceEndpoint, String sourceRegion, String sourceBucket, String sourcePrefix,
            String sourceAccessKey, String sourceSecretKey, String artifactEndpoint,
            String artifactBucket, String artifactAccessKey, String artifactSecretKey) {
        return new SourceBundleStore(storage, cache.toString(), 4096,
                sourceEndpoint, sourceRegion, sourceBucket, sourcePrefix, sourceAccessKey, sourceSecretKey,
                true, true, 5, 15, artifactEndpoint, "cn-north-4", artifactBucket,
                artifactAccessKey, artifactSecretKey, true, true, 5, 15);
    }

    private void startS3() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cloide-source/", this::handle);
        server.start();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        byte[] requestBody = exchange.getRequestBody().readAllBytes();
        requests.add(new Request(exchange.getRequestMethod(), path,
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("x-amz-content-sha256"), requestBody));
        try (exchange) {
            switch (exchange.getRequestMethod()) {
                case "HEAD" -> exchange.sendResponseHeaders(objects.containsKey(path) ? 200 : 404, -1);
                case "PUT" -> {
                    objects.put(path, requestBody);
                    exchange.sendResponseHeaders(200, -1);
                }
                case "GET" -> get(exchange, path);
                case "DELETE" -> exchange.sendResponseHeaders(objects.remove(path) == null ? 404 : 204, -1);
                default -> exchange.sendResponseHeaders(405, -1);
            }
        }
    }

    private void get(HttpExchange exchange, String path) throws IOException {
        Integer forced = forcedGetStatuses.get(path);
        if (forced != null) {
            exchange.sendResponseHeaders(forced, -1);
            return;
        }
        byte[] body = objects.get(path);
        if (body == null) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private int requestCount(String method) {
        return (int) requests.stream().filter(request -> request.method().equals(method)).count();
    }

    private static String objectPath(String sha) {
        return "/cloide-source/source-bundles/" + sha.substring(0, 2) + "/" + sha + "/bundle.git";
    }

    private static Path cachePath(Path cache, String sha) {
        return cache.toAbsolutePath().normalize().resolve(sha.substring(0, 2)).resolve(sha);
    }

    private static void assertStagingEmpty(Path cache) throws IOException {
        Path staging = cache.toAbsolutePath().normalize().resolve(".staging");
        if (Files.notExists(staging)) return;
        try (var children = Files.list(staging)) {
            assertEquals(0, children.count(), "暂存目录不得残留文件: " + staging);
        }
    }

    private static byte[] responseBytes(ResponseEntity<InputStreamResource> response) throws IOException {
        try (InputStream input = response.getBody().getInputStream()) {
            return input.readAllBytes();
        }
    }

    private static String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Request(String method, String path, String authorization, String payloadSha, byte[] body) { }
}
