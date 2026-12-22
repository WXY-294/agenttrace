package io.github.agenttrace.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 确定性 Agent 模拟器。
 *
 * <p><b>它是什么</b>：一个完全确定、可离线重放的 Agent。它不调用任何模型，
 * 而是用一条明确的规则来模拟「LLM 读工具描述时的行为」，从而让<b>工具描述质量
 * 变成一个可测量、可对照的变量</b>。
 *
 * <p><b>模拟的规则</b>（对应真实 LLM 使用工具描述的三种依赖）：
 * <ol>
 *   <li><b>工具选择</b>：LLM 靠任务描述里的词和工具描述里的词做匹配来选工具。
 *       这里用关键词命中率近似 —— 描述里没出现任务关键词的工具，Agent 就认不出来。</li>
 *   <li><b>参数填充</b>：任务没提到的参数，Agent 只能从工具描述里读。
 *       描述里给了默认值就能填，没给就只能空着 → 参数缺失。</li>
 *   <li><b>取值校验</b>：描述里写明了取值范围，Agent 才知道该填什么；
 *       没写就会填出范围外的值 → 参数非法。</li>
 * </ol>
 *
 * <p><b>诚实的边界</b>：这是对 LLM 行为的<b>有意的简化</b>，不是对它的建模。
 * 真实的 LLM 有语义理解能力，能从模糊描述里推断出意图，而这里只能字面匹配。
 * 因此本工具度量的是<b>「描述里缺少信息」造成的确定性损失</b>，
 * 而非「LLM 的真实成功率」。这个局限在 DESIGN.md 里单列了一节。
 */
public final class SimulatorAgent {

    /** 同一个动作最多重试几次。 */
    private final int maxRetries;

    public SimulatorAgent() {
        this(2);
    }

    public SimulatorAgent(int maxRetries) {
        this.maxRetries = maxRetries;
    }

    /**
     * 执行一个任务，产出轨迹。
     *
     * @param task     任务
     * @param registry 当前描述方案下的工具表
     */
    public Trace run(Task task, ToolRegistry registry) {
        List<Step> steps = new ArrayList<>();
        int tokens = 0;

        // ── 第一步：选工具并调用 ────────────────────────────────────────
        ToolSpec chosen = selectTool(task, registry);
        Map<String, String> arguments = buildArguments(task, chosen, registry, null);

        if (chosen == null) {
            steps.add(new Step(0, "找不到合适的工具", null, Map.of(),
                    "工具表中没有任何工具与任务描述匹配", false, FailureMode.TOOL_UNAVAILABLE));
            return new Trace(task.id(), task.goal(), steps, false, tokens);
        }

        FailureMode failure = evaluateCall(task, chosen, arguments, registry);
        steps.add(new Step(0, "调用 " + chosen.name(), chosen.name(), arguments,
                observationFor(task, chosen, arguments, failure), false, failure));
        tokens += estimateTokens(chosen, arguments);

        // ── 失败后重试（真实 Agent 的典型行为）──────────────────────────
        int attempt = 0;
        while (failure.isFailure() && attempt < maxRetries) {
            attempt++;
            steps.add(new Step(steps.size(), "重试 " + chosen.name(), chosen.name(), arguments,
                    observationFor(task, chosen, arguments, failure), false, failure));
            tokens += estimateTokens(chosen, arguments);
            if (attempt >= 2) {
                // 连续同动作无进展 → 判定为循环不收敛
                steps.add(new Step(steps.size(), "再次尝试同样的调用", chosen.name(), arguments,
                        "结果与上次相同，没有新进展", false, FailureMode.LOOP));
                tokens += estimateTokens(chosen, arguments);
                break;
            }
        }

        // ── 多步任务：把第一步的观察结果带到第二步 ──────────────────────
        if (task.isMultiStep()) {
            ToolSpec followUp = registry.get(task.followUpTool());
            if (followUp == null) {
                steps.add(new Step(steps.size(), "需要调用后续工具但工具表中没有",
                        null, Map.of(), "工具缺失", false, FailureMode.TOOL_UNAVAILABLE));
                return new Trace(task.id(), task.goal(), steps, false, tokens);
            }

            // 第二步的参数：从第一步的观察结果带过来的值 + 描述里声明的可选参数默认值
            Map<String, String> carry = new LinkedHashMap<>();
            boolean carried = steps.stream().anyMatch(s -> !s.failureMode().isFailure());
            if (carried) {
                // 用与第一步相同的规则填充后续工具的参数，但把携带值作为已知信息
                carry.putAll(buildArguments(task, followUp, registry, task.carryValue()));
                if (task.carryParam() != null && task.carryValue() != null) {
                    carry.put(task.carryParam(), task.carryValue());
                }
            }

            FailureMode followFailure = FailureMode.NONE;
            if (!carried) {
                // 第一步就失败了，第二步拿不到要带过去的值
                followFailure = FailureMode.CONTEXT_LOST;
            } else {
                followFailure = evaluateCall(task, followUp, carry, registry);
            }
            steps.add(new Step(steps.size(), "调用 " + followUp.name(), followUp.name(), carry,
                    observationFor(task, followUp, carry, followFailure), false, followFailure));
            tokens += estimateTokens(followUp, carry);
        }

        // ── 收尾 ───────────────────────────────────────────────────────
        boolean success = steps.stream().noneMatch(s -> s.failureMode().isFailure());
        boolean complete = coversRequiredTools(task, steps);
        if (success && !complete) {
            // 工具都调对了，但流程没走完就宣告完成
            steps.add(new Step(steps.size(), "任务已完成", null, Map.of(),
                    "声明完成", true, FailureMode.EARLY_STOP));
            success = false;
            tokens += 20;
        } else if (success) {
            steps.add(new Step(steps.size(), "任务已完成", null, Map.of(),
                    "声明完成", true, FailureMode.NONE));
            tokens += 20;
        } else {
            steps.add(new Step(steps.size(), "放弃任务", null, Map.of(),
                    "无法完成任务", true, FailureMode.EARLY_STOP));
            success = false;
            tokens += 20;
        }

        return new Trace(task.id(), task.goal(), steps, success, tokens);
    }

    /**
     * 工具选择：用任务关键词在工具名与描述中的命中率打分。
     *
     * <p>工具名权重更高 —— 真实 Agent 也更倾向按名字猜工具。
     */
    private ToolSpec selectTool(Task task, ToolRegistry registry) {
        ToolSpec best = null;
        int bestScore = 0;
        for (ToolSpec spec : registry.all()) {
            int score = 2 * keywordHits(spec.name(), task.intentKeywords())
                    + keywordHits(spec.description(), task.intentKeywords());
            if (score > bestScore) {
                bestScore = score;
                best = spec;
            }
        }
        // 一个关键词都没命中 —— Agent 无法从描述里认出来
        return bestScore == 0 ? null : best;
    }

    /** 关键词命中率：任务关键词有多少个出现在给定文本里。 */
    private int keywordHits(String text, List<String> keywords) {
        if (text == null) {
            return 0;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        int hits = 0;
        for (String keyword : keywords) {
            if (keyword != null && !keyword.isBlank() && lower.contains(keyword.toLowerCase(Locale.ROOT))) {
                hits++;
            }
        }
        return hits;
    }

    /**
     * 参数填充。
     *
     * <p><b>关键区分</b>：一个工具<b>实际需要</b>哪些参数是工具自身的属性
     * （由任务的期望参数定义，三套描述方案完全相同）；而描述里<b>声明</b>了什么，
     * 决定了 Agent 能不能填出这些参数。
     *
     * <p>因此：
     * <ul>
     *   <li>描述里根本没提这个参数 → Agent 不知道要传 → 缺失</li>
     *   <li>描述里提了，且任务里出现了该参数名或取值 → Agent 能填</li>
     *   <li>描述里提了，任务里没出现，但给了默认值 → Agent 用默认值兜底</li>
     *   <li>描述里提了，任务里没出现，也没有默认值 → Agent 只能空着 → 缺失</li>
     * </ul>
     */
    private Map<String, String> buildArguments(Task task, ToolSpec spec, ToolRegistry registry, String carryValue) {
        Map<String, String> arguments = new LinkedHashMap<>();
        if (spec == null) {
            return arguments;
        }
        // 工具实际需要的参数（内在契约），与描述无关
        for (Map.Entry<String, String> need : task.expectedParamsFor(spec.name()).entrySet()) {
            String paramName = need.getKey();
            ParamSpec declared = spec.param(paramName);
            if (declared == null) {
                // 描述里没声明这个参数 —— Agent 无从得知要传
                continue;
            }
            String value = need.getValue();
            boolean valueKnown = task.mentionsParam(paramName) || task.mentionsValue(value);
            if (!valueKnown && carryValue != null && carryValue.equals(value)) {
                valueKnown = true;
            }
            if (!valueKnown) {
                // 任务没提，Agent 只能靠描述里的默认值
                if (declared.hasDefault()) {
                    arguments.put(paramName, declared.defaultValue());
                }
                continue;
            }
            arguments.put(paramName, value);
        }
        // 可选参数用默认值兜底
        for (ParamSpec declared : spec.params()) {
            if (!declared.required() && declared.hasDefault()
                    && !arguments.containsKey(declared.name())) {
                arguments.put(declared.name(), declared.defaultValue());
            }
        }
        return arguments;
    }

    /**
     * 评估一次调用的局部失败类型。
     */
    private FailureMode evaluateCall(Task task, ToolSpec spec,
                                     Map<String, String> arguments, ToolRegistry registry) {
        if (spec == null) {
            return FailureMode.TOOL_UNAVAILABLE;
        }
        // 选错了工具
        if (!spec.name().equals(task.targetTool())
                && !(task.isMultiStep() && spec.name().equals(task.followUpTool()))) {
            return FailureMode.TOOL_MISSELECTED;
        }
        // 缺参数：按工具的内在契约检查，而不是按描述里声明了什么
        for (Map.Entry<String, String> need : task.expectedParamsFor(spec.name()).entrySet()) {
            String provided = arguments.get(need.getKey());
            if (provided == null) {
                return FailureMode.ARGUMENT_MISSING;
            }
        }
        // 参数取值非法
        for (Map.Entry<String, String> entry : arguments.entrySet()) {
            ParamSpec param = spec.param(entry.getKey());
            if (param != null && !param.accepts(entry.getValue())) {
                return FailureMode.ARGUMENT_INVALID;
            }
        }
        return FailureMode.NONE;
    }

    /** 是否覆盖了任务要求的全部工具调用。 */
    private boolean coversRequiredTools(Task task, List<Step> steps) {
        List<String> required = task.requiredToolSequence();
        int index = 0;
        for (Step step : steps) {
            if (index < required.size() && step.hasToolCall()
                    && step.toolName().equals(required.get(index))) {
                index++;
            }
        }
        return index >= required.size();
    }

    /** 生成观察结果文本。 */
    private String observationFor(Task task, ToolSpec spec,
                                 Map<String, String> arguments, FailureMode failure) {
        if (failure == FailureMode.NONE) {
            StringBuilder sb = new StringBuilder(spec.name() + " 执行成功");
            if (!task.expectedParams().isEmpty() && spec.name().equals(task.targetTool())) {
                sb.append("，返回：");
                task.expectedParams().forEach((k, v) -> sb.append(k).append('=').append(v).append(' '));
            }
            return sb.toString();
        }
        return switch (failure) {
            case TOOL_UNAVAILABLE -> "工具表中没有可用工具";
            case TOOL_MISSELECTED -> "该工具无法处理该请求";
            case ARGUMENT_MISSING -> "缺少必填参数";
            case ARGUMENT_INVALID -> "参数取值不在允许范围内";
            case LOOP -> "结果与上次相同";
            case CONTEXT_LOST -> "缺少上一步的结果，无法继续";
            case EARLY_STOP -> "已提前返回";
            case OBSERVATION_IGNORED -> "结果为空";
            case UNKNOWN -> "执行异常";
            case NONE -> "";
        };
    }

    /** 估算 token 消耗：描述越长、参数越多，消耗越大。 */
    private int estimateTokens(ToolSpec spec, Map<String, String> arguments) {
        int tokens = spec.fullDescription().length() / 2;
        for (Map.Entry<String, String> entry : arguments.entrySet()) {
            tokens += entry.getKey().length() / 2 + entry.getValue().length() / 2;
        }
        return Math.max(10, tokens);
    }
}
