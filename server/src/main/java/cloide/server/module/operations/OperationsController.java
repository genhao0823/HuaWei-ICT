package cloide.server.module.operations;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/operations")
public class OperationsController {
    public record Request(@NotNull UUID requestId, @NotNull @Pattern(regexp="rollback|repair|confirm_cause") String action,
                          @NotNull UUID releaseId, @Positive Long buildNode, @NotBlank @Size(max=1200) String rationale) {}
    public record DependencyRequest(@NotBlank @Pattern(regexp = "dev|test|prod") String environment,
            @NotBlank @Size(max = 64) String service, @Positive long instanceId) {}
    public record CheckRequest(@NotNull UUID requestId) {}
    public record DiagnosisRequest(@NotNull UUID requestId) {}
    public record DiagnosisDecision(@NotNull UUID requestId, @Positive Long buildNode) {}
    private final OperationsService operations;
    private final ConnectionCheckService checks;
    private final ConnectionAuthCheckService authChecks;
    private final AlertDiagnosisService diagnoses;

    @GetMapping("/topology")
    public ApiResponse<List<OperationsService.ServiceNode>> topology(@PathVariable long projectId) {
        return ApiResponse.success(operations.topology(projectId));
    }

    @GetMapping("/alerts")
    public ApiResponse<List<OperationsService.Alert>> alerts(@PathVariable long projectId,
            @RequestParam(defaultValue="0") long before,@RequestParam(defaultValue="50") int limit) {
        return ApiResponse.success(operations.alerts(projectId,before,limit));
    }

    @GetMapping("/alerts/{alertId}")
    public ApiResponse<OperationsService.Detail> detail(@PathVariable long projectId,@PathVariable long alertId) {
        return ApiResponse.success(operations.detail(projectId,alertId));
    }

    @PostMapping("/alerts/{alertId}/actions")
    public ApiResponse<OperationsService.Action> act(@PathVariable long projectId,@PathVariable long alertId,
                                                    @Valid @RequestBody Request body) {
        return ApiResponse.success(operations.act(projectId,alertId,body));
    }

    @GetMapping("/alerts/{alertId}/diagnoses")
    public ApiResponse<List<AlertDiagnosisService.Diagnosis>> diagnoses(@PathVariable long projectId,
            @PathVariable long alertId) {
        return ApiResponse.success(diagnoses.list(projectId, alertId));
    }

    @PostMapping("/alerts/{alertId}/diagnoses")
    public ApiResponse<AlertDiagnosisService.Diagnosis> draftDiagnosis(@PathVariable long projectId,
            @PathVariable long alertId, @Valid @RequestBody DiagnosisRequest body) {
        return ApiResponse.success(diagnoses.draft(projectId, alertId, body.requestId()));
    }

    @PostMapping("/alerts/{alertId}/diagnoses/{diagnosisId}/accept")
    public ApiResponse<AlertDiagnosisService.Diagnosis> acceptDiagnosis(@PathVariable long projectId,
            @PathVariable long alertId, @PathVariable String diagnosisId,
            @Valid @RequestBody DiagnosisDecision body) {
        return ApiResponse.success(diagnoses.accept(projectId, alertId, diagnosisId, body.requestId(),
                body.buildNode()));
    }

    @PostMapping("/alerts/{alertId}/diagnoses/{diagnosisId}/reject")
    public ApiResponse<AlertDiagnosisService.Diagnosis> rejectDiagnosis(@PathVariable long projectId,
            @PathVariable long alertId, @PathVariable String diagnosisId,
            @Valid @RequestBody DiagnosisRequest body) {
        return ApiResponse.success(diagnoses.reject(projectId, alertId, diagnosisId, body.requestId()));
    }

    @GetMapping("/dependencies")
    public ApiResponse<List<OperationsService.ServiceDependency>> dependencies(@PathVariable long projectId) {
        return ApiResponse.success(operations.dependencies(projectId));
    }

    @PostMapping("/dependencies")
    public ApiResponse<OperationsService.ServiceDependency> recordDependency(@PathVariable long projectId,
            @Valid @RequestBody DependencyRequest body) {
        return ApiResponse.success(operations.recordDependency(projectId, body.environment(), body.service(),
                body.instanceId()));
    }

    @DeleteMapping("/dependencies/{dependencyId}")
    public ApiResponse<OperationsService.ServiceDependency> removeDependency(@PathVariable long projectId,
            @PathVariable long dependencyId) {
        return ApiResponse.success(operations.removeDependency(projectId, dependencyId));
    }

    @GetMapping("/dependencies/{dependencyId}/connection-checks")
    public ApiResponse<List<ConnectionCheckService.Check>> connectionChecks(@PathVariable long projectId,
            @PathVariable long dependencyId) {
        return ApiResponse.success(checks.list(projectId, dependencyId));
    }

    @PostMapping("/dependencies/{dependencyId}/connection-checks")
    public ApiResponse<ConnectionCheckService.Check> recordConnectionCheck(@PathVariable long projectId,
            @PathVariable long dependencyId, @Valid @RequestBody CheckRequest body) {
        return ApiResponse.success(checks.record(projectId, dependencyId, body.requestId()));
    }

    @GetMapping("/dependencies/{dependencyId}/auth-checks")
    public ApiResponse<List<ConnectionAuthCheckService.Check>> authChecks(@PathVariable long projectId,
            @PathVariable long dependencyId) {
        return ApiResponse.success(authChecks.list(projectId, dependencyId));
    }

    @PostMapping("/dependencies/{dependencyId}/auth-checks")
    public ApiResponse<ConnectionAuthCheckService.Check> recordAuthCheck(@PathVariable long projectId,
            @PathVariable long dependencyId, @Valid @RequestBody CheckRequest body) {
        return ApiResponse.success(authChecks.record(projectId, dependencyId, body.requestId()));
    }
}
