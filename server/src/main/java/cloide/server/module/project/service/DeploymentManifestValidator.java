package cloide.server.module.project.service;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** 校验 cloide.dev/v1alpha1 部署清单并返回规范化 JSON 文本。 */
final class DeploymentManifestValidator {
    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9-]{0,62}");
    private static final Pattern SECRET = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final Set<String> ALL_KINDS = Set.of(
            "java-jar", "static-tar", "postgresql", "redis", "rabbitmq");
    private static final Set<String> APP_KINDS = Set.of("java-jar", "static-tar");
    private static final Set<String> SERVICE_FIELDS = Set.of("kind", "source", "build", "test", "artifact",
            "port", "health", "dependencies", "secretRefs", "storage", "recoveryCheck");
    private static final Set<String> TOP_FIELDS = Set.of("apiVersion", "project", "services", "release");
    private static final Set<String> RELEASE_FIELDS = Set.of("order", "migration", "retainVersions");
    private static final int MAX_BYTES = 256 * 1024;

    private DeploymentManifestValidator() {}

    static String validate(ObjectMapper json, JsonNode manifest) {
        if (manifest == null || !manifest.isObject()) throw invalid();
        String canonical;
        try {
            canonical = json.writeValueAsString(manifest);
        } catch (JsonProcessingException e) {
            throw invalid();
        }
        if (canonical.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw invalid();
        exactFields(manifest, TOP_FIELDS, TOP_FIELDS);
        if (!manifest.hasNonNull("apiVersion") || !manifest.get("apiVersion").isTextual()
                || !"cloide.dev/v1alpha1".equals(manifest.get("apiVersion").textValue())) throw invalid();
        slugField(manifest, "project");
        JsonNode services = manifest.get("services");
        if (services == null || !services.isObject() || services.isEmpty() || services.size() > 128) throw invalid();
        Set<String> names = new LinkedHashSet<>();
        var fields = services.fieldNames();
        while (fields.hasNext()) {
            String name = fields.next();
            if (!SLUG.matcher(name).matches()) throw invalid();
            validateService(services.get(name));
            names.add(name);
        }
        validateRelease(manifest.get("release"), services, names);
        return canonical;
    }

    private static void validateService(JsonNode service) {
        if (service == null || !service.isObject()) throw invalid();
        exactFields(service, SERVICE_FIELDS, Set.of("kind"));
        String kind = requiredText(service, "kind", 64);
        if (!ALL_KINDS.contains(kind)) throw invalid();
        boolean app = APP_KINDS.contains(kind);
        if (app) {
            requiredPath(service, "source");
            if (!service.has("build")) throw invalid();
            stringArray(service, "build", 1, 64, false, false);
            if (service.has("test")) stringArray(service, "test", 1, 64, false, false);
            requiredPath(service, "artifact");
            String health = requiredText(service, "health", 512);
            if (!health.startsWith("/")) throw invalid();
        } else {
            if (!service.hasNonNull("storage") || !service.get("storage").isTextual()
                    || service.get("storage").textValue().isBlank()
                    || service.get("storage").textValue().length() > 512) throw invalid();
            slugField(service, "recoveryCheck");
        }
        if (service.has("source")) requiredPath(service, "source");
        if (service.has("artifact")) requiredPath(service, "artifact");
        if (service.has("build")) stringArray(service, "build", 1, 64, false, false);
        if (service.has("test")) stringArray(service, "test", 1, 64, false, false);
        if (service.has("port")) {
            JsonNode port = service.get("port");
            if (!port.isIntegralNumber() || !port.canConvertToInt() || port.intValue() < 1
                    || port.intValue() > 65535) throw invalid();
        }
        if (service.has("dependencies")) stringArray(service, "dependencies", 0, 128, true, false);
        if (service.has("secretRefs")) stringArray(service, "secretRefs", 0, 128, false, true);
        if (service.has("recoveryCheck")) slugField(service, "recoveryCheck");
        if (service.has("storage")) {
            JsonNode storage = service.get("storage");
            if (!storage.isTextual() || storage.textValue().length() > 512) throw invalid();
        }
    }

    private static void validateRelease(JsonNode release, JsonNode services, Set<String> names) {
        if (release == null || !release.isObject()) throw invalid();
        exactFields(release, RELEASE_FIELDS, RELEASE_FIELDS);
        JsonNode order = release.get("order");
        if (order == null || !order.isArray() || order.isEmpty()) throw invalid();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : order) {
            if (!item.isTextual() || !SLUG.matcher(item.textValue()).matches() || !seen.add(item.textValue())) {
                throw invalid();
            }
        }
        if (!seen.equals(names)) throw invalid();
        Set<String> ready = new HashSet<>();
        for (JsonNode item : order) {
            String name = item.textValue();
            JsonNode dependencies = services.get(name).path("dependencies");
            if (!dependencies.isMissingNode()) {
                for (JsonNode dep : dependencies) {
                    if (!names.contains(dep.textValue()) || !ready.contains(dep.textValue())) throw invalid();
                }
            }
            ready.add(name);
        }
        String migration = requiredText(release, "migration", 32);
        if (!"expand-contract".equals(migration) && !"manual-review".equals(migration)) throw invalid();
        JsonNode retain = release.get("retainVersions");
        if (retain == null || !retain.isIntegralNumber() || !retain.canConvertToInt()
                || retain.intValue() < 2 || retain.intValue() > 100) throw invalid();
    }

    private static void exactFields(JsonNode node, Set<String> allowed, Set<String> required) {
        var names = node.fieldNames();
        Set<String> seen = new HashSet<>();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) throw invalid();
            seen.add(name);
        }
        if (!seen.containsAll(required)) throw invalid();
    }

    private static String requiredText(JsonNode node, String field, int max) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()
                || value.textValue().length() > max) throw invalid();
        return value.textValue();
    }

    private static void slugField(JsonNode node, String field) {
        if (!SLUG.matcher(requiredText(node, field, 63)).matches()) throw invalid();
    }

    private static void requiredPath(JsonNode node, String field) {
        String value = requiredText(node, field, 512);
        safePath(value);
    }

    private static void safePath(String value) {
        if (value.startsWith("/") || value.indexOf('\\') >= 0 || value.indexOf(':') >= 0 || value.indexOf('\0') >= 0) {
            throw invalid();
        }
        if (".".equals(value)) return;
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) throw invalid();
        }
    }

    private static void stringArray(JsonNode node, String field, int min, int max, boolean slugItems,
            boolean secretRefs) {
        JsonNode value = node.get(field);
        if (value == null || !value.isArray() || value.size() < min || value.size() > max) throw invalid();
        Set<String> seen = new HashSet<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.textValue().isBlank() || item.textValue().length() > 255) throw invalid();
            if (slugItems && !SLUG.matcher(item.textValue()).matches()) throw invalid();
            if (secretRefs && !SECRET.matcher(item.textValue()).matches()) throw invalid();
            if (!seen.add(item.textValue())) throw invalid();
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
    }
}
