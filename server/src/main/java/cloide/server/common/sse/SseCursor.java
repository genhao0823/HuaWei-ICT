package cloide.server.common.sse;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;

/** 严格解析浏览器自动回送的游标，避免把不完整状态带入续读。 */
public final class SseCursor {
    private SseCursor() { }

    public record RunCursor(long eventSeq, int logSeq) { }

    public static RunCursor run(String lastEventId, long afterEventSeq, int afterLogSeq) {
        if (lastEventId == null) {
            return new RunCursor(afterEventSeq, afterLogSeq);
        }
        java.util.regex.Matcher match = java.util.regex.Pattern.compile("e:([0-9]+),l:([0-9]+)")
                .matcher(lastEventId);
        if (!match.matches()) {
            throw invalid();
        }
        try {
            long eventSeq = Long.parseLong(match.group(1));
            int logSeq = Integer.parseInt(match.group(2));
            return new RunCursor(Math.max(afterEventSeq, eventSeq), Math.max(afterLogSeq, logSeq));
        } catch (NumberFormatException invalidNumber) {
            throw invalid();
        }
    }

    public static int integer(String lastEventId, int after) {
        if (lastEventId == null) {
            return after;
        }
        if (!lastEventId.matches("[0-9]+")) {
            throw invalid();
        }
        try {
            return Math.max(after, Integer.parseInt(lastEventId));
        } catch (NumberFormatException invalidNumber) {
            throw invalid();
        }
    }

    public static long longInteger(String lastEventId, long after) {
        if (lastEventId == null) {
            return after;
        }
        if (!lastEventId.matches("[0-9]+")) {
            throw invalid();
        }
        try {
            return Math.max(after, Long.parseLong(lastEventId));
        } catch (NumberFormatException invalidNumber) {
            throw invalid();
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
    }
}
