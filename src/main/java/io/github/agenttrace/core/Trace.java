package io.github.agenttrace.core;

import java.util.List;
import java.util.Map;

/**
 * 一次任务的完整执行轨迹。
 *
 * @param taskId     任务 id
 * @param goal       任务目标（自然语言）
 * @param steps      步骤序列
 * @param success    最终是否成功
 * @param totalTokens 消耗的 token 总量
 */
public record Trace(
        String taskId,
        String goal,
        List<Step> steps,
        boolean success,
        int totalTokens) {

    /** 步骤数。 */
    public int stepCount() {
        return steps.size();
    }

    /** 找出第一个出现局部失败的步序号；没有则返回 -1。 */
    public int firstFailureIndex() {
        for (Step step : steps) {
            if (step.failureMode().isFailure()) {
                return step.index();
            }
        }
        return -1;
    }

    /** 出现过的失败模式集合（去重）。 */
    public List<FailureMode> distinctFailures() {
        return steps.stream()
                .map(Step::failureMode)
                .filter(FailureMode::isFailure)
                .distinct()
                .toList();
    }

    /** 统计某个动作（工具名 + 参数）出现的次数，用于循环检测。 */
    public int actionRepeatCount(String toolName, Map<String, String> arguments) {
        int count = 0;
        for (Step step : steps) {
            if (step.hasToolCall()
                    && step.toolName().equals(toolName)
                    && step.arguments().equals(arguments)) {
                count++;
            }
        }
        return count;
    }
}
