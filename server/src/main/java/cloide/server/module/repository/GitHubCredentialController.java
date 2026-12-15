package cloide.server.module.repository;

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
@RequestMapping("/api/admin/github-app/credentials")
@RequiredArgsConstructor
public class GitHubCredentialController {
    public record CheckRequest(@NotNull UUID requestId) { }

    private final GitHubCredentialService credentials;

    @PostMapping("/check")
    public ApiResponse<GitHubCredentialService.Check> check(@Valid @RequestBody CheckRequest body) {
        return ApiResponse.success(credentials.check(body.requestId()));
    }

    @GetMapping("/checks")
    public ApiResponse<List<GitHubCredentialService.Check>> checks() {
        return ApiResponse.success(credentials.list());
    }
}
