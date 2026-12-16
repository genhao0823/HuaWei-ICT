package cloide.server.common.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

/** 验证 SQL LIKE 关键字的转义顺序、空值边界和单次转换结果。 */
class SqlLikeEscaperTests {

    @Test
    void escapeShouldReturnNullAndEmptyKeywordUnchanged() {
        String empty = "";

        assertNull(SqlLikeEscaper.escape(null));
        assertSame(empty, SqlLikeEscaper.escape(empty));
    }

    @Test
    void escapeShouldTreatEveryLikeEscapeCharacterLiterally() {
        assertEquals("100!%", SqlLikeEscaper.escape("100%"));
        assertEquals("ops!_team", SqlLikeEscaper.escape("ops_team"));
        assertEquals("bang!!", SqlLikeEscaper.escape("bang!"));
        assertEquals("a!!!%!_b", SqlLikeEscaper.escape("a!%_b"));
    }

    @Test
    void escapeShouldNotOtherwiseChangeKeyword() {
        assertEquals("prod host\\name", SqlLikeEscaper.escape("prod host\\name"));
    }
}
