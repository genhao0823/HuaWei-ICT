package org.cloide.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intellij.ide.highlighter.JavaFileType;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.psi.PsiArrayType;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiClassType;
import com.intellij.psi.PsiField;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiFileFactory;
import com.intellij.psi.PsiImportStatement;
import com.intellij.psi.PsiIntersectionType;
import com.intellij.psi.PsiJavaCodeReferenceElement;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.PsiParameter;
import com.intellij.psi.PsiType;
import com.intellij.psi.PsiTypeParameter;
import com.intellij.psi.PsiWildcardType;
import com.intellij.psi.impl.file.impl.JavaFileManager;
import com.intellij.psi.search.GlobalSearchScope;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys;
import org.jetbrains.kotlin.cli.common.messages.MessageCollector;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.cli.jvm.config.JvmContentRootsKt;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.config.JVMConfigurationKeys;

/** 每次调用只解析指定工作树。路径和行号对应返回的源码摘要。 */
public final class Symbols {
    private static final int MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SOURCE_ROOTS = 32;
    private static final int MAX_DISCOVERY_DEPTH = 5;
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of(
            ".git", ".hg", ".svn", ".gradle", ".idea", "node_modules", "target", "build", "out");
    private static final Comparator<Dependency> DEPENDENCY_ORDER = Comparator
            .comparing(Dependency::relation)
            .thenComparing(Dependency::name)
            .thenComparing(Dependency::file, Comparator.nullsFirst(Comparator.naturalOrder()));

    public record Symbol(String kind, String name, String file, int line, String sourceSha256) {}

    public record Dependency(String relation, String name, String file, Integer line,
                             String sourceSha256, boolean external) {}

    public record WorkspaceResult(String commitSha, List<String> sourceRoots,
                                  List<Symbol> symbols, List<Dependency> dependencies) {}

    private record SourceFile(String file, Integer line, String sourceSha256, boolean external) {
        static SourceFile externalSource() {
            return new SourceFile(null, null, null, true);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--workspace")) {
            workspace(args);
        } else {
            legacy(args);
        }
    }

    private static void legacy(String[] args) throws Exception {
        if (args.length < 3 || args.length > 35) {
            throw new IllegalArgumentException("用法：Symbols 工作区 完整类名[#方法名] 相对源码根目录...");
        }
        boolean single = args[0].equals("--file");
        Path root = single ? null : Path.of(args[0]).toRealPath();
        String[] query = query(args[1]);
        var settings = settings();
        for (int i = 2; !single && i < args.length; i++) {
            Path relative = Path.of(args[i]);
            Path source = root.resolve(relative).toRealPath();
            if (relative.isAbsolute() || !source.startsWith(root) || !Files.isDirectory(source)) {
                throw new IllegalArgumentException("源码目录不在工作区内");
            }
            JvmContentRootsKt.addJavaSourceRoot(settings, source.toFile());
        }
        var lifetime = Disposer.newDisposable("cloide-workspace-analysis");
        List<Symbol> matches = new ArrayList<>();
        try {
            var environment = KotlinCoreEnvironment.createForProduction(lifetime, settings, EnvironmentConfigFiles.JVM_CONFIG_FILES);
            var project = environment.getProject();
            if (single) {
                String name = args[2];
                if (args.length != 3 || !name.matches("[A-Za-z0-9_$.-]+\\.java")) {
                    throw new IllegalArgumentException("需要单个 Java 文件名");
                }
                byte[] bytes = System.in.readNBytes(MAX_FILE_BYTES + 1);
                if (bytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("文件太大");
                var file = (PsiJavaFile) PsiFileFactory.getInstance(project).createFileFromText(
                        name, JavaFileType.INSTANCE, new String(bytes, StandardCharsets.UTF_8));
                String sha = sha256(bytes);
                for (var type : file.getClasses()) match(type, query, name, file.getText(), sha, matches);
            } else {
                var type = JavaFileManager.getInstance(project).findClass(query[0], GlobalSearchScope.allScope(project));
                if (type != null && type.getContainingFile().getVirtualFile() != null) {
                    Path file = Path.of(type.getContainingFile().getVirtualFile().getPath()).toRealPath();
                    if (file.startsWith(root) && Files.size(file) <= MAX_FILE_BYTES) {
                        String path = relativePath(root, file);
                        String sha = sha256(Files.readAllBytes(file));
                        match(type, query, path, type.getContainingFile().getText(), sha, matches);
                    }
                }
            }
            System.out.println(new ObjectMapper().writeValueAsString(matches));
        } finally {
            Disposer.dispose(lifetime);
        }
    }

    private static void workspace(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException("用法：Symbols --workspace 工作区 完整类名[#方法名] [--commit SHA] [--deps] 相对源码根目录...");
        }
        Path root = Path.of(args[1]).toRealPath();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("工作区不是常规目录");
        }
        String[] query = query(args[2]);
        String commitSha = null;
        boolean deps = false;
        boolean commitSeen = false;
        List<String> explicitRoots = new ArrayList<>();
        for (int i = 3; i < args.length; i++) {
            if (args[i].equals("--commit")) {
                if (commitSeen || ++i >= args.length) throw new IllegalArgumentException("--commit 需要一个 SHA");
                commitSeen = true;
                commitSha = args[i];
                if (!commitSha.matches("[0-9a-f]{40}")) throw new IllegalArgumentException("提交 SHA 不正确");
            } else if (args[i].equals("--deps")) {
                if (deps) throw new IllegalArgumentException("--deps 不能重复");
                deps = true;
            } else {
                if (args[i].startsWith("--")) throw new IllegalArgumentException("未知工作区选项");
                explicitRoots.add(args[i]);
            }
        }
        List<Path> sources = explicitRoots.isEmpty()
                ? discoverSourceRoots(root) : explicitSourceRoots(root, explicitRoots);
        var settings = settings();
        for (Path source : sources) JvmContentRootsKt.addJavaSourceRoot(settings, source.toFile());
        var lifetime = Disposer.newDisposable("cloide-workspace-analysis");
        try {
            var environment = KotlinCoreEnvironment.createForProduction(lifetime, settings, EnvironmentConfigFiles.JVM_CONFIG_FILES);
            var project = environment.getProject();
            List<Symbol> matches = new ArrayList<>();
            List<Dependency> dependencies = new ArrayList<>();
            var type = JavaFileManager.getInstance(project).findClass(query[0], GlobalSearchScope.allScope(project));
            if (type != null) {
                SourceFile source = sourceFile(type, root);
                if (!source.external()) {
                    match(type, query, source.file(), type.getContainingFile().getText(), source.sourceSha256(), matches);
                }
                if (deps) dependencies(type, query, root, project, dependencies);
            }
            dependencies.sort(DEPENDENCY_ORDER);
            List<String> sourceRoots = sources.stream().map(source -> relativePath(root, source)).toList();
            System.out.println(new ObjectMapper().writeValueAsString(
                    new WorkspaceResult(commitSha, sourceRoots, matches, dependencies)));
        } finally {
            Disposer.dispose(lifetime);
        }
    }

    private static CompilerConfiguration settings() {
        var settings = new CompilerConfiguration();
        settings.put(CLIConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
        settings.put(JVMConfigurationKeys.JDK_HOME, new File(System.getProperty("java.home")));
        return settings;
    }

    private static String[] query(String symbol) {
        String[] query = symbol.split("#", -1);
        if (query.length > 2 || !query[0].matches("[A-Za-z_$][A-Za-z0-9_$.]{0,500}")
                || (query.length == 2 && !query[1].matches("[A-Za-z_$][A-Za-z0-9_$]{0,140}"))) {
            throw new IllegalArgumentException("类名或方法名不正确");
        }
        return query;
    }

    private static List<Path> discoverSourceRoots(Path root) throws IOException {
        Set<Path> found = new LinkedHashSet<>();
        if (isSourceRoot(root)) found.add(root);
        Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), MAX_DISCOVERY_DEPTH,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                        if (!directory.equals(root) && Files.isSymbolicLink(directory)) {
                            throw new IllegalArgumentException("源码根遍历不能经过符号链接");
                        }
                        if (!directory.equals(root) && SKIPPED_DIRECTORIES.contains(directory.getFileName().toString())) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (isSourceRoot(directory)) found.add(checkedSourceDirectory(root, directory));
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                        if (Files.isSymbolicLink(file)) {
                            throw new IllegalArgumentException("源码根遍历不能经过符号链接");
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
        return found.stream()
                .sorted(Comparator.comparing(source -> relativePath(root, source)))
                .limit(MAX_SOURCE_ROOTS)
                .toList();
    }

    private static boolean isSourceRoot(Path directory) {
        Path path = directory.toAbsolutePath().normalize();
        int count = path.getNameCount();
        return (count >= 3 && path.getName(count - 3).toString().equals("src")
                && path.getName(count - 2).toString().equals("main")
                && path.getName(count - 1).toString().equals("java"))
                || (count >= 3 && path.getName(count - 3).toString().equals("src")
                && path.getName(count - 2).toString().equals("test")
                && path.getName(count - 1).toString().equals("java"));
    }

    private static List<Path> explicitSourceRoots(Path root, List<String> arguments) throws IOException {
        if (arguments.size() > MAX_SOURCE_ROOTS) throw new IllegalArgumentException("源码根目录不能超过 32 个");
        Set<Path> sources = new LinkedHashSet<>();
        for (String argument : arguments) {
            if (argument.isEmpty()) throw new IllegalArgumentException("源码根目录不能为空");
            Path relative = Path.of(argument);
            if (relative.isAbsolute()) throw new IllegalArgumentException("源码根目录必须是工作区相对路径");
            for (Path part : relative) {
                if (part.toString().equals("..")) throw new IllegalArgumentException("源码根目录不能包含 ..");
            }
            Path candidate = root.resolve(relative).normalize();
            if (!candidate.startsWith(root)) throw new IllegalArgumentException("源码目录不在工作区内");
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("源码根目录不存在");
            }
            Path current = root;
            for (Path part : root.relativize(candidate)) {
                current = current.resolve(part);
                if (Files.isSymbolicLink(current)) throw new IllegalArgumentException("源码根目录不能经过符号链接");
            }
            sources.add(checkedSourceDirectory(root, candidate));
        }
        return sources.stream().sorted(Comparator.comparing(source -> relativePath(root, source))).toList();
    }

    private static Path checkedSourceDirectory(Path root, Path candidate) {
        try {
            Path real = candidate.toRealPath();
            if (!real.startsWith(root) || !Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("源码目录不在工作区内");
            }
            return real;
        } catch (IOException error) {
            throw new IllegalArgumentException("源码根目录不可读取", error);
        }
    }

    private static void dependencies(PsiClass target, String[] query, Path root, Project project,
                                     List<Dependency> output) {
        Map<String, Dependency> unique = new LinkedHashMap<>();
        for (PsiClassType type : target.getExtendsListTypes()) addType("extends", type, target, root, project, unique);
        for (PsiClassType type : target.getImplementsListTypes()) addType("implements", type, target, root, project, unique);
        for (PsiField field : target.getFields()) addType("field", field.getType(), target, root, project, unique);
        for (PsiMethod method : target.getMethods()) {
            if (query.length == 2 && !method.getName().equals(query[1])) continue;
            for (PsiParameter parameter : method.getParameterList().getParameters()) {
                addType("parameter", parameter.getType(), target, root, project, unique);
            }
            addType("return", method.getReturnType(), target, root, project, unique);
        }
        PsiFile file = target.getContainingFile();
        if (file instanceof PsiJavaFile javaFile && javaFile.getImportList() != null) {
            for (PsiImportStatement statement : javaFile.getImportList().getImportStatements()) {
                if (statement.isOnDemand()) continue;
                String importedName = statement.getQualifiedName();
                PsiClass imported = findClass(project, importedName);
                while (imported == null && importedName != null && importedName.indexOf('.') >= 0) {
                    importedName = importedName.substring(0, importedName.lastIndexOf('.'));
                    imported = findClass(project, importedName);
                }
                addClass("import", imported, target, root, unique);
            }
        }
        output.addAll(unique.values());
    }

    private static void addType(String relation, PsiType type, PsiClass target, Path root, Project project,
                                Map<String, Dependency> output) {
        referencedClasses(type, target, project, referenced -> addClass(relation, referenced, target, root, output));
    }

    private static void referencedClasses(PsiType type, PsiClass target, Project project, Consumer<PsiClass> consumer) {
        if (type == null) return;
        if (type instanceof PsiArrayType array) {
            referencedClasses(array.getComponentType(), target, project, consumer);
        } else if (type instanceof PsiClassType classType) {
            // JavaPsiFacade 的完整 resolve 会进入需要编译 ModuleDescriptor 的 Kotlin AsJava。
            // 这里仅分析 Java，按 Java 导入规则交给 JavaFileManager，保持环境无需 Kotlin 编译会话。
            PsiClass resolved = resolveClass(classType, target, project);
            if (resolved != null && !(resolved instanceof PsiTypeParameter)) consumer.accept(resolved);
            for (PsiType parameter : classType.getParameters()) referencedClasses(parameter, target, project, consumer);
        } else if (type instanceof PsiWildcardType wildcard) {
            referencedClasses(wildcard.getBound(), target, project, consumer);
        } else if (type instanceof PsiIntersectionType intersection) {
            for (PsiType conjunct : intersection.getConjuncts()) referencedClasses(conjunct, target, project, consumer);
        }
    }

    private static PsiClass resolveClass(PsiClassType type, PsiClass target, Project project) {
        String reference = type.getPsiContext() instanceof PsiJavaCodeReferenceElement element
                ? sourceQualifiedName(element) : type.getCanonicalText();
        if (reference == null || reference.isEmpty()) return null;
        PsiClass direct = findClass(project, reference);
        if (direct != null) return direct;
        int dot = reference.indexOf('.');
        String simple = dot < 0 ? reference : reference.substring(0, dot);
        String suffix = dot < 0 ? "" : reference.substring(dot);
        PsiClass first = resolveSimpleClass(simple, target, project);
        if (first == null || suffix.isEmpty()) return first;
        String qualified = first.getQualifiedName();
        return qualified == null ? null : findClass(project, qualified + suffix);
    }

    private static String sourceQualifiedName(PsiJavaCodeReferenceElement reference) {
        String name = reference.getReferenceName();
        if (name == null) return "";
        return reference.getQualifier() instanceof PsiJavaCodeReferenceElement qualifier
                ? sourceQualifiedName(qualifier) + "." + name : name;
    }

    private static PsiClass resolveSimpleClass(String simple, PsiClass target, Project project) {
        PsiFile containing = target.getContainingFile();
        if (containing instanceof PsiJavaFile javaFile && javaFile.getImportList() != null) {
            for (PsiImportStatement statement : javaFile.getImportList().getImportStatements()) {
                String imported = statement.getQualifiedName();
                if (!statement.isOnDemand() && imported != null
                        && imported.substring(imported.lastIndexOf('.') + 1).equals(simple)) {
                    PsiClass resolved = findClass(project, imported);
                    if (resolved != null) return resolved;
                }
            }
            String packageName = javaFile.getPackageName();
            PsiClass samePackage = findClass(project, packageName.isEmpty() ? simple : packageName + "." + simple);
            if (samePackage != null) return samePackage;
        }
        for (PsiClass enclosing = target; enclosing != null; enclosing = enclosing.getContainingClass()) {
            PsiClass inner = enclosing.findInnerClassByName(simple, false);
            if (inner != null) return inner;
        }
        PsiClass javaLang = findClass(project, "java.lang." + simple);
        if (javaLang != null) return javaLang;
        if (containing instanceof PsiJavaFile javaFile && javaFile.getImportList() != null) {
            for (PsiImportStatement statement : javaFile.getImportList().getImportStatements()) {
                if (!statement.isOnDemand()) continue;
                String imported = statement.getQualifiedName();
                PsiClass resolved = imported == null ? null : findClass(project, imported + "." + simple);
                if (resolved != null) return resolved;
            }
        }
        return null;
    }

    private static PsiClass findClass(Project project, String qualifiedName) {
        return qualifiedName == null || qualifiedName.isEmpty() ? null
                : JavaFileManager.getInstance(project).findClass(qualifiedName, GlobalSearchScope.allScope(project));
    }

    private static void addClass(String relation, PsiClass referenced, PsiClass target, Path root,
                                 Map<String, Dependency> output) {
        if (referenced == null || referenced instanceof PsiTypeParameter) return;
        String name = referenced.getQualifiedName();
        if (name == null) name = referenced.getName();
        if (name == null || name.equals(target.getQualifiedName()) || referenced.isEquivalentTo(target)) return;
        String key = relation + '\0' + name;
        if (output.containsKey(key)) return;
        SourceFile source = sourceFile(referenced, root);
        output.put(key, new Dependency(relation, name, source.file(), source.line(), source.sourceSha256(), source.external()));
    }

    private static SourceFile sourceFile(PsiClass type, Path root) {
        try {
            PsiFile containing = type.getContainingFile();
            if (containing == null || containing.getVirtualFile() == null) return SourceFile.externalSource();
            Path path = Path.of(containing.getVirtualFile().getPath()).toRealPath();
            if (!path.startsWith(root) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(path) > MAX_FILE_BYTES) return SourceFile.externalSource();
            byte[] bytes = Files.readAllBytes(path);
            if (bytes.length > MAX_FILE_BYTES) return SourceFile.externalSource();
            return new SourceFile(relativePath(root, path), line(containing.getText(), type.getTextOffset()),
                    sha256(bytes), false);
        } catch (IOException | InvalidPathException | SecurityException error) {
            return SourceFile.externalSource();
        }
    }

    private static String relativePath(Path root, Path path) {
        return root.relativize(path).toString().replace(File.separatorChar, '/');
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JDK 缺少 SHA-256", error);
        }
    }

    private static void match(PsiClass type, String[] query, String path, String content, String sha, List<Symbol> matches) {
        if (query[0].equals(type.getQualifiedName())) {
            if (query.length == 1) matches.add(new Symbol("class", type.getQualifiedName(), path, line(content, type.getTextOffset()), sha));
            for (PsiMethod method : type.getMethods()) {
                if (query.length == 1 || method.getName().equals(query[1])) {
                    matches.add(new Symbol("method", method.getName() + method.getParameterList().getText(),
                            path, line(content, method.getTextOffset()), sha));
                }
            }
        } else {
            for (var nested : type.getInnerClasses()) match(nested, query, path, content, sha, matches);
        }
    }

    private static int line(String source, int offset) {
        return 1 + (int) source.substring(0, offset).chars().filter(c -> c == '\n').count();
    }
}
