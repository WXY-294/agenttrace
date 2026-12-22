package io.github.agenttrace.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务定义。
 *
 * @param id             任务 id
 * @param goal           任务目标（自然语言）
 * @param intentKeywords 任务里的意图关键词 —— Agent 靠这些词在工具描述里做匹配
 * @param targetTool     期望调用的工具
 * @param expectedParams 期望的参数
 * @param followUpTool   需要在第二步调用的工具；为 null 表示单步任务
 * @param followUpParams 后续工具期望的参数
 * @param carryParam     需要从第一步观察结果带到第二步的参数名
 * @param carryValue     带到第二步的取值
 * @param distractors    干扰工具（存在但不该被选中）
 * @param category       分类
 */
public record Task(
        String id,
        String goal,
        List<String> intentKeywords,
        String targetTool,
        Map<String, String> expectedParams,
        String followUpTool,
        Map<String, String> followUpParams,
        String carryParam,
        String carryValue,
        List<String> distractors,
        String category) {

    public Task {
        intentKeywords = intentKeywords == null ? List.of() : List.copyOf(intentKeywords);
        expectedParams = expectedParams == null ? Map.of() : Map.copyOf(expectedParams);
        followUpParams = followUpParams == null ? Map.of() : Map.copyOf(followUpParams);
        distractors = distractors == null ? List.of() : List.copyOf(distractors);
    }

    /** 是否为需要两步的多步任务。 */
    public boolean isMultiStep() {
        return followUpTool != null && !followUpTool.isBlank();
    }

    /**
     * 某个工具调用步骤的期望参数。
     *
     * <p>多步任务里两个工具需要的参数不同 —— 第一个工具要 {@code query}，
     * 第二个要 {@code docId}。用同一个期望集合去校验两步，会把正确的调用判成缺失参数。
     */
    public Map<String, String> expectedParamsFor(String toolName) {
        if (toolName != null && toolName.equals(followUpTool)) {
            return followUpParams;
        }
        return expectedParams;
    }

    /** 完整需要的工具序列。 */
    public List<String> requiredToolSequence() {
        List<String> sequence = new ArrayList<>();
        sequence.add(targetTool);
        if (isMultiStep()) {
            sequence.add(followUpTool);
        }
        return sequence;
    }

    /** 任务目标里是否提到了某个参数名。 */
    public boolean mentionsParam(String paramName) {
        return goal.contains(paramName);
    }

    /** 任务目标里是否提到了某个取值。 */
    public boolean mentionsValue(String value) {
        return value != null && goal.contains(value);
    }

    /** 该任务的期望参数个数。 */
    public int expectedParamCount() {
        return expectedParams.size();
    }
}
