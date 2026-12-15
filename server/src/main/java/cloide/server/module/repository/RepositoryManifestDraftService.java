package cloide.server.module.repository;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * 从已绑定 GitHub 仓库默认分支扫描受支持的模块描述文件，生成 cloide.dev/v1alpha1 清单草案。
 * 只读取仓库树与模块描述文件，不写数据库、不自动确认；无法可靠识别的路径单独列出。
 */
@Service
public class RepositoryManifestDraftService {
    public record Draft(JsonNode manifest, List<String> unresolved, boolean truncated) { }

    private static final int MAX_DEPTH = 4;
    private static final int MAX_FILES = 200;
    private static final int MAX_DESCRIPTOR_BYTES = 64 * 1024;
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of(
            ".git", ".idea", ".venv", ".gradle", ".artifacts", "node_modules", "target", "dist", "build",
            "coverage");

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final GitHubApp app;
    private final ObjectMapper json;

    public RepositoryManifestDraftService(JdbcTemplate jdbc, ProjectAccess access, GitHubApp app,
            ObjectMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.app = app;
        this.json = json;
    }

    public Draft draft(long project, long remoteId) {
        access.requireDeveloper(project);
        Bound bound = jdbc.query("""
                SELECT r.remote_id,r.owner_name,r.repo_name,r.default_branch,r.installation_id
                FROM project_github_repositories r
                JOIN project_repository_bindings b
                  ON b.project_id=r.project_id AND b.remote_id=r.remote_id AND b.active=1
                WHERE r.project_id=? AND r.remote_id=?
                """, (rs, row) -> new Bound(rs.getLong("remote_id"), rs.getString("owner_name"),
                rs.getString("repo_name"), rs.getString("default_branch"), rs.getLong("installation_id")),
                project, remoteId).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        if (bound.installationId() != app.installation()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        String owner = GitHubApp.checkedName(bound.ownerName());
        String repository = GitHubApp.checkedName(bound.repoName());
        String token = app.token(Map.of("contents", "read"), remoteId, null);
        String commit = app.resolveRef(owner, repository, "refs/heads/" + bound.defaultBranch(), token);
        String treeSha = app.treeOf(owner, repository, commit, token);
        JsonNode tree = app.call("GET", "/repos/" + owner + "/" + repository + "/git/trees/" + treeSha
                + "?recursive=1", token, null, 200, 404);
        if (tree == null || tree.isNull()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        boolean truncated = tree.path("truncated").asBoolean(false);
        JsonNode entries = tree.path("tree");
        if (!entries.isArray()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        Map<String, Entry> files = new LinkedHashMap<>();
        Set<String> treePaths = new LinkedHashSet<>();
        for (JsonNode entry : entries) {
            if (files.size() >= MAX_FILES) {
                truncated = true;
                break;
            }
            String path = entry.path("path").asText("");
            if (!path.isEmpty() && path.length() <= 1024 && !path.startsWith("/") && !path.contains("\\")
                    && !path.contains(":")) {
                treePaths.add(path);
            }
            String type = entry.path("type").asText("");
            if (type.equals("blob") && eligible(path)) {
                files.put(path, new Entry(path, entry.path("sha").asText("")));
            }
        }
        Map<String, ObjectNode> services = new LinkedHashMap<>();
        List<String> unresolved = new ArrayList<>();
        if (truncated) {
            unresolved.add("仓库树响应被截断，可能有模块未扫描");
        }
        List<Entry> ordered = new ArrayList<>(files.values());
        ordered.sort(Comparator.comparing(Entry::path));
        for (Entry entry : ordered) {
            if (entry.path().equals("pom.xml") || entry.path().endsWith("/pom.xml")) {
                inspectPom(bound, owner, repository, token, entry, services, unresolved);
            } else if (entry.path().equals("package.json") || entry.path().endsWith("/package.json")) {
                inspectPackage(bound, owner, repository, token, entry, treePaths, services, unresolved);
            }
        }
        ObjectNode manifest = json.createObjectNode();
        manifest.put("apiVersion", "cloide.dev/v1alpha1");
        manifest.put("project", slug(bound.repoName()));
        ObjectNode serviceNode = manifest.putObject("services");
        services.forEach((name, service) -> serviceNode.set(name, service));
        ObjectNode release = manifest.putObject("release");
        ArrayNode order = release.putArray("order");
        services.keySet().forEach(order::add);
        release.put("migration", "manual-review");
        release.put("retainVersions", 3);
        return new Draft(manifest, List.copyOf(unresolved), truncated);
    }

    private void inspectPom(Bound bound, String owner, String repository, String token, Entry entry,
            Map<String, ObjectNode> services, List<String> unresolved) {
        String text = descriptor(owner, repository, token, entry, unresolved);
        if (text == null) return;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
                @Override public void error(org.xml.sax.SAXParseException failure) throws org.xml.sax.SAXException {
                    throw failure;
                }
                @Override public void fatalError(org.xml.sax.SAXParseException failure) throws org.xml.sax.SAXException {
                    throw failure;
                }
            });
            Document document = builder.parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
            Element project = document.getDocumentElement();
            String packaging = childText(project, "packaging");
            String artifactId = childText(project, "artifactId");
            String version = childText(project, "version");
            NodeList allArtifacts = document.getElementsByTagNameNS("*", "artifactId");
            if (allArtifacts.getLength() == 0) {
                allArtifacts = document.getElementsByTagName("artifactId");
            }
            boolean springBoot = false;
            for (int i = 0; i < allArtifacts.getLength(); i++) {
                String value = allArtifacts.item(i).getTextContent();
                if ("spring-boot".equals(value) || (value != null && value.startsWith("spring-boot-"))) {
                    springBoot = true;
                    break;
                }
            }
            if (!packaging.isEmpty() && !packaging.equals("jar") || !springBoot) {
                unresolved.add(entry.path() + ": 未识别为 Spring Boot JAR 模块");
                return;
            }
            if (!artifactId.matches("[A-Za-z0-9._-]{1,200}")
                    || (!version.isEmpty() && !version.matches("[A-Za-z0-9._-]{1,100}"))) {
                unresolved.add(entry.path() + ": 项目坐标无法安全用于制品名");
                return;
            }
            String directory = parent(entry.path());
            String name = serviceName(bound.repoName(), directory, "api");
            if (services.containsKey(name)) {
                unresolved.add(entry.path() + ": 服务名 " + name + " 冲突，请手工指定");
                return;
            }
            ObjectNode service = json.createObjectNode();
            service.put("kind", "java-jar");
            service.put("source", directory.isEmpty() ? "." : directory);
            ArrayNode build = service.putArray("build");
            build.add("mvn");
            build.add("-B");
            build.add("package");
            ArrayNode test = service.putArray("test");
            test.add("mvn");
            test.add("-B");
            test.add("test");
            service.put("artifact", "target/" + artifactId + "-" + (version.isEmpty() ? "VERSION" : version)
                    + ".jar");
            service.put("health", "/actuator/health/readiness");
            services.put(name, service);
        } catch (Exception invalid) {
            unresolved.add(entry.path() + ": pom.xml 无法解析");
        }
    }

    private void inspectPackage(Bound bound, String owner, String repository, String token, Entry entry,
            Set<String> paths, Map<String, ObjectNode> services, List<String> unresolved) {
        String text = descriptor(owner, repository, token, entry, unresolved);
        if (text == null) return;
        try {
            JsonNode packageJson = json.readTree(text);
            if (!packageJson.isObject()) throw new IllegalArgumentException();
            JsonNode dependencies = packageJson.path("dependencies");
            JsonNode scripts = packageJson.path("scripts");
            if (!dependencies.has("react") || !scripts.path("build").isTextual()
                    || scripts.path("build").asText().isBlank()) {
                unresolved.add(entry.path() + ": 未识别为 React 静态站点模块");
                return;
            }
            String directory = parent(entry.path());
            String name = serviceName(bound.repoName(), directory, "web");
            if (services.containsKey(name)) {
                unresolved.add(entry.path() + ": 服务名 " + name + " 冲突，请手工指定");
                return;
            }
            String manager = paths.contains(directory.isEmpty() ? "pnpm-lock.yaml" : directory + "/pnpm-lock.yaml")
                    ? "pnpm" : "npm";
            ObjectNode service = json.createObjectNode();
            service.put("kind", "static-tar");
            service.put("source", directory.isEmpty() ? "." : directory);
            ArrayNode build = service.putArray("build");
            build.add(manager);
            build.add("run");
            build.add("build");
            service.put("artifact", "dist");
            service.put("health", "/index.html");
            services.put(name, service);
        } catch (Exception invalid) {
            unresolved.add(entry.path() + ": package.json 无法解析");
        }
    }

    private String descriptor(String owner, String repository, String token, Entry entry, List<String> unresolved) {
        if (!entry.sha().matches("[0-9a-f]{40}")) {
            unresolved.add(entry.path() + ": 描述文件对象标识无效");
            return null;
        }
        JsonNode blob = app.call("GET", "/repos/" + owner + "/" + repository + "/git/blobs/" + entry.sha(),
                token, null, 200, 404);
        if (blob == null || blob.isNull()) {
            unresolved.add(entry.path() + ": 描述文件不存在");
            return null;
        }
        long size = blob.path("size").asLong(-1);
        if (size < 0 || size > MAX_DESCRIPTOR_BYTES || !"base64".equals(blob.path("encoding").asText())
                || !blob.path("content").isTextual()) {
            unresolved.add(entry.path() + ": 描述文件过大或编码不受支持");
            return null;
        }
        try {
            byte[] decoded = Base64.getMimeDecoder().decode(blob.path("content").asText());
            if (decoded.length > MAX_DESCRIPTOR_BYTES) {
                unresolved.add(entry.path() + ": 描述文件过大");
                return null;
            }
            return new String(decoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            unresolved.add(entry.path() + ": 描述文件内容不是有效 Base64");
            return null;
        }
    }

    private static boolean eligible(String path) {
        if (path.isEmpty() || path.length() > 1024 || path.startsWith("/") || path.contains("\\")
                || path.contains(":")) return false;
        String[] parts = path.split("/");
        if (parts.length > MAX_DEPTH) return false;
        for (int i = 0; i < parts.length - 1; i++) {
            if (parts[i].isEmpty() || parts[i].equals(".") || parts[i].equals("..")
                    || SKIPPED_DIRECTORIES.contains(parts[i]) || parts[i].startsWith(".")) return false;
        }
        String file = parts[parts.length - 1];
        return file.equals("pom.xml") || file.equals("package.json");
    }

    private static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private static String childText(Element element, String name) {
        NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element item && name.equals(item.getLocalName() != null ? item.getLocalName() : item.getNodeName())) {
                return item.getTextContent().trim();
            }
        }
        return "";
    }

    private static String serviceName(String repositoryName, String directory, String suffix) {
        String folder = directory.isEmpty() ? repositoryName : directory.substring(directory.lastIndexOf('/') + 1);
        return slug(folder + "-" + suffix);
    }

    static String slug(String raw) {
        String result = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
        if (result.isEmpty() || !Character.isLetter(result.charAt(0))) {
            result = "app-" + result;
        }
        if (result.length() > 63) result = result.substring(0, 63).replaceAll("-+$", "");
        return result;
    }

    private record Bound(long remoteId, String ownerName, String repoName, String defaultBranch,
            long installationId) { }

    private record Entry(String path, String sha) { }
}
