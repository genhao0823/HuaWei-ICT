package cloide.server.module.system;

import cloide.server.common.ApiResponse;
import cloide.server.module.workspace.service.WorkspaceService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 平台管理员查看中控实例并清理失效实例遗留的连接归属与派发租约。 */
@RestController
@RequestMapping("/api/admin/cluster")
@RequiredArgsConstructor
public class ClusterInstanceController {
    public record EvictRequest(@NotNull UUID requestId) { }

    private final ClusterInstanceRegistry registry;
    private final WorkspaceService workspaces;

    @GetMapping("/instances")
    public ApiResponse<List<ClusterInstanceRegistry.Instance>> instances() {
        return ApiResponse.success(registry.instances());
    }

    @PostMapping("/instances/{instanceId}/evict")
    public ApiResponse<ClusterInstanceRegistry.Eviction> evict(@PathVariable String instanceId,
            @Valid @RequestBody EvictRequest body) {
        return ApiResponse.success(registry.evict(instanceId, body.requestId()));
    }

    @GetMapping("/evictions")
    public ApiResponse<List<ClusterInstanceRegistry.Eviction>> evictions() {
        return ApiResponse.success(registry.evictions());
    }

    @GetMapping("/workspace-routes")
    public ApiResponse<List<WorkspaceService.Route>> workspaceRoutes() {
        return ApiResponse.success(workspaces.listRoutes());
    }
}
