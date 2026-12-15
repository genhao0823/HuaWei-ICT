package cloide.server.module.middleware;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;

/**
 * 备份回执里可选的监听地址。只接受 IPv4 回环或 RFC1918，拒绝域名，避免在校验时做 DNS。
 */
public final class ListenEndpoint {
    public record Endpoint(String host, int port) {}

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
        if (port < 1 || port > 65535 || host == null) {
            return false;
        }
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
