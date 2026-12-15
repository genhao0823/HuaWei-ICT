package cloide.server.module.job;

import cloide.server.common.ApiResponse;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

// Note: 作业配额见 .agents/notes/implemented/architecture/2026-12-15-job-open-quota.md
@RestController
@RequestMapping("/api/projects/{projectId}/environments/{environment}/job-quota")
@Validated
@RequiredArgsConstructor
public class JobQuotaController {
    private final ProjectRunService service;

    @GetMapping
    public ApiResponse<JobQuota> get(@PathVariable @Positive long projectId,
            @PathVariable @Pattern(regexp = "dev|test|prod") String environment) {
        return ApiResponse.success(service.quota(projectId, environment));
    }

    @PutMapping
    public ApiResponse<JobQuota> put(@PathVariable @Positive long projectId,
            @PathVariable @Pattern(regexp = "dev|test|prod") String environment,
            @Valid @RequestBody Update body, @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.success(service.setQuota(projectId, user.id(), environment, body.maxOpen()));
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Update(@Min(1) @Max(ProjectRun.MAX_QUOTA) int maxOpen) { }
}
