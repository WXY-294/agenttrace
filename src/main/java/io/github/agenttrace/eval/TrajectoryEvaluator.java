package io.github.agenttrace.eval;

import io.github.agenttrace.core.FailureMode;
import io.github.agenttrace.core.SimulatorAgent;
import io.github.agenttrace.core.Step;
import io.github.agenttrace.core.Task;
import io.github.agenttrace.core.ToolRegistry;
import io.github.agenttrace.core.Trace;
import io.github.agenttrace.diag.FailureClassifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 轨迹评测器。
 *
 * <p>跑一批任务，产出 {@link AgentMetrics}。
 *
 * <p><b>关键设计</b>：所有指标都从<b>原始轨迹</b>现算，不做任何缓存或预聚合。
 * 这看着低效，但能杜绝一类隐蔽 bug —— 缓存里的结果与当前轨迹不同步，
 * 指标就会指向一份不存在的行为。开发前两个项目时都栽在「结果与数据错位」这类问题上，
 * 这里一律现算。
 */
public final class TrajectoryEvaluator {

    private final FailureClassifier classifier = new FailureClassifier();

    /**
     * 评测一批任务。
     *
     * @param label    本次评测的标签（通常是描述方案名）
     * @param tasks    任务集
     * @param registry 工具表
     */
    public AgentMetrics evaluate(String label, List<Task> tasks, ToolRegistry registry) {
        return evaluate(label, tasks, registry, new SimulatorAgent());
    }

    /**
     * 用指定的 Agent 实现评测。
     */
    public AgentMetrics evaluate(String label, List<Task> tasks, ToolRegistry registry,
                                 SimulatorAgent agent) {
        List<Trace> traces = new ArrayList<>();
        for (Task task : tasks) {
            traces.add(agent.run(task, registry));
        }
        return compute(label, tasks, traces);
    }

    /**
     * 从已有轨迹计算指标。评测回放轨迹时走这条路径。
     */
    public AgentMetrics compute(String label, List<Task> tasks, List<Trace> traces) {
        if (tasks.size() != traces.size()) {
            throw new IllegalArgumentException(
                    "任务数与轨迹数不一致: " + tasks.size() + " vs " + traces.size());
        }

        int successCount = 0;
        int toolSelectionHits = 0;
        int toolSelectionTotal = 0;
        int argumentHits = 0;
        int argumentTotal = 0;
        int stepSum = 0;
        int tokenSum = 0;
        int firstFailureSum = 0;
        int symptomSteps = 0;
        int rootCauseCount = 0;
        List<FailureClassifier.Attribution> attributions = new ArrayList<>();
        Map<FailureMode, Integer> distribution = new LinkedHashMap<>();

        for (int i = 0; i < tasks.size(); i++) {
            Task task = tasks.get(i);
            Trace trace = traces.get(i);

            if (trace.success()) {
                successCount++;
            }
            stepSum += trace.stepCount();
            tokenSum += trace.totalTokens();

            int firstFailure = trace.firstFailureIndex();
            if (firstFailure >= 0) {
                firstFailureSum += firstFailure;
            }

            // 工具选择准确率：调用了正确工具的步数占比
            for (Step step : trace.steps()) {
                if (!step.hasToolCall()) {
                    continue;
                }
                toolSelectionTotal++;
                boolean correct = task.requiredToolSequence().contains(step.toolName());
                if (correct) {
                    toolSelectionHits++;
                }
            }

            // 参数准确率：工具实际需要的参数是否都正确传了
            // （不要求参数集完全相等 —— 可选参数带默认值是允许的）
            for (Step step : trace.steps()) {
                if (!step.hasToolCall()) {
                    continue;
                }
                argumentTotal++;
                boolean correct = true;
                for (Map.Entry<String, String> need
                        : task.expectedParamsFor(step.toolName()).entrySet()) {
                    String provided = step.arguments().get(need.getKey());
                    if (provided == null || !provided.equals(need.getValue())) {
                        correct = false;
                        break;
                    }
                }
                if (correct) {
                    argumentHits++;
                }
            }

            // 根因归因
            FailureClassifier.Attribution attribution = classifier.attribute(trace);
            attributions.add(attribution);
            if (!attribution.success()) {
                rootCauseCount++;
                symptomSteps += attribution.symptomSteps().size();
                distribution.merge(attribution.rootCause(), 1, Integer::sum);
            }
        }

        int n = Math.max(1, tasks.size());
        return new AgentMetrics(label, tasks.size(), successCount,
                (double) successCount / n,
                toolSelectionTotal == 0 ? 0 : (double) toolSelectionHits / toolSelectionTotal,
                argumentTotal == 0 ? 0 : (double) argumentHits / argumentTotal,
                (double) stepSum / n,
                (double) tokenSum / n,
                firstFailureSum,
                symptomSteps,
                rootCauseCount,
                distribution,
                attributions);
    }
}
