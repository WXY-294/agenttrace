package io.github.agenttrace.diag;

import io.github.agenttrace.core.FailureMode;
import io.github.agenttrace.core.Step;
import io.github.agenttrace.core.Trace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 轨迹分类与根因归因。
 *
 * <p><b>为什么不能只看最后一个失败</b>：一条失败轨迹通常有多个失败步骤，
 * 但它们大多只是<b>症状</b>。例如「参数缺失」导致第一步失败，Agent 重试后
 * 判定「循环不收敛」，最后「提前宣告完成」—— 这三个都是失败，
 * 但真正的根因只有第一个。
 *
 * <p><b>归因规则</b>：
 * <ol>
 *   <li>收集轨迹中所有出现局部失败的步骤</li>
 *   <li>若某个失败之后仍有步骤成功，说明 Agent <b>自愈</b>了，该失败不是根因</li>
 *   <li>根因 = 最早的、未被自愈的失败步骤</li>
 *   <li>若所有失败都被自愈但任务仍失败 → 根因是「提前宣告完成」（最后一步）</li>
 * </ol>
 */
public final class FailureClassifier {

    /** 归因结果。 */
    public record Attribution(
            boolean success,
            FailureMode rootCause,
            int rootCauseStep,
            List<Step> symptomSteps,
            String explanation) {
    }

    /** 分类器。 */
    public FailureClassifier() {
    }

    /**
     * 对一条轨迹做归因。
     */
    public Attribution attribute(Trace trace) {
        List<Step> failed = new ArrayList<>();
        for (Step step : trace.steps()) {
            if (step.failureMode().isFailure()) {
                failed.add(step);
            }
        }

        if (trace.success() && failed.isEmpty()) {
            return new Attribution(true, FailureMode.NONE, -1, List.of(), "任务成功完成");
        }

        // 找出第一个「未被自愈」的失败：
        // 若该步之后存在任何成功的步骤，说明它被自愈了
        Step rootCause = null;
        List<Step> symptoms = new ArrayList<>();
        for (Step step : failed) {
            if (rootCause == null) {
                boolean recovered = trace.steps().stream()
                        .anyMatch(s -> s.index() > step.index() && !s.failureMode().isFailure());
                if (!recovered) {
                    rootCause = step;
                    continue;
                }
            }
            symptoms.add(step);
        }

        if (rootCause == null) {
            // 所有失败都被自愈了，但任务仍失败 → 根因在收尾
            Step last = trace.steps().get(trace.steps().size() - 1);
            for (Step step : failed) {
                if (!symptoms.contains(step)) {
                    symptoms.add(step);
                }
            }
            return new Attribution(false, FailureMode.EARLY_STOP, last.index(), symptoms,
                    "中途的失败已被自愈，真正的问题是最后一步提前宣告完成");
        }

        String explanation = switch (rootCause.failureMode()) {
            case ARGUMENT_MISSING -> "第 " + rootCause.index() + " 步缺少必填参数，"
                    + "后续的重试与放弃都是它的症状";
            case TOOL_MISSELECTED -> "第 " + rootCause.index() + " 步选错了工具，"
                    + "后续步骤都在错误的路径上";
            case ARGUMENT_INVALID -> "第 " + rootCause.index() + " 步参数取值非法，"
                    + "重试时重复了同样的错误";
            case TOOL_UNAVAILABLE -> "第 " + rootCause.index() + " 步缺少可用工具，后续无从补救";
            case CONTEXT_LOST -> "第 " + rootCause.index() + " 步丢失了上一步的结果，"
                    + "多步任务在此中断";
            case LOOP -> "第 " + rootCause.index() + " 步开始重复无进展的动作";
            case EARLY_STOP -> "第 " + rootCause.index() + " 步提前宣告完成";
            default -> "第 " + rootCause.index() + " 步出现失败";
        };

        return new Attribution(false, rootCause.failureMode(), rootCause.index(),
                symptoms, explanation);
    }

    /**
     * 对一批轨迹做归因，统计根因分布。
     *
     * <p>统计的是<b>根因</b>而非所有失败 —— 否则一个「参数缺失」会同时
     * 计入参数缺失、循环不收敛、提前宣告完成三类，让分布失真。
     */
    public Map<FailureMode, Integer> rootCauseDistribution(List<Trace> traces) {
        Map<FailureMode, Integer> distribution = new java.util.LinkedHashMap<>();
        for (Trace trace : traces) {
            Attribution attribution = attribute(trace);
            distribution.merge(attribution.rootCause(), 1, Integer::sum);
        }
        return distribution;
    }

    /** 归因结果分布。 */
    public java.util.Map<FailureMode, Integer> distributionOf(List<Attribution> attributions) {
        Map<FailureMode, Integer> distribution = new java.util.LinkedHashMap<>();
        for (Attribution attribution : attributions) {
            distribution.merge(attribution.rootCause(), 1, Integer::sum);
        }
        return distribution;
    }
}
