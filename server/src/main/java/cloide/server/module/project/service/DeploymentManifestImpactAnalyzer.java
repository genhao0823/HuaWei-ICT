package cloide.server.module.project.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 只比较清单中的非密钥元数据。调用方负责校验清单和读取活动发布；本类不访问数据库、
 * 不读取密钥值，也不依赖集合的散列遍历顺序。
 */
public final class DeploymentManifestImpactAnalyzer {
    private static final List<String> SERVICE_FIELDS = List.of("kind", "source", "build", "test", "artifact",
            "port", "health", "dependencies", "secretRefs", "storage", "recoveryCheck").stream().sorted().toList();
    private static final Set<String> APP_KINDS = Set.of("java-jar", "static-tar");

    public record ReleaseChanges(boolean orderChanged, List<String> previousOrder, List<String> nextOrder,
            boolean migrationChanged, String previousMigration, String nextMigration,
            boolean retainVersionsChanged, Integer previousRetainVersions, Integer nextRetainVersions) {
        public ReleaseChanges {
            previousOrder = List.copyOf(previousOrder);
            nextOrder = List.copyOf(nextOrder);
        }
    }

    public record ServiceChange(String service, String changeType, String previousKind, String nextKind,
            List<String> changedFields, List<String> addedDependencies, List<String> removedDependencies,
            List<String> addedSecretRefs, List<String> removedSecretRefs, List<String> actions) {
        public ServiceChange {
            changedFields = List.copyOf(changedFields);
            addedDependencies = List.copyOf(addedDependencies);
            removedDependencies = List.copyOf(removedDependencies);
            addedSecretRefs = List.copyOf(addedSecretRefs);
            removedSecretRefs = List.copyOf(removedSecretRefs);
            actions = List.copyOf(actions);
        }
    }

    public record DownstreamAffectedService(String service, List<String> affectedBy) {
        public DownstreamAffectedService {
            affectedBy = List.copyOf(affectedBy);
        }
    }

    public record ActiveDeployment(String environment, String service, String delivery, long serverId,
            String activeReleaseId, long activeGeneration, String impactType) { }

    /** compare 的结果尚不含数据库中的活动发布，服务层据此限定健康发布查询范围。 */
    public record Analysis(ReleaseChanges releaseChanges, List<ServiceChange> serviceChanges,
            List<DownstreamAffectedService> downstreamAffectedServices, boolean hasChanges) {
        public Analysis {
            serviceChanges = List.copyOf(serviceChanges);
            downstreamAffectedServices = List.copyOf(downstreamAffectedServices);
        }

        public Set<String> directlyChangedServices() {
            TreeSet<String> names = serviceChanges.stream().map(ServiceChange::service)
                    .collect(Collectors.toCollection(TreeSet::new));
            return java.util.Collections.unmodifiableSet(names);
        }

        public Set<String> impactedServices() {
            var names = new TreeSet<String>();
            serviceChanges.forEach(change -> names.add(change.service()));
            downstreamAffectedServices.forEach(change -> names.add(change.service()));
            return java.util.Collections.unmodifiableSet(names);
        }
    }

    public record Assessment(String breakingRisk, List<String> riskReasons, List<String> requiredChecks) {
        public Assessment {
            riskReasons = List.copyOf(riskReasons);
            requiredChecks = List.copyOf(requiredChecks);
        }
    }

    private DeploymentManifestImpactAnalyzer() { }

    public static Analysis compare(JsonNode base, JsonNode target) {
        Objects.requireNonNull(target, "target");
        var previous = services(base);
        var next = services(target);
        var names = new TreeSet<String>();
        names.addAll(previous.keySet());
        names.addAll(next.keySet());
        var serviceChanges = new ArrayList<ServiceChange>();
        for (String name : names) {
            ServiceChange change = compareService(name, previous.get(name), next.get(name));
            if (change != null) serviceChanges.add(change);
        }

        var directlyChanged = serviceChanges.stream().map(ServiceChange::service)
                .collect(Collectors.toCollection(TreeSet::new));
        var downstream = downstream(target, directlyChanged);
        List<String> previousOrder = stringList(base == null ? null : base.path("release").path("order"));
        List<String> nextOrder = stringList(target.path("release").path("order"));
        String previousMigration = text(base, "release", "migration");
        String nextMigration = text(target, "release", "migration");
        Integer previousRetain = integer(base, "release", "retainVersions");
        Integer nextRetain = integer(target, "release", "retainVersions");
        // 空基线没有可修改的旧发布策略；next* 仍完整返回，供首次导入界面展示。
        boolean orderChanged = base != null && !previousOrder.equals(nextOrder);
        boolean migrationChanged = base != null && !Objects.equals(previousMigration, nextMigration);
        boolean retainChanged = base != null && !Objects.equals(previousRetain, nextRetain);
        boolean projectChanged = base != null && !Objects.equals(base.path("project"), target.path("project"));
        var release = new ReleaseChanges(orderChanged, previousOrder, nextOrder, migrationChanged,
                previousMigration, nextMigration, retainChanged, previousRetain, nextRetain);
        boolean changed = projectChanged || !serviceChanges.isEmpty() || orderChanged || migrationChanged || retainChanged;
        return new Analysis(release, serviceChanges, downstream, changed);
    }

    public static Assessment assess(Analysis analysis, List<ActiveDeployment> activeDeployments) {
        if (!analysis.hasChanges()) return new Assessment("none", List.of(), List.of());
        List<ActiveDeployment> active = List.copyOf(activeDeployments);
        boolean directProd = active.stream().anyMatch(row -> "prod".equals(row.environment())
                && "direct".equals(row.impactType()));
        boolean downstreamProd = active.stream().anyMatch(row -> "prod".equals(row.environment())
                && "downstream".equals(row.impactType()));
        boolean removed = analysis.serviceChanges().stream().anyMatch(change -> "removed".equals(change.changeType()));
        boolean kindChanged = hasModifiedField(analysis, "kind");
        boolean middlewareStorageChanged = analysis.serviceChanges().stream().anyMatch(change ->
                "modified".equals(change.changeType()) && change.changedFields().contains("storage")
                        && (middleware(change.previousKind()) || middleware(change.nextKind())));
        boolean middlewareAdded = analysis.serviceChanges().stream().anyMatch(change ->
                "added".equals(change.changeType()) && middleware(change.nextKind()));
        boolean high = directProd || removed || kindChanged || middlewareStorageChanged;
        boolean medium = downstreamProd || middlewareAdded || analysis.releaseChanges().orderChanged()
                || analysis.releaseChanges().migrationChanged()
                || List.of("port", "health", "secretRefs", "dependencies").stream()
                        .anyMatch(field -> hasModifiedField(analysis, field));
        String risk = high ? "high" : medium ? "medium" : "low";

        var reasons = new TreeSet<String>();
        if (removed) reasons.add("service_removed");
        if (kindChanged) reasons.add("service_kind_changed");
        if (middlewareStorageChanged) reasons.add("middleware_storage_changed");
        if (hasModifiedField(analysis, "port") || hasModifiedField(analysis, "health")) {
            reasons.add("port_or_health_changed");
        }
        if (hasModifiedField(analysis, "secretRefs")) reasons.add("secret_refs_changed");
        if (analysis.releaseChanges().orderChanged()) reasons.add("release_order_changed");
        if (analysis.releaseChanges().migrationChanged()) reasons.add("migration_policy_changed");
        if (analysis.serviceChanges().stream().anyMatch(change -> !"modified".equals(change.changeType())
                || change.changedFields().contains("dependencies"))) {
            reasons.add("dependency_graph_changed");
        }
        if (middlewareAdded) reasons.add("middleware_added");
        if (directProd) reasons.add("production_direct_impact");
        if (downstreamProd) reasons.add("production_downstream_impact");

        var checks = new TreeSet<String>();
        if (hasAction(analysis, "rebuild")) checks.add("rebuild_artifacts");
        if (hasAction(analysis, "retest")) checks.add("run_project_tests");
        if (hasAction(analysis, "update_secret_bindings")) checks.add("verify_secret_bindings");
        if (downstreamProd || !analysis.downstreamAffectedServices().isEmpty()
                || analysis.releaseChanges().orderChanged()
                || analysis.serviceChanges().stream().anyMatch(change -> !change.addedDependencies().isEmpty()
                        || !change.removedDependencies().isEmpty())) {
            checks.add("verify_dependency_checks");
        }
        if (analysis.releaseChanges().migrationChanged()) checks.add("review_migration_window");
        if (hasAction(analysis, "middleware_recovery_review")) checks.add("review_middleware_recovery");
        if (removed) checks.add("review_service_removal");
        if (active.stream().anyMatch(row -> "prod".equals(row.environment()))) checks.add("review_production_impact");
        return new Assessment(risk, sorted(reasons), sorted(checks));
    }

    private static ServiceChange compareService(String name, JsonNode previous, JsonNode next) {
        if (previous == null && next == null) return null;
        String changeType = previous == null ? "added" : next == null ? "removed" : "modified";
        var fields = new TreeSet<String>();
        var addedDependencies = new TreeSet<String>();
        var removedDependencies = new TreeSet<String>();
        var addedSecrets = new TreeSet<String>();
        var removedSecrets = new TreeSet<String>();
        if (previous == null || next == null) {
            JsonNode present = previous == null ? next : previous;
            SERVICE_FIELDS.stream().filter(present::has).forEach(fields::add);
        } else {
            for (String field : SERVICE_FIELDS) {
                if (!fieldEquals(previous.get(field), next.get(field), field)) fields.add(field);
            }
        }
        if ("added".equals(changeType)) {
            addedDependencies.addAll(stringSet(next.path("dependencies")));
            addedSecrets.addAll(stringSet(next.path("secretRefs")));
        } else if ("removed".equals(changeType)) {
            removedDependencies.addAll(stringSet(previous.path("dependencies")));
            removedSecrets.addAll(stringSet(previous.path("secretRefs")));
        } else {
            difference(stringSet(next.path("dependencies")), stringSet(previous.path("dependencies")),
                    addedDependencies, removedDependencies);
            difference(stringSet(next.path("secretRefs")), stringSet(previous.path("secretRefs")),
                    addedSecrets, removedSecrets);
        }
        if (fields.isEmpty() && "modified".equals(changeType)) return null;
        String previousKind = previous == null ? null : previous.path("kind").textValue();
        String nextKind = next == null ? null : next.path("kind").textValue();
        var actions = actions(changeType, previousKind, nextKind, fields, addedDependencies, removedDependencies,
                addedSecrets, removedSecrets);
        return new ServiceChange(name, changeType, previousKind, nextKind, sorted(fields), sorted(addedDependencies),
                sorted(removedDependencies), sorted(addedSecrets), sorted(removedSecrets), sorted(actions));
    }

    private static Set<String> actions(String changeType, String previousKind, String nextKind, Set<String> fields,
            Set<String> addedDependencies, Set<String> removedDependencies, Set<String> addedSecrets,
            Set<String> removedSecrets) {
        var actions = new TreeSet<String>();
        if ("added".equals(changeType)) {
            actions.add("initial_rollout");
            actions.add("redeploy");
            if (app(nextKind)) {
                actions.add("rebuild");
                actions.add("retest");
            }
            if (middleware(nextKind)) actions.add("middleware_recovery_review");
        } else if ("removed".equals(changeType)) {
            actions.add("decommission_service");
        } else {
            actions.add("redeploy");
            boolean appInvolved = app(previousKind) || app(nextKind);
            if (appInvolved && containsAny(fields, "kind", "source", "build", "artifact")) actions.add("rebuild");
            if (appInvolved && containsAny(fields, "kind", "source", "build", "test", "artifact", "dependencies",
                    "port", "health", "secretRefs")) actions.add("retest");
            if ((middleware(previousKind) || middleware(nextKind))
                    && containsAny(fields, "kind", "storage", "recoveryCheck")) {
                actions.add("middleware_recovery_review");
            }
        }
        if (!addedDependencies.isEmpty() || !removedDependencies.isEmpty()) {
            actions.add("verify_dependency_connectivity");
        }
        if (!addedSecrets.isEmpty() || !removedSecrets.isEmpty()) actions.add("update_secret_bindings");
        return actions;
    }

    private static List<DownstreamAffectedService> downstream(JsonNode target, Set<String> directlyChanged) {
        var targetServices = services(target);
        Map<String, Set<String>> memo = new HashMap<>();
        var affected = new ArrayList<DownstreamAffectedService>();
        for (String name : targetServices.keySet()) {
            if (directlyChanged.contains(name)) continue;
            Set<String> causes = changedAncestors(name, targetServices, directlyChanged, memo);
            if (!causes.isEmpty()) affected.add(new DownstreamAffectedService(name, sorted(causes)));
        }
        affected.sort(Comparator.comparing(DownstreamAffectedService::service));
        return List.copyOf(affected);
    }

    /** 返回值只含直接变更根服务；未改但被波及的中间节点不会混进 affectedBy。 */
    private static Set<String> changedAncestors(String name, Map<String, JsonNode> services,
            Set<String> directlyChanged, Map<String, Set<String>> memo) {
        Set<String> cached = memo.get(name);
        if (cached != null) return cached;
        var causes = new TreeSet<String>();
        for (String dependency : stringSet(services.get(name).path("dependencies"))) {
            if (directlyChanged.contains(dependency)) causes.add(dependency);
            if (services.containsKey(dependency)) {
                causes.addAll(changedAncestors(dependency, services, directlyChanged, memo));
            }
        }
        Set<String> result = java.util.Collections.unmodifiableSet(causes);
        memo.put(name, result);
        return result;
    }

    private static Map<String, JsonNode> services(JsonNode manifest) {
        if (manifest == null) return Map.of();
        var result = new TreeMap<String, JsonNode>();
        manifest.path("services").fields().forEachRemaining(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }

    private static boolean fieldEquals(JsonNode previous, JsonNode next, String field) {
        if ("dependencies".equals(field) || "secretRefs".equals(field)) {
            return stringSet(previous).equals(stringSet(next));
        }
        return Objects.equals(previous, next);
    }

    private static void difference(Set<String> next, Set<String> previous, Set<String> added, Set<String> removed) {
        next.stream().filter(value -> !previous.contains(value)).forEach(added::add);
        previous.stream().filter(value -> !next.contains(value)).forEach(removed::add);
    }

    private static Set<String> stringSet(JsonNode array) {
        var values = new TreeSet<String>();
        if (array != null && array.isArray()) array.forEach(item -> values.add(item.textValue()));
        return values;
    }

    private static List<String> stringList(JsonNode array) {
        if (array == null || !array.isArray()) return List.of();
        var values = new ArrayList<String>();
        array.forEach(item -> values.add(item.textValue()));
        return List.copyOf(values);
    }

    private static String text(JsonNode node, String parent, String field) {
        if (node == null) return null;
        JsonNode value = node.path(parent).path(field);
        return value.isTextual() ? value.textValue() : null;
    }

    private static Integer integer(JsonNode node, String parent, String field) {
        if (node == null) return null;
        JsonNode value = node.path(parent).path(field);
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : null;
    }

    private static boolean hasModifiedField(Analysis analysis, String field) {
        return analysis.serviceChanges().stream().anyMatch(change -> "modified".equals(change.changeType())
                && change.changedFields().contains(field));
    }

    private static boolean hasAction(Analysis analysis, String action) {
        return analysis.serviceChanges().stream().anyMatch(change -> change.actions().contains(action));
    }

    private static boolean containsAny(Set<String> values, String... candidates) {
        return Set.of(candidates).stream().anyMatch(values::contains);
    }

    private static boolean app(String kind) {
        return APP_KINDS.contains(kind);
    }

    private static boolean middleware(String kind) {
        return kind != null && !APP_KINDS.contains(kind);
    }

    private static List<String> sorted(Set<String> values) {
        return List.copyOf(new LinkedHashSet<>(values));
    }
}
