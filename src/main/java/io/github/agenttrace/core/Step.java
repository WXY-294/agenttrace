package io.github.agenttrace.core;

import java.util.List;

/**
 * 轨迹中的一步。
 *
 * <p>一步 = 一次「思考 → 动作 → 观察」的完整循环。这是 Agent 行为分析的基本单位。
 *
 * @param index        步序号，从 0 开始
 * @param thought      模型的思考内容
 * @param toolName     调用的工具名；空表示本步没有调用工具
 * @param arguments    调用参数
 * @param observation  工具返回的观察结果
 * @param declaredSuccess 本步是否宣告任务完成
 * @param localFailure 本步的<b>局部</b>失败类型（NONE 表示本步本身没有出错）
 */
public record Step(
        int index,
        String thought,
        String toolName,
        java.util.Map<String, String> arguments,
        String observation,
        boolean declaredSuccess,
        FailureMode localFailure) {

    /** 本步是否调用了工具。 */
    public boolean hasToolCall() {
        return toolName != null && !toolName.isBlank();
    }

    /** 本步的失败类型。 */
    public FailureMode failureMode() {
        return localFailure == null ? FailureMode.NONE : localFailure;
    }

    /** 简短描述。 */
    public String describe() {
        if (!hasToolCall()) {
            return "[步骤 " + index + "] 未调用工具";
        }
        return "[步骤 " + index + "] " + toolName + " " + arguments;
    }
}
