package org.cloide.analysis;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 不依赖 JUnit 的 Java 21 端到端断言，直接以 main 运行。 */
public final class SymbolsTest {
    private static final String ORDER = "orders.service.Order";
    private static final String ORDER_FILE = "orders/src/main/java/orders/service/Order.java";
    private static final String BASE_FILE = "shared/src/main/java/shared/api/BaseOrder.java";
    private static final String ENTITY_FILE = "shared/src/main/java/shared/api/Entity.java";
    private static final String REQUEST_FILE = "orders/src/main/java/orders/api/OrderRequest.java";
    private static final String RESULT_FILE = "orders/src/main/java/orders/api/OrderResult.java";
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static int assertions;

    private final Path root;
    private final Map<String, String> sources = new LinkedHashMap<>();

    private SymbolsTest(Path root) {
        this.root = root;
    }

    public static void main(String[] args) throws Exception {
        Path temporary = Files.createTempDirectory("cloide-symbols-test-");
        try {
            new SymbolsTest(temporary.toRealPath()).run();
        } finally {
            deleteTree(temporary);
        }
        System.out.println("SymbolsTest 通过：" + assertions
                + " 项断言；旧 --file、旧位置参数、新 --workspace/--deps/--commit 均实际执行；临时目录已清理。");
    }

    private void run() throws Exception {
        createSources();
        String legacy = """
                package legacy;
                public class LegacyOrder {
                    public LegacyOrder transition(String state) { return this; }
                }
                """;
        Object legacyJson = Json.parse(execute(legacy, "--file", "legacy.LegacyOrder#transition", "LegacyOrder.java"));
        List<Object> legacyHits = array(legacyJson, "旧 --file 输出数组");
        checkEquals(1, legacyHits.size(), "旧 --file 方法匹配数");
        assertSymbol(object(legacyHits.getFirst()), "method", "transition(String state)", "LegacyOrder.java", 3, legacy);

        String workspaceOutput = execute("", "--workspace", root.toString(), ORDER + "#submit",
                "--commit", COMMIT, "--deps");
        Map<String, Object> result = object(Json.parse(workspaceOutput));
        checkEquals(List.of("commitSha", "sourceRoots", "symbols", "dependencies"),
                List.copyOf(result.keySet()), "工作区对象字段与顺序");
        checkEquals(COMMIT, result.get("commitSha"), "提交 SHA 原样返回");
        checkEquals(List.of("orders/src/main/java", "shared/src/main/java", "shared/src/test/java"),
                result.get("sourceRoots"), "自动发现、排除风险目录并正斜杠排序源码根");
        List<Object> symbols = array(result.get("symbols"), "工作区 symbols");
        checkEquals(2, symbols.size(), "两个 submit 重载均匹配");
        Set<String> methodNames = new HashSet<>();
        for (Object value : symbols) {
            Map<String, Object> symbol = object(value);
            methodNames.add((String) symbol.get("name"));
            int line = symbol.get("name").equals("submit(OrderRequest[] requests)")
                    ? lineOf(sources.get(ORDER_FILE), "public OrderResult submit(OrderRequest[] requests)")
                    : lineOf(sources.get(ORDER_FILE), "public OrderResult submit(UUID actor)");
            assertSymbol(symbol, "method", (String) symbol.get("name"), ORDER_FILE, line, sources.get(ORDER_FILE));
        }
        checkEquals(Set.of("submit(OrderRequest[] requests)", "submit(UUID actor)"),
                methodNames, "方法签名保留旧格式");

        String repeated = execute("", "--workspace", root.toString(), ORDER + "#submit",
                "--deps", "--commit", COMMIT);
        checkEquals(workspaceOutput, repeated, "相同输入的工作区输出逐字节确定");

        Object oldPositional = Json.parse(execute("", root.toString(), ORDER + "#submit",
                "shared/src/main/java", "orders/src/main/java"));
        checkEquals(symbols, array(oldPositional, "旧位置参数输出数组"), "旧位置参数数组与工作区 symbols 兼容");

        List<Object> dependencies = array(result.get("dependencies"), "dependencies 数组");
        checkDependencies(dependencies);

        Map<String, Object> withoutDeps = object(Json.parse(execute("", "--workspace", root.toString(), ORDER)));
        checkEquals(null, withoutDeps.get("commitSha"), "无 --commit 输出 null");
        checkEquals(List.of(), withoutDeps.get("dependencies"), "无 --deps 输出空数组");
        List<Object> classSymbols = array(withoutDeps.get("symbols"), "类查询 symbols");
        Map<String, Object> classSymbol = classSymbols.stream().map(SymbolsTest::object)
                .filter(symbol -> symbol.get("kind").equals("class")).findFirst().orElseThrow();
        assertSymbol(classSymbol, "class", ORDER, ORDER_FILE,
                lineOf(sources.get(ORDER_FILE), "public class Order extends"), sources.get(ORDER_FILE));

        Map<String, Object> explicit = object(Json.parse(execute("", "--workspace", root.toString(), ORDER,
                "--commit", COMMIT, "shared/src/main/java", "orders/src/main/java")));
        checkEquals(List.of("orders/src/main/java", "shared/src/main/java"), explicit.get("sourceRoots"),
                "显式源码根也稳定排序");
        checkEquals(List.of(), explicit.get("dependencies"), "显式源码根不隐含 --deps");

        Path sourceRoot = root.resolve("shared/src/main/java");
        Map<String, Object> rootItself = object(Json.parse(execute("", "--workspace", sourceRoot.toString(),
                "shared.api.Entity")));
        checkEquals(List.of(""), rootItself.get("sourceRoots"), "root 自身可作为约定源码根");
        checkEquals("shared/api/Entity.java", object(array(rootItself.get("symbols"), "root 自身 symbols")
                .getFirst()).get("file"), "root 自身的文件路径仍相对 root");

        expectIllegalArgument(() -> execute("", "--workspace", root.toString(), ORDER,
                "--deps", "../outside"), "拒绝 .. 路径穿越");
        expectIllegalArgument(() -> execute("", "--workspace", root.toString(), ORDER,
                root.resolve("shared/src/main/java").toString()), "拒绝绝对源码根");
        expectIllegalArgument(() -> execute("", "--workspace", root.toString(), ORDER,
                "missing/src/main/java"), "拒绝不存在源码根");
        expectIllegalArgument(() -> execute("", "--workspace", root.toString(), ORDER,
                "--commit", COMMIT.toUpperCase()), "拒绝非小写十六进制 commit");
        expectIllegalArgument(() -> execute("", "--workspace", root.toString(), ORDER,
                "--commit", "g".repeat(40)), "拒绝非十六进制 commit");
        IllegalArgumentException invalidSymbol = expectIllegalArgument(
                () -> execute("", "--file", ORDER + "#bad-name", "Order.java"), "拒绝非法 symbol");
        checkEquals("类名或方法名不正确", invalidSymbol.getMessage(), "旧非法 symbol 错误兼容");
    }

    private void createSources() throws IOException {
        String entity = """
                package shared.api;
                public interface Entity {}
                """;
        String base = """
                package shared.api;
                import java.time.Instant;
                public abstract class BaseOrder {
                    protected Instant createdAt;
                }
                """;
        String request = """
                package orders.api;
                public class OrderRequest {}
                """;
        String result = """
                package orders.api;
                public class OrderResult {}
                """;
        String order = """
                package orders.service;

                import java.util.List;
                import java.util.UUID;
                import orders.api.OrderRequest;
                import orders.api.OrderResult;
                import shared.api.BaseOrder;
                import shared.api.Entity;

                public class Order extends BaseOrder implements Entity {
                    private UUID id;
                    private List<OrderRequest> history;
                    private Order self;
                    private int version;
                    public OrderResult submit(OrderRequest[] requests) { return new OrderResult(); }
                    public OrderResult submit(UUID actor) { return new OrderResult(); }
                    public UUID cancel(String reason) { return id; }
                }
                """;
        write(ENTITY_FILE, entity);
        write(BASE_FILE, base);
        write(REQUEST_FILE, request);
        write(RESULT_FILE, result);
        write(ORDER_FILE, order);
        write("shared/src/test/java/shared/api/SharedContractTest.java", """
                package shared.api;
                public class SharedContractTest {}
                """);
        write("target/src/main/java/ignored/Ignored.java", """
                package ignored;
                public class Ignored {}
                """);
        write("orders/node_modules/src/main/java/ignored/IgnoredToo.java", """
                package ignored;
                public class IgnoredToo {}
                """);
        Files.createDirectories(root.resolve("deep/a/b/c/d/src/main/java"));
    }

    private void checkDependencies(List<Object> dependencies) {
        Set<String> relations = new HashSet<>();
        Set<String> unique = new HashSet<>();
        Map<String, Object> previous = null;
        for (Object value : dependencies) {
            Map<String, Object> dependency = object(value);
            checkEquals(6, dependency.size(), "依赖对象只包含约定字段");
            relations.add((String) dependency.get("relation"));
            check(unique.add(dependency.get("relation") + "\0" + dependency.get("name")), "同关系同类型去重");
            if ((boolean) dependency.get("external")) {
                checkEquals(null, dependency.get("file"), "external 的 file 为 null");
                checkEquals(null, dependency.get("line"), "external 的 line 为 null");
                checkEquals(null, dependency.get("sourceSha256"), "external 的 sourceSha256 为 null");
            } else {
                check(((String) dependency.get("file")).matches("[^\\\\]+"), "内部路径使用正斜杠");
                check(((Number) dependency.get("line")).intValue() >= 1, "内部行号为真实正整数");
                check(((String) dependency.get("sourceSha256")).matches("[0-9a-f]{64}"), "内部源码 SHA-256");
            }
            if (previous != null) check(compareDependencies(previous, dependency) <= 0, "依赖按 relation/name/file 排序");
            previous = dependency;
        }
        checkEquals(Set.of("extends", "implements", "field", "parameter", "return", "import"), relations,
                "六种依赖关系全部产生");

        Map<String, Object> parent = dependency(dependencies, "extends", "shared.api.BaseOrder");
        assertInternal(parent, BASE_FILE, lineOf(sources.get(BASE_FILE), "public abstract class BaseOrder"));
        Map<String, Object> contract = dependency(dependencies, "implements", "shared.api.Entity");
        assertInternal(contract, ENTITY_FILE, lineOf(sources.get(ENTITY_FILE), "public interface Entity"));
        dependency(dependencies, "field", "orders.api.OrderRequest");
        dependency(dependencies, "field", "java.util.List");
        dependency(dependencies, "parameter", "orders.api.OrderRequest");
        dependency(dependencies, "parameter", "java.util.UUID");
        Map<String, Object> returned = dependency(dependencies, "return", "orders.api.OrderResult");
        assertInternal(returned, RESULT_FILE, lineOf(sources.get(RESULT_FILE), "public class OrderResult"));
        dependency(dependencies, "import", "shared.api.BaseOrder");
        dependency(dependencies, "import", "shared.api.Entity");
        dependency(dependencies, "import", "orders.api.OrderRequest");
        dependency(dependencies, "import", "orders.api.OrderResult");
        dependency(dependencies, "import", "java.util.UUID");
        Map<String, Object> jdk = dependency(dependencies, "import", "java.util.List");
        checkEquals(true, jdk.get("external"), "JDK 类型标记 external");
        checkEquals(true, dependency(dependencies, "field", "java.util.UUID").get("external"),
                "JDK 字段类型也标记 external");
        check(!hasDependency(dependencies, "parameter", "java.lang.String"), "未选 cancel 方法不贡献 parameter");
        check(!hasDependency(dependencies, "return", "java.util.UUID"), "未选 cancel 方法不贡献 return");
        check(!hasDependency(dependencies, "field", ORDER), "排除目标类自身");
        check(!hasDependency(dependencies, "field", "int"), "排除基本类型");
        check(!hasDependency(dependencies, "field", "java.time.Instant"), "父类字段不混入目标类字段");
    }

    private void assertInternal(Map<String, Object> dependency, String file, int expectedLine) {
        Path path = root.resolve(file);
        try {
            checkEquals(false, dependency.get("external"), "工作区普通文件 external=false");
            checkEquals(file, dependency.get("file"), "工作区依赖相对路径");
            checkEquals(expectedLine, ((Number) dependency.get("line")).intValue(), "工作区依赖类行号");
            checkEquals(sha256(Files.readAllBytes(path)), dependency.get("sourceSha256"), "工作区依赖源码 SHA-256");
        } catch (Exception error) {
            throw new AssertionError("读取测试 fixture 或计算 SHA-256 失败", error);
        }
    }

    private void assertSymbol(Map<String, Object> symbol, String kind, String name,
                              String file, int expectedLine, String source) {
        try {
            checkEquals(kind, symbol.get("kind"), "符号 kind");
            checkEquals(name, symbol.get("name"), "符号 name");
            checkEquals(file, symbol.get("file"), "符号 file");
            checkEquals(expectedLine, ((Number) symbol.get("line")).intValue(), "符号真实行号");
            checkEquals(sha256(source.getBytes(StandardCharsets.UTF_8)), symbol.get("sourceSha256"), "符号源码 SHA-256");
        } catch (Exception error) {
            throw new AssertionError("计算测试 fixture SHA-256 失败", error);
        }
    }

    private void write(String relative, String content) throws IOException {
        Path path = root.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
        sources.put(relative, content);
    }

    private static Map<String, Object> dependency(List<Object> dependencies, String relation, String name) {
        List<Map<String, Object>> matches = dependencies.stream().map(SymbolsTest::object)
                .filter(value -> value.get("relation").equals(relation) && value.get("name").equals(name)).toList();
        checkEquals(1, matches.size(), "依赖唯一且存在：" + relation + " " + name);
        return matches.getFirst();
    }

    private static boolean hasDependency(List<Object> dependencies, String relation, String name) {
        return dependencies.stream().map(SymbolsTest::object)
                .anyMatch(value -> value.get("relation").equals(relation) && value.get("name").equals(name));
    }

    private static int compareDependencies(Map<String, Object> left, Map<String, Object> right) {
        int relation = ((String) left.get("relation")).compareTo((String) right.get("relation"));
        if (relation != 0) return relation;
        int name = ((String) left.get("name")).compareTo((String) right.get("name"));
        if (name != 0) return name;
        String leftFile = (String) left.get("file");
        String rightFile = (String) right.get("file");
        if (leftFile == null) return rightFile == null ? 0 : -1;
        return rightFile == null ? 1 : leftFile.compareTo(rightFile);
    }

    private static IllegalArgumentException expectIllegalArgument(ThrowingRunnable action, String message)
            throws Exception {
        try {
            action.run();
            throw new AssertionError(message + "：未抛出异常");
        } catch (IllegalArgumentException expected) {
            assertions++;
            return expected;
        }
    }

    private static String execute(String stdin, String... arguments) throws Exception {
        InputStream previousIn = System.in;
        PrintStream previousOut = System.out;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        try {
            System.setIn(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
            System.setOut(capture);
            Symbols.main(arguments);
            return bytes.toString(StandardCharsets.UTF_8).trim();
        } finally {
            System.setIn(previousIn);
            System.setOut(previousOut);
            capture.close();
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static int lineOf(String source, String declaration) {
        int offset = source.indexOf(declaration);
        check(offset >= 0, "fixture 包含声明：" + declaration);
        return 1 + (int) source.substring(0, offset).chars().filter(character -> character == '\n').count();
    }

    private static String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) throw new AssertionError(message);
    }

    private static void checkEquals(Object expected, Object actual, String message) {
        assertions++;
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + "\n期望：" + expected + "\n实际：" + actual);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map)) throw new AssertionError("期望 JSON 对象，实际：" + value);
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> array(Object value, String message) {
        if (!(value instanceof List)) throw new AssertionError(message + "，实际：" + value);
        return (List<Object>) value;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /** 仅解析分析器自身产生的标准 JSON，不引入测试 JSON 库。 */
    private static final class Json {
        private final String text;
        private int offset;

        private Json(String text) {
            this.text = text;
        }

        static Object parse(String text) {
            Json parser = new Json(text);
            Object value = parser.value();
            parser.whitespace();
            if (parser.offset != text.length()) throw parser.error("JSON 末尾存在多余内容");
            return value;
        }

        private Object value() {
            whitespace();
            if (offset >= text.length()) throw error("缺少数值");
            return switch (text.charAt(offset)) {
                case '{' -> objectValue();
                case '[' -> arrayValue();
                case '"' -> stringValue();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> numberValue();
            };
        }

        private Map<String, Object> objectValue() {
            offset++;
            Map<String, Object> result = new LinkedHashMap<>();
            whitespace();
            if (take('}')) return result;
            do {
                whitespace();
                String key = stringValue();
                whitespace();
                require(':');
                result.put(key, value());
                whitespace();
            } while (take(','));
            require('}');
            return result;
        }

        private List<Object> arrayValue() {
            offset++;
            List<Object> result = new ArrayList<>();
            whitespace();
            if (take(']')) return result;
            do {
                result.add(value());
                whitespace();
            } while (take(','));
            require(']');
            return result;
        }

        private String stringValue() {
            require('"');
            StringBuilder result = new StringBuilder();
            while (offset < text.length()) {
                char character = text.charAt(offset++);
                if (character == '"') return result.toString();
                if (character != '\\') {
                    result.append(character);
                    continue;
                }
                if (offset >= text.length()) throw error("转义不完整");
                char escaped = text.charAt(offset++);
                switch (escaped) {
                    case '"', '\\', '/' -> result.append(escaped);
                    case 'b' -> result.append('\b');
                    case 'f' -> result.append('\f');
                    case 'n' -> result.append('\n');
                    case 'r' -> result.append('\r');
                    case 't' -> result.append('\t');
                    case 'u' -> {
                        if (offset + 4 > text.length()) throw error("Unicode 转义不完整");
                        result.append((char) Integer.parseInt(text.substring(offset, offset + 4), 16));
                        offset += 4;
                    }
                    default -> throw error("非法转义");
                }
            }
            throw error("字符串未闭合");
        }

        private Object numberValue() {
            int start = offset;
            while (offset < text.length() && "-+0123456789.eE".indexOf(text.charAt(offset)) >= 0) offset++;
            if (start == offset) throw error("非法 JSON 值");
            String number = text.substring(start, offset);
            if (number.matches("[0-9-]+")) return Long.parseLong(number);
            return Double.parseDouble(number);
        }

        private Object literal(String expected, Object value) {
            if (!text.startsWith(expected, offset)) throw error("非法字面量");
            offset += expected.length();
            return value;
        }

        private void whitespace() {
            while (offset < text.length() && Character.isWhitespace(text.charAt(offset))) offset++;
        }

        private boolean take(char expected) {
            if (offset < text.length() && text.charAt(offset) == expected) {
                offset++;
                return true;
            }
            return false;
        }

        private void require(char expected) {
            if (!take(expected)) throw error("期望字符 " + expected);
        }

        private AssertionError error(String message) {
            return new AssertionError(message + "，位置 " + offset + "，JSON=" + text);
        }
    }
}
