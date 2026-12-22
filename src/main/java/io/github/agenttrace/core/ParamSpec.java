package io.github.agenttrace.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具的参数声明。
 *
 * @param name        参数名
 * @param type        类型描述（string / integer / enum 等）
 * @param required    是否必需
 * @param defaultValue 默认值；为 {@code null} 表示没有默认值
 * @param allowedValues 允许的取值集合；空表示开放取值
 */
public record ParamSpec(
        String name,
        String type,
        boolean required,
        String defaultValue,
        List<String> allowedValues) {

    public ParamSpec {
        allowedValues = allowedValues == null ? List.of() : List.copyOf(allowedValues);
    }

    /** 有默认值 —— Agent 在任务没提到该参数时可以直接用它。 */
    public boolean hasDefault() {
        return defaultValue != null;
    }

    /** 校验取值是否合法。 */
    public boolean accepts(String value) {
        if (allowedValues.isEmpty()) {
            return true;
        }
        return allowedValues.contains(value);
    }
}
