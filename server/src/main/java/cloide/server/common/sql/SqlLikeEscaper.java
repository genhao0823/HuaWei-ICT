package cloide.server.common.sql;

/**
 * 将用户输入转义为使用 {@code !} 作为转义符的 SQL {@code LIKE} 关键字片段。
 *
 * <p>本工具只转义关键字中的 {@code !}、{@code %} 和 {@code _}，不添加首尾
 * 通配符；SQL 仍由 Mapper 使用参数占位符和 {@code CONCAT} 组装完整模式。
 * 同一个原始关键字在进入 Mapper 前只能转义一次，重复调用会再次转义已有的
 * {@code !}，从而改变字面匹配语义。</p>
 */
public final class SqlLikeEscaper {

    private SqlLikeEscaper() {
    }

    /**
     * 按 {@code ! -> !!}、{@code % -> !%}、{@code _ -> !_} 的规则转义关键字。
     *
     * <p>必须先转义 {@code !}，再处理其余字符，避免同一次转换把新引入的转义符
     * 再转义一遍。SQL 语句必须配套声明 {@code ESCAPE '!'}。</p>
     *
     * @param keyword 用户输入的原始关键字
     * @return 供 {@code LIKE ... ESCAPE '!'} 使用的关键字；null 和空字符串原样返回
     */
    public static String escape(String keyword) {
        if (keyword == null || keyword.isEmpty()) {
            return keyword;
        }
        return keyword.replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }
}
