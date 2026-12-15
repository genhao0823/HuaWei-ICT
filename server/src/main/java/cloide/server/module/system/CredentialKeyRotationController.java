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

/** 平台管理员查看并触发企业凭据主密钥多版本重加密。 */
@RestController
@Validated
@RequestMapping("/api/admin/credential-keys")
@RequiredArgsConstructor
public class CredentialKeyRotationController {

    public record ReencryptRequest(@NotNull UUID requestId) {
    }

    private final CredentialKeyRotationService rotations;

    @GetMapping("/status")
    public ApiResponse<CredentialKeyRotationService.Status> status() {
        return ApiResponse.success(rotations.status());
    }

    @PostMapping("/reencrypt")
    public ApiResponse<CredentialKeyRotationService.Reencryption> reencrypt(
            @Valid @RequestBody ReencryptRequest body) {
        return ApiResponse.success(rotations.reencrypt(body.requestId()));
    }

    @GetMapping("/reencryptions")
    public ApiResponse<List<CredentialKeyRotationService.Reencryption>> reencryptions() {
        return ApiResponse.success(rotations.list());
    }
}
