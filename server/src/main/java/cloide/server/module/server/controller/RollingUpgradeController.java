package cloide.server.module.server.controller;

import cloide.server.common.ApiResponse;
import cloide.server.module.server.service.RollingUpgradeService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequiredArgsConstructor
@RequestMapping("/api/admin/rolling-upgrades")
public class RollingUpgradeController {
    public record Create(@NotNull UUID requestId, @NotEmpty @Size(max = 32) List<@NotNull @Positive Long> serverIds,
            @Size(max = 64) @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._+-]{0,63}") String targetVersion) { }

    private final RollingUpgradeService upgrades;

    @PostMapping
    public ApiResponse<RollingUpgradeService.Rollout> create(@Valid @RequestBody Create body) {
        return ApiResponse.success(upgrades.create(body.requestId(), body.serverIds(), body.targetVersion()));
    }

    @GetMapping
    public ApiResponse<List<RollingUpgradeService.Rollout>> list(
            @RequestParam(required = false) @Pattern(regexp = "active|completed|cancelled") String status) {
        return ApiResponse.success(upgrades.list(status));
    }

    @GetMapping("/{rolloutId}")
    public ApiResponse<RollingUpgradeService.Rollout> get(@PathVariable UUID rolloutId) {
        return ApiResponse.success(upgrades.get(rolloutId));
    }

    @PostMapping("/{rolloutId}/advance")
    public ApiResponse<RollingUpgradeService.Rollout> advance(@PathVariable UUID rolloutId) {
        return ApiResponse.success(upgrades.advance(rolloutId));
    }

    @PostMapping("/{rolloutId}/cancel")
    public ApiResponse<RollingUpgradeService.Rollout> cancel(@PathVariable UUID rolloutId) {
        return ApiResponse.success(upgrades.cancel(rolloutId));
    }
}
