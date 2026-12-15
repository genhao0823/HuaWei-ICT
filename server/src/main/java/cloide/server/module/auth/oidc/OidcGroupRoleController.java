package cloide.server.module.auth.oidc;

import cloide.server.common.ApiResponse;
import cloide.server.security.AuthenticatedUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/api/admin/oidc/group-roles")
@RequiredArgsConstructor
public class OidcGroupRoleController {
    public record Upsert(@NotBlank @Size(max=255) String group, @Positive long projectId,
            @NotBlank @Pattern(regexp="viewer|developer") String role) { }

    private final OidcAccounts accounts;

    @GetMapping
    public ApiResponse<List<OidcAccounts.GroupRole>> list() {
        return ApiResponse.success(accounts.listGroupRoles());
    }

    @PutMapping
    public ApiResponse<OidcAccounts.GroupRole> put(@Valid @RequestBody Upsert body,
            @AuthenticationPrincipal AuthenticatedUser admin) {
        return ApiResponse.success(accounts.upsertGroupRole(body.group(), body.projectId(), body.role(), admin.id()));
    }

    @DeleteMapping
    public ApiResponse<Void> delete(@RequestParam @NotBlank @Size(max=255) String group,
            @RequestParam @Positive long projectId) {
        accounts.removeGroupRole(group, projectId);
        return ApiResponse.success(null);
    }
}
