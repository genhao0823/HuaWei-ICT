package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class GitHubCredentialTests {
    private static final long ADMIN = 7L;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T11:00:00Z"), ZoneOffset.UTC);
    private JdbcTemplate jdbc;
    private ProjectAccess access;
    private GitHubCredentialService credentials;
    private GitHubApp app;
    private Path keyFile, secretFile, previousFile;

    @BeforeEach
    void open() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V98__github_app_credential_checks.sql"))
                .execute(db);
        access = mock(ProjectAccess.class);
        when(access.principal()).thenReturn(
                new AuthenticatedUser(ADMIN, "admin", "admin", "approved", null, null));
        keyFile = writeKey(Files.createTempDirectory("gh-key"), "app.pem");
        Path dir = Files.createTempDirectory("gh-secrets");
        secretFile = dir.resolve("webhook");
        previousFile = dir.resolve("webhook.previous");
        Files.writeString(secretFile, "file-secret\n");
        Files.writeString(previousFile, "previous-secret\n");
        app = new GitHubApp(json, clock, URI.create("http://127.0.0.1"), "91", keyFile.toString(), 17,
                "acme", "acme/template", "config-secret", secretFile.toString(), previousFile.toString(),
                Duration.ofSeconds(1));
        credentials = new GitHubCredentialService(jdbc, access, app, clock);
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void checkIsAuditedIdempotentAndStoresNoSecrets() throws Exception {
        UUID request = UUID.randomUUID();
        var first = credentials.check(request);
        assertTrue(first.appConfigured());
        assertTrue(first.privateKeyReadable());
        assertTrue(first.webhookSecretReady());
        assertEquals(List.of("config", "file", "previous-file"), first.webhookSecretSources());
        var publicFingerprint = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(publicKey(keyFile).getEncoded()));
        assertEquals(publicFingerprint, first.privateKeyFingerprint());
        assertEquals(ADMIN, first.actorId());
        assertEquals(Instant.parse("2026-12-15T11:00:00Z"),
                first.checkedAt().toInstant(ZoneOffset.UTC));

        var replay = credentials.check(request);
        assertEquals(first.checkId(), replay.checkId());
        assertEquals(1, credentials.list().size());
        for (String column : List.of("check_id", "request_id", "private_key_fingerprint",
                "webhook_secret_sources")) {
            String stored = jdbc.queryForObject(
                    "SELECT " + column + " FROM github_app_credential_checks", String.class);
            assertFalse(stored.contains("config-secret"));
            assertFalse(stored.contains("file-secret"));
            assertFalse(stored.contains("previous-secret"));
            assertFalse(stored.contains("PRIVATE KEY"));
        }
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER,
                assertThrows(BusinessException.class, () -> credentials.check(null)).getErrorCode());
    }

    @Test
    void unreadableKeyAndEmptySecretsAreReportedWithoutSecrets() {
        var missing = new GitHubApp(json, clock, URI.create("http://127.0.0.1"), "91",
                keyFile.resolveSibling("missing.pem").toString(), 17, "acme", "acme/template", "",
                secretFile.resolveSibling("missing-secret").toString(), "", Duration.ofSeconds(1));
        credentials = new GitHubCredentialService(jdbc, access, missing, clock);
        var check = credentials.check(UUID.randomUUID());
        assertTrue(check.appConfigured());
        assertFalse(check.privateKeyReadable());
        assertNull(check.privateKeyFingerprint());
        assertFalse(check.webhookSecretReady());
        assertTrue(check.webhookSecretSources().isEmpty());
    }

    @Test
    void nonAdminCannotCheckOrList() {
        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(access).requireAdmin();
        assertEquals(ErrorCode.FORBIDDEN,
                assertThrows(BusinessException.class, () -> credentials.check(UUID.randomUUID())).getErrorCode());
        assertEquals(ErrorCode.FORBIDDEN,
                assertThrows(BusinessException.class, credentials::list).getErrorCode());
    }

    @Test
    void privateKeyAndWebhookSecretsReloadFromFilesWithoutRestart() throws Exception {
        Files.deleteIfExists(previousFile);
        var rotating = new GitHubApp(json, clock, URI.create("http://127.0.0.1"), "91", keyFile.toString(), 17,
                "acme", "acme/template", "", secretFile.toString(), previousFile.toString(), Duration.ofSeconds(1));
        byte[] body = "{\"action\":\"opened\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals(List.of("file"), rotating.inspectCredentials().webhookSecretSources());
        rotating.verify(body, sign("file-secret", body));
        assertCode(ErrorCode.UNAUTHORIZED, () -> rotating.verify(body, sign("new-secret", body)));

        var parsedA = rotating.jwt();
        var keyA = publicKey(keyFile);
        Jwts.parser().verifyWith(keyA).clock(() -> java.util.Date.from(clock.instant())).build()
                .parseSignedClaims(parsedA);
        String fingerprintA = rotating.inspectCredentials().privateKeyFingerprint();

        Path keyB = writeKey(Files.createTempDirectory("gh-key-b"), "app.pem");
        Files.copy(keyB, keyFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        var parsedB = rotating.jwt();
        var keyBPublic = publicKey(keyFile);
        Jwts.parser().verifyWith(keyBPublic).clock(() -> java.util.Date.from(clock.instant())).build()
                .parseSignedClaims(parsedB);
        assertThrows(RuntimeException.class, () -> Jwts.parser().verifyWith(keyA)
                .clock(() -> java.util.Date.from(clock.instant())).build().parseSignedClaims(parsedB));
        String fingerprintB = rotating.inspectCredentials().privateKeyFingerprint();
        assertFalse(fingerprintA.equals(fingerprintB));

        Files.writeString(previousFile, "file-secret\n");
        Files.writeString(secretFile, "new-secret\n");
        rotating.verify(body, sign("new-secret", body));
        rotating.verify(body, sign("file-secret", body));
        assertTrue(rotating.inspectCredentials().webhookSecretSources()
                .containsAll(List.of("file", "previous-file")));

        Files.delete(previousFile);
        rotating.verify(body, sign("new-secret", body));
        assertCode(ErrorCode.UNAUTHORIZED, () -> rotating.verify(body, sign("file-secret", body)));
        assertEquals(List.of("file"), rotating.inspectCredentials().webhookSecretSources());
    }

    private static void assertCode(ErrorCode expected, org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(BusinessException.class, action);
        assertEquals(expected, error.getErrorCode());
    }

    private static Path writeKey(Path dir, String name) throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Path file = dir.resolve(name);
        Files.writeString(file, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
        return file;
    }

    private static java.security.PublicKey publicKey(Path privateKeyFile) throws Exception {
        String pem = Files.readString(privateKeyFile).strip();
        byte[] der = Base64.getMimeDecoder().decode(
                pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", ""));
        var privateKey = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        if (!(privateKey instanceof RSAPrivateCrtKey rsa)) {
            throw new IllegalStateException("expected RSA CRT private key");
        }
        return KeyFactory.getInstance("RSA").generatePublic(
                new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent()));
    }

    private static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }
}
