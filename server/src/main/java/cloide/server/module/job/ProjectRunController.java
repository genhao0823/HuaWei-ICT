package cloide.server.module.job;

import cloide.server.common.ApiResponse;
import cloide.server.common.sse.ProjectEventStreamManager;
import cloide.server.common.sse.SseCursor;
import cloide.server.security.AuthenticatedUser;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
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
@RequestMapping("/api/projects/{projectId}/runs")
@Validated
@RequiredArgsConstructor
public class ProjectRunController {
    private final ProjectRunService service;
    private ProjectEventStreamManager streams;

    @Autowired
    void attachEventStream(ProjectEventStreamManager streams) {
        this.streams = streams;
    }

    @PostMapping
    public ApiResponse<ProjectRun> create(@PathVariable @Positive long projectId, @Valid @RequestBody RunRequest body,
            @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.success(service.create(projectId, user.id(), body));
    }

    @GetMapping
    public ApiResponse<List<ProjectRun>> list(@PathVariable @Positive long projectId) {
        return ApiResponse.success(service.list(projectId));
    }

    @GetMapping("/{jobId}")
    public ApiResponse<ProjectRun> get(@PathVariable @Positive long projectId, @PathVariable UUID jobId) {
        return ApiResponse.success(service.read(projectId, jobId.toString()));
    }

    @GetMapping("/{jobId}/steps")
    public ApiResponse<List<ProjectRunStore.RunStep>> steps(@PathVariable @Positive long projectId,
            @PathVariable UUID jobId) {
        return ApiResponse.success(service.steps(projectId, jobId.toString()));
    }

    @GetMapping("/{jobId}/events")
    public ApiResponse<List<ProjectRunStore.RunEvent>> events(@PathVariable @Positive long projectId,
            @PathVariable UUID jobId) {
        return ApiResponse.success(service.events(projectId, jobId.toString()));
    }

    @GetMapping("/{jobId}/logs")
    public ApiResponse<List<ProjectRunStore.LogLine>> logs(@PathVariable @Positive long projectId,
            @PathVariable UUID jobId, @RequestParam(defaultValue = "0") @Min(0) int after) {
        return ApiResponse.success(service.logs(projectId, jobId.toString(), after));
    }

    @GetMapping(value = "/{jobId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable @Positive long projectId, @PathVariable UUID jobId,
            @RequestParam(defaultValue = "0") @Min(0) long afterEventSeq,
            @RequestParam(defaultValue = "0") @Min(0) int afterLogSeq,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @AuthenticationPrincipal AuthenticatedUser user, HttpServletRequest request, HttpServletResponse response) {
        // 完成已建立的流时容器发生 ASYNC 续接，不得再次建流或占用配额。
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            return null;
        }
        SseCursor.RunCursor cursor = SseCursor.run(lastEventId, afterEventSeq, afterLogSeq);
        return streams.open(user.id(), projectId, response, service.stream(projectId, jobId.toString(), cursor));
    }

    @PostMapping("/{jobId}/cancel")
    public ApiResponse<ProjectRun> cancel(@PathVariable @Positive long projectId, @PathVariable UUID jobId) {
        return ApiResponse.success(service.cancel(projectId, jobId.toString()));
    }
}
