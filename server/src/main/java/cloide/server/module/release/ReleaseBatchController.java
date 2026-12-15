package cloide.server.module.release;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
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
@RequestMapping("/api/projects/{projectId}/environments/{environment}/release-batches")
public class ReleaseBatchController {
    private final ReleaseBatchService batches;

    @PostMapping
    public ApiResponse<ReleaseBatchService.Batch> create(@PathVariable long projectId,
            @PathVariable String environment, @Valid @RequestBody ReleaseBatchService.Create body) {
        return ApiResponse.success(batches.create(projectId, environment, body));
    }

    @GetMapping
    public ApiResponse<List<ReleaseBatchService.Batch>> list(@PathVariable long projectId,
            @PathVariable String environment, @RequestParam(required = false) String service,
            @RequestParam(required = false) String status) {
        return ApiResponse.success(batches.list(projectId, environment, service, status));
    }

    @GetMapping("/{batchId}")
    public ApiResponse<ReleaseBatchService.Batch> get(@PathVariable long projectId,
            @PathVariable String environment, @PathVariable UUID batchId) {
        return ApiResponse.success(batches.get(projectId, environment, batchId));
    }

    @PostMapping("/{batchId}/advance")
    public ApiResponse<ReleaseBatchService.Batch> advance(@PathVariable long projectId,
            @PathVariable String environment, @PathVariable UUID batchId) {
        return ApiResponse.success(batches.advance(projectId, environment, batchId));
    }

    @PostMapping("/{batchId}/cancel")
    public ApiResponse<ReleaseBatchService.Batch> cancel(@PathVariable long projectId,
            @PathVariable String environment, @PathVariable UUID batchId) {
        return ApiResponse.success(batches.cancel(projectId, environment, batchId));
    }
}
