package cloide.server.common;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * 按“时间 + 主键”排序的键集分页游标：不透明的 base64url 文本，内容为 {@code v1|时间|主键}。
 * 与偏移量分页不同，翻页期间插入新行不会让后续页重复或漏行。解析失败统一按 40002 拒绝，
 * 不回显游标内容。
 */
public record KeysetCursor(LocalDateTime at, String id) {
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    /** 游标文本上限；超长在 decode 中按 INVALID_REQUEST_PARAMETER 拒绝（控制器不另加校验注解）。 */
    public static final int MAX_LENGTH = 128;

    public String encode() {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("v1|" + at + "|" + id).getBytes(StandardCharsets.UTF_8));
    }

    /** 空游标表示第一页，返回 null。 */
    public static KeysetCursor decode(String cursor) {
        if (cursor == null || cursor.isEmpty()) {
            return null;
        }
        try {
            if (cursor.length() > MAX_LENGTH) {
                throw new IllegalArgumentException("cursor too long");
            }
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length != 3 || !"v1".equals(parts[0]) || !UUID_TEXT.matcher(parts[2]).matches()) {
                throw new IllegalArgumentException("malformed cursor");
            }
            return new KeysetCursor(LocalDateTime.parse(parts[1]), parts[2]);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }
}
