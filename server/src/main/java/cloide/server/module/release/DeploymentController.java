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
@RequestMapping("/api/projects/{projectId}/deployments")
public class DeploymentController {
    private final ReleaseProvenanceService provenance;

    @GetMapping
    public ApiResponse<ReleaseProvenanceService.Deployments> list(@PathVariable long projectId,
            @RequestParam String commitSha) {
        return ApiResponse.success(provenance.deployments(projectId, commitSha));
    }
}
