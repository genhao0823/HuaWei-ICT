package cloide.server.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class KeysetCursorTests {
    private static final String ID = "0f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a";

    @Test
    void roundTripsMicrosecondsAndWholeMinutes() {
        for (var at : new LocalDateTime[] {LocalDateTime.of(2026, 12, 3, 10, 0, 0, 123_456_000),
                LocalDateTime.of(2026, 12, 3, 10, 0)}) {
            var cursor = new KeysetCursor(at, ID);
            assertEquals(cursor, KeysetCursor.decode(cursor.encode()));
        }
    }

    @Test
    void emptyCursorMeansFirstPage() {
        assertNull(KeysetCursor.decode(null));
        assertNull(KeysetCursor.decode(""));
    }

    @Test
    void malformedCursorsAreRejectedAsInvalidParameter() {
        for (String bad : new String[] {"not base64!", enc("v2|2026-12-03T10:00|" + ID), enc("v1|yesterday|" + ID),
                enc("v1|2026-12-03T10:00|1 OR 1=1"), enc("v1|2026-12-03T10:00"), "A".repeat(KeysetCursor.MAX_LENGTH + 1)}) {
            var error = assertThrows(BusinessException.class, () -> KeysetCursor.decode(bad));
            assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, error.getErrorCode());
        }
    }

    private static String enc(String raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }
}
