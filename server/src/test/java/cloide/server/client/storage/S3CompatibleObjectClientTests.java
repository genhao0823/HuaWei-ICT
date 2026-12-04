package cloide.server.client.storage;

import static org.junit.jupiter.api.Assertions.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class S3CompatibleObjectClientTests {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void configRejectsCleartextHttpUnlessExplicitlyAllowedAndHidesSecretsInToString() {
        assertThrows(IllegalArgumentException.class, () -> new S3ObjectStorageConfig(
                "http://obs.cn-north-4.myhuaweicloud.com", "cn-north-4", "cloide-bucket",
                "artifacts", "AK-TEST", "SK-SECRET", false, false, 10, 60));

        assertThrows(IllegalArgumentException.class, () -> new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com", "cn-north-4", "BAD_BUCKET",
                "artifacts", "AK-TEST", "SK-SECRET", false, false, 10, 60));

        assertThrows(IllegalArgumentException.class, () -> new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com", "cn-north-4", "cloide-bucket",
                "../escape", "AK-TEST", "SK-SECRET", false, false, 10, 60));

        var valid = new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com/", "cn-north-4", "cloide-bucket",
                "/artifacts/", "AK-TOP-SECRET", "SK-TOP-SECRET", false, false, 10, 60);
        assertEquals("https://obs.cn-north-4.myhuaweicloud.com", valid.endpoint());
        assertEquals("artifacts", valid.prefix());
        assertFalse(valid.toString().contains("AK-TOP-SECRET"));
        assertFalse(valid.toString().contains("SK-TOP-SECRET"));
    }

    @Test
    void buildsVirtualHostedAndPathStyleUrisAndProducesDeterministicSigV4() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-02T08:00:00Z"), ZoneOffset.UTC);

        var obsVirtual = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com:443", "cn-north-4", "cloide-prod",
                "artifacts", "AKIAEXAMPLE", "SECRETEXAMPLE", false, false, 10, 60), fixed);
        URI virtualUri = obsVirtual.buildUri(obsVirtual.objectKey("ab/" + "a".repeat(64) + "/blob"));
        assertEquals("https://cloide-prod.obs.cn-north-4.myhuaweicloud.com/artifacts/ab/" + "a".repeat(64) + "/blob",
                virtualUri.toString());

        var pathStyle = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                "http://127.0.0.1:9000", "cn-north-4", "cloide-dev",
                "", "AKIAEXAMPLE", "SECRETEXAMPLE", true, true, 10, 60), fixed);
        URI pathUri = pathStyle.buildUri(pathStyle.objectKey("ab/file.bin"));
        assertEquals("http://127.0.0.1:9000/cloide-dev/ab/file.bin", pathUri.toString());

        var signed1 = obsVirtual.sign("HEAD", virtualUri, S3CompatibleObjectClient.EMPTY_PAYLOAD_SHA256, null);
        var signed2 = obsVirtual.sign("HEAD", virtualUri, S3CompatibleObjectClient.EMPTY_PAYLOAD_SHA256, null);
        assertEquals(signed1.authorization(), signed2.authorization());
        assertTrue(signed1.authorization().startsWith(
                "AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261202/cn-north-4/s3/aws4_request, "
                        + "SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature="));
        assertEquals("20261202T080000Z", signed1.amzDate());
    }

    @Test
    void performsSignedPutHeadGetAgainstLoopbackS3Server(@TempDir Path tempDir) throws Exception {
        Map<String, byte[]> store = new ConcurrentHashMap<>();
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicReference<String> lastShaHeader = new AtomicReference<>();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cloide-test/", exchange -> handleS3(exchange, store, lastAuth, lastShaHeader));
        server.start();

        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var client = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                endpoint, "cn-north-4", "cloide-test", "artifacts",
                "TEST-AK", "TEST-SK", true, true, 5, 15));

        byte[] payload = "huawei-obs-compatible-artifact".getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        Path file = tempDir.resolve("sample.bin");
        Files.write(file, payload);

        String key = client.objectKey(sha.substring(0, 2) + "/" + sha + "/blob");
        assertFalse(client.exists(key));

        client.putObject(key, file, payload.length, sha);
        assertTrue(lastAuth.get().startsWith("AWS4-HMAC-SHA256 Credential=TEST-AK/"));
        assertTrue(lastAuth.get().contains("SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date"));
        assertEquals(sha, lastShaHeader.get());
        assertTrue(client.exists(key));

        try (var stream = client.getObject(key)) {
            assertArrayEquals(payload, stream.readAllBytes());
        }

        var missing = assertThrows(BusinessException.class, () -> client.getObject(client.objectKey("ff/missing")));
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, missing.getErrorCode());
    }

    @Test
    void plainHttpIsAcceptedOnlyForLiteralLoopbackHosts() {
        for (String endpoint : List.of("http://127.0.0.1:9000", "http://127.0.0.2:9000", "http://localhost:9000",
                "http://LOCALHOST", "http://[::1]:9000", "http://[0:0:0:0:0:0:0:1]:9000")) {
            assertDoesNotThrow(() -> config(endpoint, true), endpoint);
        }
        // 显式开启 allow-insecure-http 也不放行非回环地址（含内网、公网、伪装成回环前缀的域名）。
        for (String endpoint : List.of("http://10.0.0.5:9000", "http://192.168.1.10", "http://minio.internal:9000",
                "http://127.0.0.1.evil.example", "http://127.1", "http://127.0.0.256", "http://0.0.0.0:9000",
                "http://obs.cn-north-4.myhuaweicloud.com", "http://127.0.0.1.:9000", "http://localhost.:9000",
                "http://2130706433", "http://0x7f.0.0.1", "http://0177.0.0.1", "http://[::ffff:127.0.0.1]",
                "http://[0::1]", "http://127.0.0.1@evil.example")) {
            assertThrows(IllegalArgumentException.class, () -> config(endpoint, true), endpoint);
        }
        // 未开启开关时回环也拒绝；HTTPS 不受开关影响。
        assertThrows(IllegalArgumentException.class, () -> config("http://127.0.0.1:9000", false));
        assertThrows(IllegalArgumentException.class, () -> config("ftp://127.0.0.1", true));
        assertDoesNotThrow(() -> config("https://10.0.0.5:9443", false));
    }

    /**
     * 完整签名钉死：期望值由独立的 Python 标准库实现 {@code scripts/api-test/sigv4_reference.py} 计算
     * （该脚本先复现 AWS S3 文档 GET Object 示例签名 f0e8bdb8…bdb41 作为自校验），不是由被测 Java 代码自己生成的。
     * 改签名逻辑后用 {@code python3 scripts/api-test/sigv4_reference.py} 重新核对。
     */
    @Test
    void sigV4CanonicalRequestAndSignatureArePinnedToAnIndependentReference() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-02T08:00:00Z"), ZoneOffset.UTC);
        var obs = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com", "cn-north-4", "cloide-prod",
                "artifacts", "AKIAEXAMPLE", "SECRETEXAMPLE", false, false, 10, 60), fixed);
        URI head = obs.buildUri(obs.objectKey("ab/" + "a".repeat(64) + "/blob"));
        var signedHead = obs.sign("HEAD", head, S3CompatibleObjectClient.EMPTY_PAYLOAD_SHA256, null);
        assertEquals("HEAD\n/artifacts/ab/" + "a".repeat(64) + "/blob\n\n"
                + "host:cloide-prod.obs.cn-north-4.myhuaweicloud.com\n"
                + "x-amz-content-sha256:" + S3CompatibleObjectClient.EMPTY_PAYLOAD_SHA256 + "\n"
                + "x-amz-date:20261202T080000Z\n\n"
                + "host;x-amz-content-sha256;x-amz-date\n"
                + S3CompatibleObjectClient.EMPTY_PAYLOAD_SHA256, signedHead.canonicalRequest());
        assertEquals("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261202/cn-north-4/s3/aws4_request, "
                + "SignedHeaders=host;x-amz-content-sha256;x-amz-date, "
                + "Signature=d4e0d45e78c5060ab8a852a25cb23c96a9132de01c26bcd2ae53ecf3aacb46d2",
                signedHead.authorization());

        var minio = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                "http://127.0.0.1:9000", "cn-north-4", "cloide-dev",
                "", "AKIAEXAMPLE", "SECRETEXAMPLE", true, true, 10, 60), fixed);
        URI put = minio.buildUri(minio.objectKey("ab/file name+1.bin"));
        assertEquals("http://127.0.0.1:9000/cloide-dev/ab/file%20name%2B1.bin", put.toString());
        var signedPut = minio.sign("PUT", put, "b".repeat(64), "application/octet-stream");
        assertEquals("PUT\n/cloide-dev/ab/file%20name%2B1.bin\n\n"
                + "content-type:application/octet-stream\n"
                + "host:127.0.0.1:9000\n"
                + "x-amz-content-sha256:" + "b".repeat(64) + "\n"
                + "x-amz-date:20261202T080000Z\n\n"
                + "content-type;host;x-amz-content-sha256;x-amz-date\n"
                + "b".repeat(64), signedPut.canonicalRequest());
        assertEquals("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261202/cn-north-4/s3/aws4_request, "
                + "SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date, "
                + "Signature=c56a21a3b62c033bbc1e3132ceac27a5eb84bfa625eea20c9c4de9ee85d1a0f3",
                signedPut.authorization());
    }

    @Test
    void retriesFiveHundredsWithBackoffAndResignsEachAttempt(@TempDir Path tempDir) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> dates = new CopyOnWriteArrayList<>();
        List<Integer> putSizes = new CopyOnWriteArrayList<>();
        // 第 1、2 次 503/502，第 3 次成功；GET 第 1 次 500 带响应体，第 2 次成功。
        startServer(exchange -> {
            int n = calls.incrementAndGet();
            dates.add(exchange.getRequestHeaders().getFirst("x-amz-date"));
            byte[] body = exchange.getRequestBody().readAllBytes();
            String method = exchange.getRequestMethod();
            if ("PUT".equals(method)) {
                putSizes.add(body.length);
            }
            int status = switch (method) {
                case "HEAD" -> n == 1 ? 503 : n == 2 ? 502 : 200;
                case "PUT" -> n == 4 ? 504 : 200;
                case "GET" -> n == 6 ? 500 : 200;
                default -> 405;
            };
            byte[] reply = status == 200 && "GET".equals(method) ? "ok".getBytes(StandardCharsets.UTF_8)
                    : status == 500 ? "<Error>InternalError</Error>".getBytes(StandardCharsets.UTF_8) : null;
            exchange.sendResponseHeaders(status, reply == null ? -1 : reply.length);
            if (reply != null) {
                exchange.getResponseBody().write(reply);
            }
            exchange.close();
        });
        List<Duration> sleeps = new ArrayList<>();
        AtomicInteger tick = new AtomicInteger();
        Clock ticking = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() {
                return Instant.parse("2026-12-02T08:00:00Z").plusSeconds(tick.getAndIncrement());
            }
        };
        var client = new S3CompatibleObjectClient(loopbackConfig(), ticking, sleeps::add);

        assertTrue(client.exists("ab/blob"));
        assertEquals(3, calls.get());
        assertEquals(List.of(Duration.ofMillis(200), Duration.ofMillis(400)), sleeps);
        assertEquals(3, dates.stream().distinct().count(), "每次重试都重新签名");

        byte[] payload = "retry-put".getBytes(StandardCharsets.UTF_8);
        Path file = tempDir.resolve("p.bin");
        Files.write(file, payload);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        client.putObject("ab/p.bin", file, payload.length, sha);
        assertEquals(5, calls.get());
        assertEquals(List.of(payload.length, payload.length), putSizes, "重试时重新发送完整文件体");

        try (var stream = client.getObject("ab/p.bin")) {
            assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
        }
        assertEquals(7, calls.get());
    }

    @Test
    void stopsAfterThreeAttemptsAndNeverRetriesClientErrors() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Integer> status = new AtomicReference<>(503);
        startServer(exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(status.get(), -1);
            exchange.close();
        });
        List<Duration> sleeps = new ArrayList<>();
        var client = new S3CompatibleObjectClient(loopbackConfig(), Clock.systemUTC(), sleeps::add);

        var failed = assertThrows(IOException.class, () -> client.exists("ab/blob"));
        assertTrue(failed.getMessage().contains("503"));
        assertEquals(S3CompatibleObjectClient.MAX_ATTEMPTS, calls.get());
        assertEquals(2, sleeps.size());

        for (int clientError : List.of(400, 403, 404)) {
            calls.set(0);
            status.set(clientError);
            if (clientError == 404) {
                assertFalse(client.exists("ab/blob"));
            } else {
                assertThrows(IOException.class, () -> client.exists("ab/blob"));
            }
            assertEquals(1, calls.get(), "4xx 不重试: " + clientError);
        }
        sleeps.clear();
        calls.set(0);
        status.set(501);
        assertThrows(IOException.class, () -> client.exists("ab/blob"));
        assertEquals(1, calls.get(), "501 Not Implemented 不是瞬时故障，不重试");
        assertTrue(sleeps.isEmpty());
    }

    @Test
    void retriesDroppedConnectionsThenSurfacesTheIoError() throws Exception {
        // 接受连接后立即关闭、不回任何字节：模拟负载均衡/网关重置连接，HttpClient 抛 IOException。
        AtomicInteger accepted = new AtomicInteger();
        try (var socket = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (var conn = socket.accept()) {
                        accepted.incrementAndGet();
                    } catch (IOException ignored) {
                        return;
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            List<Duration> sleeps = new ArrayList<>();
            var client = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                    "http://127.0.0.1:" + socket.getLocalPort(), "cn-north-4", "cloide-test", "", "TEST-AK",
                    "TEST-SK", true, true, 2, 5), Clock.systemUTC(), sleeps::add);

            var failed = assertThrows(IOException.class, () -> client.exists("ab/blob"));
            assertFalse(String.valueOf(failed.getMessage()).contains("TEST-SK"));
            assertEquals(List.of(Duration.ofMillis(200), Duration.ofMillis(400)), sleeps);
            // JDK HttpClient 对没收到任何响应字节的 HEAD/GET 自身可能再试一次（实现行为，本机 JDK 21 实测共 6 个连接），
            // 所以只断言下限，不依赖其次数。
            assertTrue(accepted.get() >= S3CompatibleObjectClient.MAX_ATTEMPTS);
        }
    }

    @Test
    void putIsResentInFullAfterTheConnectionDropsMidBody(@TempDir Path tempDir) throws Exception {
        // 第一次连接只读部分请求体就重置；第二次读完整请求并回 200。JDK 不会自行重发带文件体的 PUT，所以恰好 2 个连接。
        byte[] payload = new byte[64 * 1024];
        java.util.Arrays.fill(payload, (byte) 'z');
        Path file = tempDir.resolve("big.bin");
        Files.write(file, payload);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        AtomicInteger accepted = new AtomicInteger();
        List<Integer> fullBodies = new CopyOnWriteArrayList<>();
        try (var socket = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (var conn = socket.accept()) {
                        int n = accepted.incrementAndGet();
                        var in = conn.getInputStream();
                        int contentLength = readHeaders(in);
                        if (n == 1) {
                            in.readNBytes(1024);
                            conn.setSoLinger(true, 0);
                            continue;
                        }
                        fullBodies.add(in.readNBytes(contentLength).length);
                        conn.getOutputStream().write(
                                "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                        .getBytes(StandardCharsets.US_ASCII));
                        conn.getOutputStream().flush();
                    } catch (IOException ignored) {
                        if (socket.isClosed()) {
                            return;
                        }
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            List<Duration> sleeps = new ArrayList<>();
            var client = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                    "http://127.0.0.1:" + socket.getLocalPort(), "cn-north-4", "cloide-test", "", "TEST-AK",
                    "TEST-SK", true, true, 2, 5), Clock.systemUTC(), sleeps::add);

            client.putObject("ab/big.bin", file, payload.length, sha);
            assertEquals(2, accepted.get());
            assertEquals(List.of(payload.length), fullBodies);
            assertEquals(List.of(Duration.ofMillis(200)), sleeps);
        }
    }

    @Test
    void interruptDuringBackoffStopsRetryingAndKeepsTheInterruptFlag() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        startServer(exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        var client = new S3CompatibleObjectClient(loopbackConfig(), Clock.systemUTC(), duration -> {
            throw new InterruptedException("shutdown");
        });
        try {
            var failed = assertThrows(IOException.class, () -> client.exists("ab/blob"));
            assertTrue(failed.getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, calls.get());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void tooManyRequestsIsNotRetried() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        startServer(exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
        });
        List<Duration> sleeps = new ArrayList<>();
        var client = new S3CompatibleObjectClient(loopbackConfig(), Clock.systemUTC(), sleeps::add);
        assertThrows(IOException.class, () -> client.exists("ab/blob"));
        assertEquals(1, calls.get());
        assertTrue(sleeps.isEmpty());
    }

    /** 读到空行为止，返回 Content-Length（没有则 0）。 */
    private static int readHeaders(java.io.InputStream in) throws IOException {
        var line = new StringBuilder();
        int contentLength = 0;
        int prev = -1;
        int b;
        while ((b = in.read()) != -1) {
            if (prev == '\r' && b == '\n') {
                String header = line.substring(0, line.length() - 1);
                if (header.isEmpty()) {
                    return contentLength;
                }
                if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                    contentLength = Integer.parseInt(header.substring(15).trim());
                }
                line.setLength(0);
            } else {
                line.append((char) b);
            }
            prev = b;
        }
        throw new IOException("connection closed before headers ended");
    }

    private void startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
    }

    private S3ObjectStorageConfig loopbackConfig() {
        return new S3ObjectStorageConfig("http://127.0.0.1:" + server.getAddress().getPort(), "cn-north-4",
                "cloide-test", "", "TEST-AK", "TEST-SK", true, true, 5, 15);
    }

    private static S3ObjectStorageConfig config(String endpoint, boolean allowInsecureHttp) {
        return new S3ObjectStorageConfig(endpoint, "cn-north-4", "cloide-test", "", "AK", "SK",
                true, allowInsecureHttp, 5, 15);
    }

    private static void handleS3(HttpExchange exchange, Map<String, byte[]> store,
            AtomicReference<String> lastAuth, AtomicReference<String> lastShaHeader) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        lastShaHeader.set(exchange.getRequestHeaders().getFirst("x-amz-content-sha256"));
        switch (exchange.getRequestMethod()) {
            case "HEAD" -> {
                byte[] existing = store.get(path);
                if (existing == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.getResponseHeaders().set("Content-Length", String.valueOf(existing.length));
                    exchange.sendResponseHeaders(200, -1);
                }
            }
            case "PUT" -> {
                byte[] body = exchange.getRequestBody().readAllBytes();
                store.put(path, body);
                exchange.sendResponseHeaders(200, -1);
            }
            case "GET" -> {
                byte[] existing = store.get(path);
                if (existing == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.sendResponseHeaders(200, existing.length);
                    exchange.getResponseBody().write(existing);
                }
            }
            default -> exchange.sendResponseHeaders(405, -1);
        }
        exchange.close();
    }
}
