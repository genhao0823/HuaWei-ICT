package cloide.server.module.operations;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/observation-retention")
public class ProjectObservationRetentionController {
    public record Update(@NotNull @Min(1) @Max(3650) Integer retentionDays) { }

    private final ProjectObservationRetentionService retentions;

    @GetMapping
    public ApiResponse<ProjectObservationRetentionService.Retention> get(@PathVariable long projectId) {
        return ApiResponse.success(retentions.get(projectId));
    }

    @PutMapping
    public ApiResponse<ProjectObservationRetentionService.Retention> set(@PathVariable long projectId,
            @Valid @RequestBody Update body) {
        return ApiResponse.success(retentions.set(projectId, body.retentionDays()));
    }

    @DeleteMapping
    public ApiResponse<ProjectObservationRetentionService.Retention> clear(@PathVariable long projectId) {
        return ApiResponse.success(retentions.clear(projectId));
    }
}
