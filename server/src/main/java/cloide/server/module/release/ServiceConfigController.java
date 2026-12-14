package cloide.server.module.release;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/environments/{environment}/service-configs")
public class ServiceConfigController {
    private final ReleaseService releases;

    @GetMapping
    public ApiResponse<ReleaseService.ConfigVersions> list(@PathVariable long projectId, @PathVariable String environment,
            @RequestParam String service) {
        return ApiResponse.success(releases.listConfigs(projectId, environment, service));
    }

    @PostMapping
    public ApiResponse<ReleaseService.ConfigVersion> publish(@PathVariable long projectId, @PathVariable String environment,
            @Valid @RequestBody ReleaseService.ConfigPublish body) {
        return ApiResponse.success(releases.publishConfig(projectId, environment, body));
    }
}
