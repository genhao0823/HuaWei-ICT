package cloide.server.module.system;

import cloide.server.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 平台管理员在恢复模式核对未收敛作业。读取本身不放开派发。 */
@RestController
@RequestMapping("/api/system")
@RequiredArgsConstructor
public class RecoveryLedgerController {
    private final RecoveryLedgerService ledger;

    @GetMapping("/recovery-ledger")
    public ApiResponse<RecoveryLedgerService.Ledger> ledger() {
        return ApiResponse.success(ledger.read());
    }
}
