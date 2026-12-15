package cloide.server.ssh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloide.server.config.AppProperties;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.schmizz.sshj.common.Buffer;
import org.junit.jupiter.api.Test;

/**
 * 验证 sshj 主机密钥 verifier 的算法选择和指纹校验行为，以及握手/连接失败阶段的超时分类。
 */
class SshConnectionTesterTests {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 2223;

    /** 验证空算法列表会让 sshj 使用默认主机密钥算法协商，不改变当前行为。 */
    @Test
    void findExistingAlgorithmsShouldKeepDefaultNegotiation() {
        SshConnectionTester.CapturingHostKeyVerifier verifier =
                new SshConnectionTester.CapturingHostKeyVerifier("SHA256:unused", null);

        assertEquals(List.of(), verifier.findExistingAlgorithms(HOST, PORT));
    }

    /** 验证正确的 RSA 公钥指纹和算法可以通过主机身份校验。 */
    @Test
    void verifyShouldAcceptMatchingRsaFingerprintAndAlgorithm() throws Exception {
        KeyPair keyPair = generateRsaKeyPair();
        String fingerprint = sha256Fingerprint(keyPair.getPublic());
        SshConnectionTester.CapturingHostKeyVerifier verifier =
                new SshConnectionTester.CapturingHostKeyVerifier(fingerprint, "ssh-rsa");

        assertTrue(verifier.verify(HOST, PORT, keyPair.getPublic()));
        assertTrue(verifier.matched());
        assertEquals("ssh-rsa", verifier.observedAlgorithm());
    }

    /** 验证错误指纹不能通过，即使公钥算法登记正确。 */
    @Test
    void verifyShouldRejectWrongFingerprint() throws Exception {
        KeyPair keyPair = generateRsaKeyPair();
        SshConnectionTester.CapturingHostKeyVerifier verifier =
                new SshConnectionTester.CapturingHostKeyVerifier(
                        "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "ssh-rsa");

        assertFalse(verifier.verify(HOST, PORT, keyPair.getPublic()));
        assertFalse(verifier.matched());
        assertEquals("ssh-rsa", verifier.observedAlgorithm());
    }

    /** 验证指纹正确但算法登记不匹配时仍拒绝主机身份。 */
    @Test
    void verifyShouldRejectAlgorithmMismatch() throws Exception {
        KeyPair keyPair = generateRsaKeyPair();
        SshConnectionTester.CapturingHostKeyVerifier verifier =
                new SshConnectionTester.CapturingHostKeyVerifier(sha256Fingerprint(keyPair.getPublic()), "ED25519");

        assertFalse(verifier.verify(HOST, PORT, keyPair.getPublic()));
        assertFalse(verifier.matched());
    }

    /** 验证观察模式（指纹为 null）只记录公钥，不比对且 matched 恒为 true。 */
    @Test
    void observeModeShouldRecordKeyWithoutFingerprintComparison() throws Exception {
        KeyPair keyPair = generateRsaKeyPair();
        String fingerprint = sha256Fingerprint(keyPair.getPublic());
        SshConnectionTester.CapturingHostKeyVerifier verifier =
                new SshConnectionTester.CapturingHostKeyVerifier(null, null);

        assertTrue(verifier.verify(HOST, PORT, keyPair.getPublic()));
        assertTrue(verifier.matched());
        assertEquals("ssh-rsa", verifier.observedAlgorithm());
        assertEquals(fingerprint, verifier.observedFingerprint());
    }

    /** 验证握手阶段读取服务器标识超时被分类为 TIMEOUT 而非 CONNECTION_FAILED。 */
    @Test
    void handshakeReadTimeoutShouldBeClassifiedAsTimeout() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            int port = server.getLocalPort();
            SshConnectionTester tester = connectionTester(port, 1, 30, 30);

            SshConnectionException exception = assertThrows(SshConnectionException.class,
                    () -> tester.verifyHostKey(HOST, port, "SHA256:unused"));

            assertEquals(SshConnectionException.Category.TIMEOUT, exception.getCategory());
        }
    }

    /** 验证连接被拒绝时仍分类为 CONNECTION_FAILED，不误报为超时。 */
    @Test
    void connectionRefusedShouldBeClassifiedAsConnectionFailed() throws Exception {
        int port;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            port = server.getLocalPort();
        }
        SshConnectionTester tester = connectionTester(port, 10, 15, 30);

        SshConnectionException exception = assertThrows(SshConnectionException.class,
                () -> tester.verifyHostKey(HOST, port, "SHA256:unused"));

        assertEquals(SshConnectionException.Category.CONNECTION_FAILED, exception.getCategory());
        assertEquals(1, tester.availableConnectionPermits());
    }

    /** 验证整体连接超时取消仍分类为 TIMEOUT。 */
    @Test
    void overallTimeoutShouldBeClassifiedAsTimeout() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            int port = server.getLocalPort();
            SshConnectionTester tester = connectionTester(port, 30, 30, 1);

            SshConnectionException exception = assertThrows(SshConnectionException.class,
                    () -> tester.verifyHostKey(HOST, port, "SHA256:unused"));

            assertEquals(SshConnectionException.Category.TIMEOUT, exception.getCategory());
        }
    }

    /** 任务尚未启动即超时取消时必须归还许可，且取消后的任务不得再执行 SSH 解析。 */
    @Test
    void timeoutBeforeTaskStartsShouldReleasePermitWithoutStartingTask() throws Exception {
        AppProperties properties = new AppProperties();
        properties.getSsh().setConnectTimeoutSeconds(1);
        properties.getSsh().setSocketTimeoutSeconds(1);
        properties.getSsh().setTotalTimeoutSeconds(1);
        properties.getSsh().setMaxConcurrentConnections(1);
        SshOutboundPolicy policy = mock(SshOutboundPolicy.class);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        CountDownLatch workerOccupied = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        SshConnectionTester tester = new SshConnectionTester(policy, properties, executor);
        try {
            executor.submit(() -> {
                workerOccupied.countDown();
                try {
                    releaseWorker.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(workerOccupied.await(5, TimeUnit.SECONDS));

            SshConnectionException exception = assertThrows(SshConnectionException.class,
                    () -> tester.verifyHostKey(HOST, 2223, "SHA256:unused"));

            assertEquals(SshConnectionException.Category.TIMEOUT, exception.getCategory());
            assertEquals(1, tester.availableConnectionPermits());
        } finally {
            releaseWorker.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            tester.close();
        }

        // 任务在启动前已被取消：阻塞 Worker 释放后也不应进入 connect 的地址解析。
        verify(policy, never()).resolveAndValidate(anyString(), anyInt());
        assertEquals(1, tester.availableConnectionPermits());
    }

    /** 正在运行的任务超时被取消后，许可必须在任务完成清理时恰好归还一次。 */
    @Test
    void timeoutWhileTaskRunningShouldReleasePermitAfterTaskCleanup() throws Exception {
        AppProperties properties = new AppProperties();
        properties.getSsh().setConnectTimeoutSeconds(1);
        properties.getSsh().setSocketTimeoutSeconds(1);
        properties.getSsh().setTotalTimeoutSeconds(1);
        properties.getSsh().setMaxConcurrentConnections(1);
        CountDownLatch holdTask = new CountDownLatch(1);
        CountDownLatch enteredTask = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        SshOutboundPolicy policy = mock(SshOutboundPolicy.class);
        when(policy.resolveAndValidate(anyString(), anyInt())).thenAnswer(invocation -> {
            enteredTask.countDown();
            try {
                holdTask.await();
            } catch (InterruptedException exception) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
                throw new SshConnectionException(SshConnectionException.Category.TIMEOUT, exception);
            }
            throw new IllegalStateException("task was not cancelled");
        });
        CountDownLatch taskFinished = new CountDownLatch(1);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>()) {
            @Override
            protected void afterExecute(Runnable runnable, Throwable throwable) {
                super.afterExecute(runnable, throwable);
                taskFinished.countDown();
            }
        };
        SshConnectionTester tester = new SshConnectionTester(policy, properties, executor);
        try {
            SshConnectionException exception = assertThrows(SshConnectionException.class,
                    () -> tester.verifyHostKey(HOST, 2223, "SHA256:unused"));

            assertEquals(SshConnectionException.Category.TIMEOUT, exception.getCategory());
            assertTrue(enteredTask.await(5, TimeUnit.SECONDS));
            assertTrue(taskFinished.await(5, TimeUnit.SECONDS));
            assertTrue(interrupted.get());
            assertEquals(1, tester.availableConnectionPermits());
        } finally {
            holdTask.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            tester.close();
        }
    }

    /** 使用指定超时参数和允许端口构造不依赖 Spring 上下文的连接测试器。 */
    private SshConnectionTester connectionTester(int allowedPort, int connectTimeoutSeconds,
            int socketTimeoutSeconds, int totalTimeoutSeconds) {
        AppProperties properties = new AppProperties();
        properties.getSsh().setAllowedPorts(List.of(allowedPort));
        properties.getSsh().setAllowedCidrs(List.of("127.0.0.0/8"));
        properties.getSsh().setConnectTimeoutSeconds(connectTimeoutSeconds);
        properties.getSsh().setSocketTimeoutSeconds(socketTimeoutSeconds);
        properties.getSsh().setTotalTimeoutSeconds(totalTimeoutSeconds);
        properties.getSsh().setMaxConcurrentConnections(1);
        return new SshConnectionTester(new SshOutboundPolicy(properties), properties);
    }

    /** 使用 SSH 公钥 blob 计算与 OpenSSH 和 sshj 一致的无填充 SHA-256 指纹。 */
    private String sha256Fingerprint(PublicKey key) throws Exception {
        byte[] keyBlob = new Buffer.PlainBuffer().putPublicKey(key).getCompactData();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(keyBlob);
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
    }

    /** 生成测试专用 RSA 公钥，不写入磁盘或测试资源。 */
    private KeyPair generateRsaKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }
}
