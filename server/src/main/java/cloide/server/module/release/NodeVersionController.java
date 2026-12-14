package cloide.server.module.release;

import cloide.server.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/environments/{environment}/node-versions")
public class NodeVersionController {
    private final ReleaseService releases;

    @GetMapping
    public ApiResponse<ReleaseService.NodeVersions> list(@PathVariable long projectId, @PathVariable String environment,
            @RequestParam String service) {
        return ApiResponse.success(releases.nodeVersions(projectId, environment, service));
    }
}
