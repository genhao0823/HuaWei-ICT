package cloide.server.module.operations;

import cloide.server.common.ApiResponse;
import cloide.server.websocket.AgentAuthenticationService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/api/release-agent")
@RequiredArgsConstructor
public class ProjectObservationController {
    private final AgentAuthenticationService authentication;
    private final ProjectObservationService observations;

    @PostMapping("/observations")
    public ApiResponse<ProjectObservationService.Reported> report(@RequestParam long serverId,
            @RequestHeader(value = "X-Agent-Token", required = false) String token,
            @Valid @RequestBody ProjectObservationService.Batch body) {
        authentication.authenticate(serverId, token);
        return ApiResponse.success(observations.report(serverId, body));
    }
}
