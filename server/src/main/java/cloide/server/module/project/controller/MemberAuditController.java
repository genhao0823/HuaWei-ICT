package cloide.server.module.project.controller;

import cloide.server.common.ApiResponse;
import cloide.server.module.project.service.MemberAuditService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/member-audit")
public class MemberAuditController {
    private final MemberAuditService audits;

    @GetMapping
    public ApiResponse<List<MemberAuditService.Entry>> list(@PathVariable long projectId,
            @RequestParam(defaultValue = "0") @Min(0) long after,
            @RequestParam(defaultValue = "100") @Min(1) @Max(100) int limit,
            @RequestParam(required = false) @Positive Long userId) {
        return ApiResponse.success(audits.list(projectId, after, limit, userId));
    }
}
