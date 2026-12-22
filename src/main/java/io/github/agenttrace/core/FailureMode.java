package io.github.agenttrace.core;

/**
 * 失败模式。
 *
 * <p>Agent 的失败很少是「模型不聪明」，而是<b>流程设计有漏洞</b>：
 * 工具没提供、工具描述没写清、参数没默认值、Agent 循环不收敛。
 * 把失败归到具体的模式上，才能给出可执行的改进建议。
 *
 * <p>{@link #UNKNOWN} 是刻意保留的兜底档：分类器不确定时归入 UNKNOWN，
 * 而不是硬猜一个具体类型。<b>漏判好过误判</b> —— 误判会把改进方向带偏，
 * 漏判只是少统计一类。
 */
public enum FailureMode {

    /** 未失败。 */
    NONE(false),

    /** 需要的工具不在可用工具表中 —— 工具集缺失。 */
    TOOL_UNAVAILABLE(true),

    /** 选错了工具 —— 通常是工具描述没写清意图。 */
    TOOL_MISSELECTED(true),

    /** 缺少必需参数 —— 通常是描述里没给默认值。 */
    ARGUMENT_MISSING(true),

    /** 参数值非法 —— 取值不在枚举范围内或类型不符。 */
    ARGUMENT_INVALID(true),

    /** 重复同一动作且无进展 —— 不收敛。 */
    LOOP(true),

    /** 任务未完成就宣告成功。 */
    EARLY_STOP(true),

    /** 观察结果里的关键线索未被利用。 */
    OBSERVATION_IGNORED(true),

    /** 后续步骤与前文的关键事实矛盾 —— 上下文丢失。 */
    CONTEXT_LOST(true),

    /** 无法判定。 */
    UNKNOWN(true);

    private final boolean failure;

    FailureMode(boolean failure) {
        this.failure = failure;
    }

    /** 是否属于失败。 */
    public boolean isFailure() {
        return failure;
    }

    /** 是否可以自愈（后续步骤可能恢复）。 */
    public boolean isRecoverable() {
        return this == OBSERVATION_IGNORED || this == ARGUMENT_INVALID;
    }

    /** 中文名，用于报告展示。 */
    public String displayName() {
        return switch (this) {
            case NONE -> "成功";
            case TOOL_UNAVAILABLE -> "工具缺失";
            case TOOL_MISSELECTED -> "工具选错";
            case ARGUMENT_MISSING -> "参数缺失";
            case ARGUMENT_INVALID -> "参数非法";
            case LOOP -> "循环不收敛";
            case EARLY_STOP -> "提前宣告完成";
            case OBSERVATION_IGNORED -> "线索未利用";
            case CONTEXT_LOST -> "上下文丢失";
            case UNKNOWN -> "无法判定";
        };
    }

    /** 该失败模式对应的改进方向。 */
    public String remedy() {
        return switch (this) {
            case NONE -> "-";
            case TOOL_UNAVAILABLE -> "把该工具加入工具表，或用已有工具组合替代";
            case TOOL_MISSELECTED -> "在工具描述里补上意图关键词，与任务描述用同一套措辞";
            case ARGUMENT_MISSING -> "为参数标注类型并给出默认值，让 Agent 无需猜测";
            case ARGUMENT_INVALID -> "把取值范围写进描述，或改为开放取值 + 校验提示";
            case LOOP -> "增加无进展检测，达到阈值即中止并报告";
            case EARLY_STOP -> "定义明确的完成标准，并校验完成条件后再宣告成功";
            case OBSERVATION_IGNORED -> "在观察结果里直接给出下一步建议";
            case CONTEXT_LOST -> "把关键事实显式带入后续步骤，而不是依赖隐式记忆";
            case UNKNOWN -> "补充轨迹标注后重新归类";
        };
    }
}
