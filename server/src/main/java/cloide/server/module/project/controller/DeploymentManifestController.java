package cloide.server.module.project.controller;

import cloide.server.common.ApiResponse;
import cloide.server.module.project.service.DeploymentManifestService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/deployment-manifest")
public class DeploymentManifestController {
    public record Confirm(@NotNull UUID requestId, @Min(0) Integer expectedVersion, @NotNull JsonNode manifest) { }

    private final DeploymentManifestService manifests;

    @GetMapping
    public ApiResponse<DeploymentManifestService.ManifestVersion> latest(@PathVariable long projectId) {
        return ApiResponse.success(manifests.latest(projectId));
    }

    @PutMapping
    public ApiResponse<DeploymentManifestService.ManifestVersion> confirm(@PathVariable long projectId,
            @Valid @RequestBody Confirm body) {
        return ApiResponse.success(manifests.confirm(projectId, body.requestId(), body.expectedVersion(),
                body.manifest()));
    }
}
