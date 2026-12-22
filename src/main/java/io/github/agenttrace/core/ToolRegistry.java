package io.github.agenttrace.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具表：Agent 能看到的全部工具及其描述。
 *
 * <p>同一个工具在不同描述方案下是<b>不同的对象</b> —— 这正是 A/B 实验的变量：
 * 工具名、参数、行为完全一样，只有描述的写法不同。
 */
public final class ToolRegistry {

    private final Map<String, ToolSpec> tools = new LinkedHashMap<>();

    /** 从列表构建。 */
    public ToolRegistry(List<ToolSpec> specs) {
        for (ToolSpec spec : specs) {
            tools.put(spec.name(), spec);
        }
    }

    /** 工具名列表（按注册顺序）。 */
    public List<String> names() {
        return new ArrayList<>(tools.keySet());
    }

    /** 全部工具描述。 */
    public List<ToolSpec> all() {
        return new ArrayList<>(tools.values());
    }

    /** 取一个工具描述。 */
    public ToolSpec get(String name) {
        return tools.get(name);
    }

    /** 工具是否存在。 */
    public boolean contains(String name) {
        return tools.containsKey(name);
    }

    /** 工具数量。 */
    public int size() {
        return tools.size();
    }
}
