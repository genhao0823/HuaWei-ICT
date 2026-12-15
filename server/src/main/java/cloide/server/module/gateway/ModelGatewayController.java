package cloide.server.module.gateway;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/model-gateway")
public class ModelGatewayController {
    private final ModelGatewayService service;

    public record Upsert(
            @NotNull UUID requestId,
            Integer expectedVersion,
            Boolean enabled,
            @NotBlank @Size(max=128) String model,
            @NotBlank @Size(max=512) String baseUrl,
            @Size(max=512) String apiKey,
            boolean allowInsecureHttp,
            @NotNull @Size(min=1, max=32) List<@NotBlank @Size(max=240) String> sourceFiles,
            @Min(1) @Max(10_000_000) int maxInputTokens,
            @Min(1) @Max(2_000_000) int maxOutputTokens,
            @Min(1) @Max(32) int maxRounds,
            @Min(5) @Max(300) int requestTimeoutSeconds,
            @Min(60) @Max(3600) int leaseTtlSeconds,
            // 按量单价（每百万 token）与币种：三者同时给出或同时省略；省略表示未定价，费用只报 token 不估金额。
            @DecimalMin("0") @Digits(integer = 12, fraction = 6) BigDecimal inputPricePerMillion,
            @DecimalMin("0") @Digits(integer = 12, fraction = 6) BigDecimal outputPricePerMillion,
            @Pattern(regexp = "[A-Z]{3}") String priceCurrency) {}

    public record RotateKey(@NotNull UUID requestId, @NotNull @Min(1) Integer expectedVersion,
            @NotBlank @Size(max = 512) String apiKey) { }

    @GetMapping
    public ApiResponse<ModelGatewayService.PolicyView> get(@PathVariable long projectId) {
        return ApiResponse.success(service.get(projectId));
    }

    @PostMapping("/rotate-key")
    public ApiResponse<ModelGatewayService.KeyRotation> rotateKey(@PathVariable long projectId,
            @Valid @RequestBody RotateKey body) {
        return ApiResponse.success(service.rotateKey(projectId, body.requestId(), body.expectedVersion(),
                body.apiKey()));
    }

    @GetMapping("/rotations")
    public ApiResponse<List<ModelGatewayService.KeyRotation>> rotations(@PathVariable long projectId) {
        return ApiResponse.success(service.keyRotations(projectId));
    }

    @PutMapping
    public ApiResponse<ModelGatewayService.PolicyView> put(@PathVariable long projectId,
            @Valid @RequestBody Upsert body) {
        return ApiResponse.success(service.upsert(projectId, body));
    }
}
