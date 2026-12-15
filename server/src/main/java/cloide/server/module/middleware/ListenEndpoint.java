package cloide.server.module.middleware;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 备份回执里可选的监听地址。接受 IPv4 回环或 RFC1918，也接受 DNS 主机名；这里只做语法校验，不在中控解析 DNS。
 * 节点拨测时会解析主机名，并要求所有解析结果都是回环或内网地址。
 */
public final class ListenEndpoint {
    public record Endpoint(String host, int port) {}

    private static final Pattern HOSTNAME = Pattern.compile(
            "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*");

    private ListenEndpoint() {}

    /** 两项都缺时为空。只出现一项，或地址不在允许范围内，记为冲突。 */
    public static Optional<Endpoint> read(JsonNode evidence) {
        if (evidence == null || !evidence.isObject()) {
            return Optional.empty();
        }
        boolean hasHost = evidence.has("listenHost") && !evidence.get("listenHost").isNull();
        boolean hasPort = evidence.has("listenPort") && !evidence.get("listenPort").isNull();
        if (!hasHost && !hasPort) {
            return Optional.empty();
        }
        if (!hasHost || !hasPort || !evidence.get("listenHost").isTextual() || !evidence.get("listenPort").canConvertToInt()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        String host = evidence.get("listenHost").textValue();
        int port = evidence.get("listenPort").intValue();
        if (!allowed(host, port)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        return Optional.of(new Endpoint(host, port));
    }

    public static boolean allowed(String host, int port) {
        if (port < 1 || port > 65535 || host == null || host.isEmpty() || host.length() > 253) {
            return false;
        }
        if (host.chars().allMatch(c -> (c >= '0' && c <= '9') || c == '.')) {
            return allowedIPv4(host);
        }
        if (!HOSTNAME.matcher(host).matches()) {
            return false;
        }
        return host.chars().anyMatch(c -> (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'));
    }

    private static boolean allowedIPv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        int[] octet = new int[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("[0-9]{1,3}") || (parts[i].length() > 1 && parts[i].startsWith("0"))) {
                return false;
            }
            octet[i] = Integer.parseInt(parts[i]);
            if (octet[i] > 255) {
                return false;
            }
        }
        boolean loopback = octet[0] == 127;
        boolean rfc1918 = octet[0] == 10
                || (octet[0] == 172 && octet[1] >= 16 && octet[1] <= 31)
                || (octet[0] == 192 && octet[1] == 168);
        return loopback || rfc1918;
    }
}
