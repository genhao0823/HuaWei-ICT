package cloide.server.module.system;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/api/admin/database-credentials")
@RequiredArgsConstructor
public class DatabaseCredentialController {
    public record ReloadRequest(@NotNull UUID requestId) { }

    private final DatabaseCredentialService credentials;

    @PostMapping("/reload")
    public ApiResponse<DatabaseCredentialService.Rotation> reload(@Valid @RequestBody ReloadRequest body) {
        return ApiResponse.success(credentials.reload(body.requestId()));
    }

    @GetMapping("/rotations")
    public ApiResponse<List<DatabaseCredentialService.Rotation>> rotations() {
        return ApiResponse.success(credentials.list());
    }
}
