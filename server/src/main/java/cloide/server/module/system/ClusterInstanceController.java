package cloide.server.module.system;

import cloide.server.common.ApiResponse;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 平台管理员查看当前及近期中控实例的登记、心跳与归属/租约计数。 */
@RestController
@RequestMapping("/api/admin/cluster")
@RequiredArgsConstructor
public class ClusterInstanceController {
    private final ClusterInstanceRegistry registry;

    @GetMapping("/instances")
    public ApiResponse<List<ClusterInstanceRegistry.Instance>> instances() {
        return ApiResponse.success(registry.instances());
    }
}
