package cloide.server.module.repository;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 长期私钥仅供中控签 JWT，各操作只领取所需权限，HTTP 禁止重定向。 */
@Component
public class GitHubApp {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final Clock clock;
    private final URI origin;
    private final String appId, keyFile, webhookSecret, webhookSecretFile, previousWebhookSecretFile, owner, template;
    private final long installation;
    /** 读响应体的总时限，从收到响应头算起。 */
    private final Duration readTimeout;

    public record Credentials(boolean appConfigured, boolean privateKeyReadable, String privateKeyFingerprint,
            boolean webhookSecretReady, List<String> webhookSecretSources) {}

    // 有两个构造器时必须显式标出注入用的那个，否则 Spring 找不到默认构造器。
    @Autowired
    public GitHubApp(ObjectMapper json, Clock clock, @Value("${cloide.github.api:https://api.github.com}") URI origin,
            @Value("${cloide.github.app-id:}") String appId, @Value("${cloide.github.private-key-file:}") String keyFile,
            @Value("${cloide.github.installation-id:0}") long installation, @Value("${cloide.github.owner:}") String owner,
            @Value("${cloide.github.template:}") String template, @Value("${cloide.github.webhook-secret:}") String webhookSecret,
            @Value("${cloide.github.webhook-secret-file:}") String webhookSecretFile,
            @Value("${cloide.github.previous-webhook-secret-file:}") String previousWebhookSecretFile) {
        this(json, clock, origin, appId, keyFile, installation, owner, template, webhookSecret,
                webhookSecretFile, previousWebhookSecretFile, Duration.ofSeconds(15));
    }

    /** 兼容既有测试构造：不配置 webhook 密钥文件。 */
    GitHubApp(ObjectMapper json, Clock clock, URI origin, String appId, String keyFile, long installation,
            String owner, String template, String webhookSecret) {
        this(json, clock, origin, appId, keyFile, installation, owner, template, webhookSecret,
                "", "", Duration.ofSeconds(15));
    }

    /** 测试用：可缩短读响应体的时限。 */
    GitHubApp(ObjectMapper json, Clock clock, URI origin, String appId, String keyFile, long installation,
            String owner, String template, String webhookSecret, Duration readTimeout) {
        this(json, clock, origin, appId, keyFile, installation, owner, template, webhookSecret,
                "", "", readTimeout);
    }

    /** 测试用：允许配置 webhook 密钥文件与轮换宽限文件。 */
    GitHubApp(ObjectMapper json, Clock clock, URI origin, String appId, String keyFile, long installation,
            String owner, String template, String webhookSecret, String webhookSecretFile,
            String previousWebhookSecretFile, Duration readTimeout) {
        boolean local = "http".equals(origin.getScheme()) && "127.0.0.1".equals(origin.getHost());
        if ((!local && !"https".equals(origin.getScheme())) || origin.getHost() == null
                || origin.getUserInfo()!=null || origin.getQuery()!=null || origin.getFragment()!=null) {
            throw new IllegalArgumentException("GitHub API must be a trusted HTTPS origin or loopback test service");
        }
        this.json=json; this.clock=clock; this.origin=origin; this.appId=blank(appId); this.keyFile=blank(keyFile);
        this.installation=installation; this.owner=owner; this.template=template;
        this.webhookSecret=blank(webhookSecret); this.webhookSecretFile=blank(webhookSecretFile);
        this.previousWebhookSecretFile=blank(previousWebhookSecretFile);
        this.readTimeout=Objects.requireNonNull(readTimeout);
    }

    private static String blank(String value) { return value == null ? "" : value; }

    long installation() { return installation; }
    String owner() { return checkedName(owner); }
    String template() {
        var parts=template.split("/",-1);
        if (parts.length!=2) throw new BusinessException(ErrorCode.BAD_REQUEST);
        return checkedName(parts[0])+"/"+checkedName(parts[1]);
    }
    static String checkedName(String name) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        return name;
    }
    String token(Map<String,String> permissions, Long repoId, String repoName) {
        if (installation<=0 || appId.isBlank() || keyFile.isBlank()) throw new BusinessException(ErrorCode.GITHUB_APP_NOT_CONFIGURED);
        Map<String,Object> body = new HashMap<>();
        body.put("permissions",permissions);
        if (repoId!=null) body.put("repository_ids",List.of(repoId));
        else if (repoName!=null) body.put("repositories",List.of(repoName));
        var result = call("POST","/app/installations/"+installation+"/access_tokens",jwt(),body,201);
        String token = result.path("token").asText("");
        if (token.isBlank()) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        return token;
    }
    private record ParsedKey(PrivateKey key, String fingerprint) {}

    private ParsedKey readPrivateKey() throws IOException, GeneralSecurityException, IllegalArgumentException {
        if (keyFile.isBlank()) throw new GeneralSecurityException("missing key file");
        String pem = Files.readString(Path.of(keyFile)).strip();
        if (!pem.startsWith("-----BEGIN PRIVATE KEY-----") || !pem.contains("-----END PRIVATE KEY-----")) {
            throw new GeneralSecurityException("expected PKCS8");
        }
        byte[] der = Base64.getMimeDecoder().decode(pem.replace("-----BEGIN PRIVATE KEY-----","").replace("-----END PRIVATE KEY-----",""));
        var key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        String fingerprint = null;
        if (key instanceof RSAPrivateCrtKey rsa) {
            PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(
                    new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent()));
            fingerprint = sha(pub.getEncoded());
        }
        return new ParsedKey(key, fingerprint);
    }

    String jwt() {
        try {
            var parsed = readPrivateKey();
            Instant now = clock.instant();
            return Jwts.builder().issuer(appId).issuedAt(Date.from(now.minusSeconds(60)))
                    .expiration(Date.from(now.plusSeconds(480))).signWith(parsed.key(),Jwts.SIG.RS256).compact();
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.GITHUB_APP_NOT_CONFIGURED);
        }
    }

    /** 只读核验当前文件材料，返回非敏感指纹和来源标记，不返回私钥或 webhook 密钥。 */
    Credentials inspectCredentials() {
        boolean appConfigured = installation > 0 && !appId.isBlank() && !keyFile.isBlank();
        boolean readable = false;
        String fingerprint = null;
        if (!keyFile.isBlank()) {
            try {
                fingerprint = readPrivateKey().fingerprint();
                readable = true;
            } catch (IOException | GeneralSecurityException | IllegalArgumentException ignored) {
                // 不可读或不是 PKCS#8 RSA 私钥时保持 readable=false，由管理员从核验结果发现。
            }
        }
        var sources = webhookSecretSources();
        List<String> labels = sources.stream().map(SecretSource::source).toList();
        return new Credentials(appConfigured, readable, fingerprint, !labels.isEmpty(), labels);
    }

    private record SecretSource(String source, String secret) {}

    private List<SecretSource> webhookSecretSources() {
        List<SecretSource> sources = new ArrayList<>();
        if (!webhookSecret.isBlank()) {
            sources.add(new SecretSource("config", webhookSecret));
        }
        addSecretFile(sources, "file", webhookSecretFile);
        addSecretFile(sources, "previous-file", previousWebhookSecretFile);
        return List.copyOf(sources);
    }

    private static void addSecretFile(List<SecretSource> sources, String source, String path) {
        if (path.isBlank()) {
            return;
        }
        try {
            String secret = Files.readString(Path.of(path)).strip();
            if (!secret.isEmpty()) {
                sources.add(new SecretSource(source, secret));
            }
        } catch (IOException | RuntimeException ignored) {
            // 文件不可读时不参与验签；管理员核验的来源列表会反映实际可用的密钥。
        }
    }
    JsonNode call(String method,String path,String token,Object body,int... accepted) {
        try {
            var request=HttpRequest.newBuilder(URI.create(origin.toString().replaceAll("/$","")+path))
                    .timeout(Duration.ofSeconds(15)).header("Accept","application/vnd.github+json")
                    .header("X-GitHub-Api-Version","2022-11-28").header("Authorization","Bearer "+token)
                    .header("User-Agent","Cloide-GitHub-App").header("Content-Type","application/json")
                    .method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            var result=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try (var input=result.body()) {
                if (Arrays.stream(accepted).noneMatch(code->code==result.statusCode())) {
                    throw new BusinessException(result.statusCode() >= 500 || result.statusCode() == 429
                            ? ErrorCode.GITHUB_API_UNAVAILABLE : ErrorCode.RESOURCE_CONFLICT);
                }
                if (result.statusCode()==404) {
                    // 读完再关流：提前关闭会让服务端在写响应体时触发 stream closed。
                    readBody(input);
                    return json.nullNode();
                }
                byte[] bytes = readBody(input);
                if (bytes.length>2*1024*1024) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
                return json.readTree(bytes);
            }
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.GITHUB_API_UNAVAILABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    /**
     * 读响应体，带总时限。JDK HttpClient 的请求超时只覆盖到收到响应头，之后读流没有时限：
     * 上游发完响应头后挂起，调用线程会一直阻塞在这里。
     *
     * <p>读流放在虚拟线程里等待，超时后取消并由调用方的 try-with-resources 关闭响应流，
     * 读线程随之中断，不会留在连接上。超时按 GITHUB_API_UNAVAILABLE 上抛，调用方可以重试。</p>
     */
    private byte[] readBody(java.io.InputStream input) throws IOException, InterruptedException {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var future = executor.submit(() -> input.readNBytes(2*1024*1024+1));
            try {
                return future.get(readTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw new BusinessException(ErrorCode.GITHUB_API_UNAVAILABLE);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof IOException io) throw io;
                if (e.getCause() instanceof RuntimeException runtime) throw runtime;
                throw new IOException(e.getCause());
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * 解析仓库分支 ref 到 40 位提交 SHA。404 映射 SOURCE_REF_NOT_FOUND（分支不存在），
     * 其余失败按既有语义上抛，供调用方区分“分支没了”与“暂时联系不上 GitHub”。
     * ref 必须是 refs/heads/&lt;分支&gt;；含斜杠分支（如 release/1.2）走 matching-refs
     * 集合端点并按完整 ref 精确匹配，因为该端点按前缀返回多条。
     */
    String resolveRef(String owner,String repo,String ref,String token) {
        String branch=ref.substring("refs/heads/".length());
        JsonNode object;
        if (branch.indexOf('/')<0) {
            JsonNode node=call("GET","/repos/"+owner+"/"+repo+"/git/ref/heads/"+branch,token,null,200,404);
            // 404（分支已删）与斜杠分支路径对称映射 SOURCE_REF_NOT_FOUND，不落进下方格式校验的 RESOURCE_CONFLICT。
            if (node.isNull()) throw new BusinessException(ErrorCode.SOURCE_REF_NOT_FOUND);
            object=node.path("object");
        } else {
            JsonNode list=call("GET","/repos/"+owner+"/"+repo+"/git/matching-refs/heads/"+branch,token,null,200,404);
            object=null;
            for (JsonNode item:list) {
                if (ref.equals(item.path("ref").asText())) { object=item.path("object"); break; }
            }
            if (object==null) throw new BusinessException(ErrorCode.SOURCE_REF_NOT_FOUND);
        }
        String sha=object.path("sha").asText("");
        if (!sha.matches("[0-9a-f]{40}")) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        return sha;
    }

    /** 一次取回全部 heads 的 ref→SHA 映射；仓库无分支（404）返回空 map。供 refs 列表批量解析。 */
    java.util.Map<String,String> headRefs(String owner,String repo,String token) {
        JsonNode list=call("GET","/repos/"+owner+"/"+repo+"/git/matching-refs/heads/",token,null,200,404);
        java.util.Map<String,String> heads=new java.util.LinkedHashMap<>();
        if (list.isNull()) return heads;
        for (JsonNode item:list) {
            String ref=item.path("ref").asText(), sha=item.path("object").path("sha").asText("");
            if (ref.startsWith("refs/heads/") && sha.matches("[0-9a-f]{40}")) heads.put(ref,sha);
        }
        return heads;
    }

    /** 读取提交的树 SHA；提交对象缺失视为上游数据异常（RESOURCE_CONFLICT），不与分支缺失混淆。 */
    String treeOf(String owner,String repo,String commitSha,String token) {
        JsonNode commit=call("GET","/repos/"+owner+"/"+repo+"/git/commits/"+commitSha,token,null,200,404);
        if (commit.isNull()) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        String tree=commit.path("tree").path("sha").asText("");
        if (!tree.matches("[0-9a-f]{40}")) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        return tree;
    }

    /** 两次提交之间的路径变化。补丁正文只存在于远端响应里，不进入返回值。 */
    public record ChangedPath(String path, String previousPath, String status) {}
    public record ComparePaths(List<ChangedPath> paths, boolean truncated, boolean oversized) {}

    /**
     * 向 GitHub 比较两个提交，只留下路径和变更种类。响应超过既有 2 MiB 上限时不再解析，
     * 避免把一份巨大补丁读进发布接口。
     */
    public ComparePaths changedPaths(long remoteId, String owner, String repo, String base, String head) {
        checkedName(owner);
        checkedName(repo);
        if (!base.matches("[0-9a-f]{40}") || !head.matches("[0-9a-f]{40}")) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String token = token(Map.of("contents", "read"), remoteId, null);
        String path = "/repos/" + owner + "/" + repo + "/compare/" + base + "..." + head;
        try {
            var request = HttpRequest.newBuilder(URI.create(origin.toString().replaceAll("/$", "") + path))
                    .timeout(Duration.ofSeconds(15)).header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28").header("Authorization", "Bearer " + token)
                    .header("User-Agent", "Cloide-GitHub-App").GET().build();
            var result = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var input = result.body()) {
                int status = result.statusCode();
                if (status == 404) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
                if (status != 200) {
                    throw new BusinessException(status >= 500 || status == 429
                            ? ErrorCode.GITHUB_API_UNAVAILABLE : ErrorCode.RESOURCE_CONFLICT);
                }
                byte[] bytes = readBody(input);
                return bounded(bytes);
            }
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.GITHUB_API_UNAVAILABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    /** 超过 2 MiB 的比较响应不再解析，避免把巨大补丁读成路径名单。 */
    ComparePaths bounded(byte[] bytes) {
        if (bytes.length > 2 * 1024 * 1024) return new ComparePaths(List.of(), true, true);
        return parseCompare(bytes);
    }

    /** 从比较响应取出路径。不读取 patch 字段，调用方因此拿不到补丁正文。 */
    ComparePaths parseCompare(byte[] bytes) {
        JsonNode root;
        try {
            root = json.readTree(bytes);
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        JsonNode files = root.path("files");
        if (files.isMissingNode() || files.isNull()) return new ComparePaths(List.of(), false, false);
        if (!files.isArray()) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        var paths = new ArrayList<ChangedPath>();
        boolean truncated = files.size() > 32;
        int limit = Math.min(files.size(), 32);
        for (int i = 0; i < limit; i++) {
            JsonNode file = files.get(i);
            String name = file.path("filename").asText("");
            String status = file.path("status").asText("");
            JsonNode previousNode = file.get("previous_filename");
            String previous = previousNode == null || previousNode.isNull() ? null : previousNode.asText("");
            if (previous != null && previous.isEmpty()) previous = null;
            if (name.isEmpty() || status.isEmpty()) {
                truncated = true;
                continue;
            }
            paths.add(new ChangedPath(name, previous, status));
        }
        return new ComparePaths(List.copyOf(paths), truncated, false);
    }

    void verify(byte[] bytes,String signature) {
        List<SecretSource> sources = webhookSecretSources();
        if (sources.isEmpty() || signature==null || !signature.matches("sha256=[a-f0-9]{64}")) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        try {
            byte[] expected = HexFormat.of().parseHex(signature.substring(7));
            boolean matched = false;
            for (SecretSource source : sources) {
                Mac mac=Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(source.secret().getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
                matched |= MessageDigest.isEqual(expected, mac.doFinal(bytes));
            }
            if (!matched) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED);
            }
        } catch (GeneralSecurityException impossible) { throw new IllegalStateException(impossible); }
    }
    static String sha(byte[] bytes) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch (NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
}
