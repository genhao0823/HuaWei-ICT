package cloide.server.module.release;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/environments/{environment}/release-hold")
public class ReleaseHoldController {
    private final ReleaseService releases;

    @GetMapping
    public ApiResponse<ReleaseService.ReleaseHold> read(@PathVariable long projectId, @PathVariable String environment,
            @RequestParam String service) {
        return ApiResponse.success(releases.hold(projectId, environment, service));
    }

    @PutMapping
    public ApiResponse<ReleaseService.ReleaseHold> update(@PathVariable long projectId, @PathVariable String environment,
            @Valid @RequestBody Pause body) {
        return ApiResponse.success(releases.setPaused(projectId, environment, body.service(), body.paused()));
    }

    /** paused 用包装类型：缺省不能当成 false，否则漏字段会把暂停解开。 */
    public record Pause(@NotNull @Pattern(regexp = "[a-z][a-z0-9-]{0,62}") String service, @NotNull Boolean paused) { }
}
