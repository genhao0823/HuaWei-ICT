package cloide.server.module.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ListenEndpointTests {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void acceptsPrivateAddressesAndHostnamesButRejectsMalformedOrPublicTargets() {
        assertTrue(ListenEndpoint.allowed("127.0.0.1", 5432));
        assertTrue(ListenEndpoint.allowed("10.8.0.4", 5432));
        assertTrue(ListenEndpoint.allowed("172.31.255.1", 6379));
        assertTrue(ListenEndpoint.allowed("192.168.1.20", 5672));
        assertTrue(ListenEndpoint.allowed("db.internal", 5432));
        assertTrue(ListenEndpoint.allowed("orders-pg", 5432));
        assertTrue(ListenEndpoint.allowed("Orders-DB.example.internal", 5432));
        assertTrue(ListenEndpoint.allowed("a".repeat(63) + ".internal", 5432));
        assertFalse(ListenEndpoint.allowed("8.8.8.8", 5432));
        assertFalse(ListenEndpoint.allowed("172.15.0.1", 5432));
        assertFalse(ListenEndpoint.allowed("172.32.0.1", 5432));
        assertFalse(ListenEndpoint.allowed("999.1.1.1", 5432));
        assertFalse(ListenEndpoint.allowed("010.0.0.1", 5432));
        assertFalse(ListenEndpoint.allowed("db_internal", 5432));
        assertFalse(ListenEndpoint.allowed("-db.internal", 5432));
        assertFalse(ListenEndpoint.allowed("db-.internal", 5432));
        assertFalse(ListenEndpoint.allowed("a..internal", 5432));
        assertFalse(ListenEndpoint.allowed("a".repeat(64) + ".internal", 5432));
        assertFalse(ListenEndpoint.allowed("a".repeat(250) + ".internal", 5432));
        assertFalse(ListenEndpoint.allowed("db.internal", 0));
        assertFalse(ListenEndpoint.allowed(null, 5432));
    }

    @Test
    void readsHostnameEvidenceAndRejectsPartialOrInvalidPairs() throws Exception {
        var endpoint = ListenEndpoint.read(json.readTree(
                "{\"listenHost\":\"orders-db.internal\",\"listenPort\":5432}")).orElseThrow();
        assertEquals("orders-db.internal", endpoint.host());
        assertEquals(5432, endpoint.port());
        assertTrue(ListenEndpoint.read(json.readTree("{\"sha256\":\"" + "ab".repeat(32) + "\"}")).isEmpty());
        assertThrows(BusinessException.class, () -> ListenEndpoint.read(json.readTree(
                "{\"listenHost\":\"orders-db.internal\"}")));
        assertThrows(BusinessException.class, () -> ListenEndpoint.read(json.readTree(
                "{\"listenHost\":\"8.8.8.8\",\"listenPort\":5432}")));
        assertThrows(BusinessException.class, () -> ListenEndpoint.read(json.readTree(
                "{\"listenHost\":\"bad_name.internal\",\"listenPort\":5432}")));
    }

    @Test
    void backupEvidenceAcceptsHostnameSyntaxWhileRejectingPublicAddresses() throws Exception {
        var digest = "ab".repeat(32);
        MiddlewareEvidence.requireValid("backup", "postgres", "logical", json.readTree(
                "{\"sha256\":\"" + digest + "\",\"bytes\":4,\"listenHost\":\"orders-db.internal\",\"listenPort\":5432}"));
        assertThrows(BusinessException.class, () -> MiddlewareEvidence.requireValid("backup", "postgres", "logical",
                json.readTree("{\"sha256\":\"" + digest + "\",\"bytes\":4,\"listenHost\":\"8.8.8.8\",\"listenPort\":5432}")));
    }
}
