package cloide.server.module.release;

import cloide.server.common.ApiResponse;
import cloide.server.common.sse.ProjectEventStreamManager;
import cloide.server.common.sse.SseCursor;
import cloide.server.security.AuthenticatedUser;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequiredArgsConstructor
@Validated
@RequestMapping("/api/projects/{projectId}/environments/{environment}/releases")
public class ReleaseController {
    private final ReleaseService releases;
    private ProjectEventStreamManager streams;

    @Autowired
    void attachEventStream(ProjectEventStreamManager streams) {
        this.streams = streams;
    }

    @GetMapping
    public ApiResponse<List<ReleaseService.Release>> list(@PathVariable long projectId, @PathVariable String environment) {
        return ApiResponse.success(releases.list(projectId, environment));
    }

    @PostMapping
    public ApiResponse<ReleaseService.Release> deploy(@PathVariable long projectId, @PathVariable String environment,
            @Valid @RequestBody ReleaseService.Deploy body) {
        return ApiResponse.success(releases.deploy(projectId, environment, body));
    }

    @PostMapping("/authorizations")
    public ApiResponse<ReleaseService.Authorization> authorize(@PathVariable long projectId,
            @PathVariable String environment, @Valid @RequestBody ReleaseService.Authorize body) {
        return ApiResponse.success(releases.authorize(projectId, environment, body));
    }

    @PostMapping("/{releaseId}/rollback")
    public ApiResponse<ReleaseService.Release> rollback(@PathVariable long projectId, @PathVariable String environment,
            @PathVariable UUID releaseId, @Valid @RequestBody ReleaseService.Retry body) {
        return ApiResponse.success(releases.rollback(projectId, environment, releaseId.toString(), body));
    }

    @PostMapping("/{releaseId}/cancel")
    public ApiResponse<ReleaseService.Release> cancel(@PathVariable long projectId, @PathVariable String environment,
            @PathVariable UUID releaseId) {
        return ApiResponse.success(releases.cancel(projectId, environment, releaseId.toString()));
    }

    @GetMapping("/{releaseId}/events")
    public ApiResponse<List<ReleaseService.Event>> events(@PathVariable long projectId, @PathVariable String environment,
            @PathVariable UUID releaseId) {
        return ApiResponse.success(releases.events(projectId, environment, releaseId.toString()));
    }

    @GetMapping(value = "/{releaseId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable long projectId, @PathVariable String environment,
            @PathVariable UUID releaseId, @RequestParam(defaultValue = "0") @Min(0) long after,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @AuthenticationPrincipal AuthenticatedUser user, HttpServletRequest request, HttpServletResponse response) {
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            return null;
        }
        long cursor = SseCursor.longInteger(lastEventId, after);
        return streams.open(user.id(), projectId, response,
                releases.stream(projectId, environment, releaseId.toString(), cursor));
    }
}
