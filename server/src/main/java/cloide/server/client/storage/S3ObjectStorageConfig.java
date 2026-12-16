package cloide.server.client.storage;

import java.net.URI;
import java.util.Locale;

/**
 * S3 兼容对象存储连接配置（支持华为云 OBS、MinIO、AWS S3 等）。
 *
 * <p>采用 fail-closed 启动校验：默认强制 HTTPS，禁止在 {@code toString()} 中输出密钥。</p>
 */
public record S3ObjectStorageConfig(
        String endpoint,
        String region,
        String bucket,
        String prefix,
        String accessKey,
        String secretKey,
        boolean pathStyle,
        boolean allowInsecureHttp,
        int connectTimeoutSeconds,
        int requestTimeoutSeconds
) {
    private static final String BUCKET_PATTERN = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$";
    private static final String REGION_PATTERN = "^[a-z0-9-]+$";
    private static final String DEFAULT_CONFIG_PREFIX = "cloide.artifacts.s3";

    public S3ObjectStorageConfig {
        Validated validated = validate(DEFAULT_CONFIG_PREFIX, endpoint, region, bucket, prefix, accessKey, secretKey,
                pathStyle, allowInsecureHttp, connectTimeoutSeconds, requestTimeoutSeconds);
        endpoint = validated.endpoint();
        region = validated.region();
        bucket = validated.bucket();
        prefix = validated.prefix();
        accessKey = validated.accessKey();
        secretKey = validated.secretKey();
    }

    /**
     * 用指定配置前缀创建连接配置，供同一进程内另一类对象存储复用同一安全校验。
     * 既有的 10 参构造器仍固定使用 {@code cloide.artifacts.s3}，原有错误消息与测试保持兼容。
     */
    public static S3ObjectStorageConfig forPrefix(String configPrefix,
            String endpoint, String region, String bucket, String prefix, String accessKey, String secretKey,
            boolean pathStyle, boolean allowInsecureHttp, int connectTimeoutSeconds, int requestTimeoutSeconds) {
        String checkedPrefix = configPrefix == null || configPrefix.isBlank()
                ? DEFAULT_CONFIG_PREFIX : configPrefix.trim().replaceAll("/+$", "");
        // record 的紧凑构造器仍执行一次默认前缀校验；这里先按调用方前缀规范化并校验，
        // 因而所有非法输入都会在进入默认构造器前得到准确的配置键。
        Validated validated = validate(checkedPrefix, endpoint, region, bucket, prefix, accessKey, secretKey,
                pathStyle, allowInsecureHttp, connectTimeoutSeconds, requestTimeoutSeconds);
        return new S3ObjectStorageConfig(validated.endpoint(), validated.region(), validated.bucket(),
                validated.prefix(), validated.accessKey(), validated.secretKey(), pathStyle, allowInsecureHttp,
                connectTimeoutSeconds, requestTimeoutSeconds);
    }

    private static Validated validate(String configPrefix,
            String endpoint, String region, String bucket, String prefix, String accessKey, String secretKey,
            boolean pathStyle, boolean allowInsecureHttp, int connectTimeoutSeconds, int requestTimeoutSeconds) {
        String storageName = DEFAULT_CONFIG_PREFIX.equals(configPrefix)
                ? "artifact storage" : configPrefix.replaceFirst("\\.s3$", "") + " storage";
        String normalizedEndpoint = requireNonBlank(endpoint, configPrefix + ".endpoint", storageName)
                .replaceAll("/+$", "");
        URI parsed = parseEndpoint(normalizedEndpoint, allowInsecureHttp, configPrefix);
        normalizedEndpoint = parsed.toString().replaceAll("/+$", "");

        String normalizedRegion = requireNonBlank(region, configPrefix + ".region", storageName)
                .toLowerCase(Locale.ROOT);
        if (!normalizedRegion.matches(REGION_PATTERN)) {
            throw new IllegalArgumentException(configPrefix + ".region format is invalid");
        }

        String normalizedBucket = requireNonBlank(bucket, configPrefix + ".bucket", storageName)
                .toLowerCase(Locale.ROOT);
        if (!normalizedBucket.matches(BUCKET_PATTERN) || normalizedBucket.contains("..")) {
            throw new IllegalArgumentException(configPrefix + ".bucket format is invalid");
        }

        String normalizedPrefix = normalizePrefix(prefix, configPrefix);
        String checkedAccessKey = requireNonBlank(accessKey, configPrefix + ".access-key", storageName);
        String checkedSecretKey = requireNonBlank(secretKey, configPrefix + ".secret-key", storageName);
        if (connectTimeoutSeconds <= 0 || connectTimeoutSeconds > 120) {
            throw new IllegalArgumentException(configPrefix + ".connect-timeout-seconds must be in 1..120");
        }
        if (requestTimeoutSeconds <= 0 || requestTimeoutSeconds > 600) {
            throw new IllegalArgumentException(configPrefix + ".request-timeout-seconds must be in 1..600");
        }
        return new Validated(normalizedEndpoint, normalizedRegion, normalizedBucket, normalizedPrefix,
                checkedAccessKey, checkedSecretKey);
    }

    private static String requireNonBlank(String value, String name, String storageName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank when " + storageName + " is s3");
        }
        return value.trim();
    }

    private static URI parseEndpoint(String raw, boolean allowInsecureHttp, String configPrefix) {
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(configPrefix + ".endpoint must be a valid URI", ex);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new IllegalArgumentException(configPrefix + ".endpoint must use https");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(configPrefix + ".endpoint must contain a host");
        }
        // 明文 HTTP 只允许本机回环联调（如本机 MinIO）；受控内网也必须走 HTTPS，避免 AK 签名与制品在网络上明文传输。
        if ("http".equals(scheme) && !(allowInsecureHttp && isLoopback(uri.getHost()))) {
            throw new IllegalArgumentException(
                    configPrefix + ".endpoint must use https; plain http is allowed only for loopback hosts "
                            + "with allow-insecure-http=true");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(configPrefix + ".endpoint must not include userInfo, query or fragment");
        }
        return uri;
    }

    /**
     * 只按字面判断回环地址，不做 DNS 解析（解析结果可被篡改，也会让启动校验依赖网络）：
     * {@code localhost}、IPv4 {@code 127.0.0.0/8} 与 IPv6 {@code ::1}。
     */
    static boolean isLoopback(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(h) || "[::1]".equals(h) || "::1".equals(h)
                || "[0:0:0:0:0:0:0:1]".equals(h)) {
            return true;
        }
        String[] octets = h.split("\\.", -1);
        if (octets.length != 4 || !"127".equals(octets[0])) {
            return false;
        }
        for (String octet : octets) {
            if (!octet.matches("\\d{1,3}") || Integer.parseInt(octet) > 255) {
                return false;
            }
        }
        return true;
    }

    private static String normalizePrefix(String raw, String configPrefix) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim().replaceAll("^/+|/+$", "");
        if (trimmed.isEmpty()) {
            return "";
        }
        for (String segment : trimmed.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException(configPrefix + ".prefix contains illegal path segment");
            }
        }
        return trimmed;
    }

    private record Validated(String endpoint, String region, String bucket, String prefix,
            String accessKey, String secretKey) { }

    @Override
    public String toString() {
        return "S3ObjectStorageConfig[endpoint=" + endpoint
                + ", region=" + region
                + ", bucket=" + bucket
                + ", prefix=" + prefix
                + ", pathStyle=" + pathStyle
                + ", allowInsecureHttp=" + allowInsecureHttp
                + ", connectTimeoutSeconds=" + connectTimeoutSeconds
                + ", requestTimeoutSeconds=" + requestTimeoutSeconds + "]";
    }
}
