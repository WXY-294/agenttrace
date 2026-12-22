package io.github.agenttrace.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 工具描述。
 *
 * <p>这是本项目的核心对象 —— <b>Agent 能不能用好一个工具，取决于描述怎么写</b>。
 * 同一个任务，换一套工具描述，成功率可能差出一大截。
 *
 * <p>描述里真正影响行为的有三样东西：
 * <ol>
 *   <li><b>意图关键词</b>：任务描述里出现的词，工具描述里也出现，Agent 才认得出该用哪个工具</li>
 *   <li><b>参数声明</b>：有哪些参数、什么类型</li>
 *   <li><b>默认值</b>：任务没提到某个必需参数时，有没有可用的兜底</li>
 * </ol>
 */
public record ToolSpec(
        String name,
        String description,
        List<ParamSpec> params) {

    public ToolSpec {
        params = params == null ? List.of() : List.copyOf(params);
    }

    /** 按名字找参数声明。 */
    public ParamSpec param(String paramName) {
        for (ParamSpec spec : params) {
            if (spec.name().equals(paramName)) {
                return spec;
            }
        }
        return null;
    }

    /** 必需参数列表。 */
    public List<String> requiredParams() {
        List<String> result = new ArrayList<>();
        for (ParamSpec spec : params) {
            if (spec.required()) {
                result.add(spec.name());
            }
        }
        return result;
    }

    /** 描述全文（含参数声明），用于 Agent 侧「阅读工具说明」。 */
    public String fullDescription() {
        StringBuilder sb = new StringBuilder(description);
        if (!params.isEmpty()) {
            sb.append(" 参数：");
            List<String> parts = new ArrayList<>();
            for (ParamSpec spec : params) {
                StringBuilder part = new StringBuilder(spec.name());
                part.append('(').append(spec.type()).append(')');
                if (spec.required()) {
                    part.append(" 必填");
                }
                if (spec.hasDefault()) {
                    part.append(" 默认值 ").append(spec.defaultValue());
                }
                if (!spec.allowedValues().isEmpty()) {
                    part.append(" 取值范围 ").append(String.join("/", spec.allowedValues()));
                }
                parts.add(part.toString());
            }
            sb.append(String.join("；", parts));
        }
        return sb.toString();
    }
}
