package cloide.server.module.system;

import cloide.server.common.ApiResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 平台管理员统一跨模块审计检索与合规导出。 */
@RestController
@Validated
@RequestMapping("/api/admin/audit-events")
@RequiredArgsConstructor
public class AdminAuditController {

    private final AdminAuditService audits;

    @GetMapping
    public ApiResponse<AdminAuditService.AuditPage> search(
            @RequestParam(required = false) String category,
            @RequestParam(required = false) @Positive Long actorId,
            @RequestParam(required = false) @Positive Long projectId,
            @RequestParam(required = false) @Positive Long serverId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) @Min(1) @Max(200) Integer limit,
            @RequestParam(required = false) String cursor) {
        return ApiResponse.success(audits.search(category, actorId, projectId, serverId,
                from, to, limit, cursor));
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false, defaultValue = "ndjson") String format,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) @Positive Long actorId,
            @RequestParam(required = false) @Positive Long projectId,
            @RequestParam(required = false) @Positive Long serverId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) @Min(1) @Max(2000) Integer limit) {
        AdminAuditService.Export export = audits.export(format, category, actorId, projectId,
                serverId, from, to, limit);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(export.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + export.filename() + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Audit-Export-Count", String.valueOf(export.count()))
                .header("X-Audit-Export-Truncated", String.valueOf(export.truncated()))
                .body(export.content());
    }
}
