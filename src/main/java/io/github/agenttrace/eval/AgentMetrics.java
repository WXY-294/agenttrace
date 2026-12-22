package io.github.agenttrace.eval;

import io.github.agenttrace.core.FailureMode;
import io.github.agenttrace.core.Trace;
import io.github.agenttrace.diag.FailureClassifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 轨迹评测指标。
 *
 * <p>这一组指标回答的是「Agent 表现如何」以及「<b>失败主要出在哪一类设计上</b>」，
 * 而不是「模型强不强」。
 */
public record AgentMetrics(
        String label,
        int taskCount,
        int successCount,
        double successRate,
        double toolSelectionAccuracy,
        double argumentAccuracy,
        double averageSteps,
        double averageTokens,
        int firstFailureStepSum,
        int symptomSteps,
        int rootCauseCount,
        Map<FailureMode, Integer> rootCauseDistribution,
        List<FailureClassifier.Attribution> attributions) {

    /**
     * 症状步与根因的比值。
     *
     * <p>这个指标衡量「一次失败会连带产生多少噪声」。
     * 比值越高，说明只看最后一个失败步骤越容易误判 —— 根因被大量症状淹没。
     */
    public double symptomToRootRatio() {
        return rootCauseCount == 0 ? 0 : (double) symptomSteps / rootCauseCount;
    }

    /** 首次失败步的平均位置（越小说明问题发现得越早，也说明规划越差）。 */
    public double averageFirstFailureStep() {
        return taskCount == 0 ? 0 : (double) firstFailureStepSum / taskCount;
    }

    /** 根因分布的可读文本。 */
    public String rootCauseSummary() {
        if (rootCauseDistribution.isEmpty()) {
            return "-";
        }
        List<String> parts = new ArrayList<>();
        rootCauseDistribution.forEach((mode, count) -> parts.add(mode.displayName() + " " + count));
        return String.join(" / ", parts);
    }
}
