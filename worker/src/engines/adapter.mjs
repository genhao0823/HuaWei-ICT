import { createOpenCodeAdapter } from "./opencode-adapter.mjs";
import { createPiAdapter } from "./pi-adapter.mjs";

/**
 * 引擎适配器契约：
 *
 * createEngineAdapter(policy) 返回 { name, run(context) }。context 包含：
 * - task / ws：已经由 workspace.mjs 校验并物化的任务与隔离工作树；
 * - tools：task.mjs 装配的全部受控工具，适配器不得自行增加工具；
 * - prompt：统一系统提示；emit：统一任务事件出口；
 * - token / signal：可动态刷新值的任务凭据与取消信号。
 *
 * run() 只处理模型会话、历史、轮次和文本事件，返回统一的 finished 对象。
 * 文件授权、审批、串行写入与摘要检查不属于引擎实现。
 */
export function createEngineAdapter(policy) {
  switch (policy?.engine ?? "pi") {
    case "pi": return createPiAdapter(policy);
    case "opencode": return createOpenCodeAdapter(policy);
    default: throw new Error("unknown coding engine");
  }
}
