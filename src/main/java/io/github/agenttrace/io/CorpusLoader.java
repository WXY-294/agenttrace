package io.github.agenttrace.io;

import io.github.agenttrace.core.ParamSpec;
import io.github.agenttrace.core.Task;
import io.github.agenttrace.core.ToolSpec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 语料加载器：工具描述方案与任务集。
 *
 * <p>用 TSV 而非 JSON —— 没有解析成本，支持注释，且能直接粘进表格工具编辑。
 */
public final class CorpusLoader {

    private CorpusLoader() {
    }

    /**
     * 加载某个描述方案下的全部工具。
     *
     * @param file      工具语料
     * @param variant   方案名（A / B / C）
     */
    public static List<ToolSpec> loadTools(Path file, String variant) throws IOException {
        List<ToolSpec> specs = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] parts = trimmed.split("\\|", -1);
            if (parts.length < 4) {
                continue;
            }
            if (!parts[0].strip().equalsIgnoreCase(variant)) {
                continue;
            }
            specs.add(new ToolSpec(parts[1].strip(), parts[2].strip(), parseParams(parts[3])));
        }
        return specs;
    }

    /** 语料里有哪些方案。 */
    public static List<String> loadVariants(Path file) throws IOException {
        List<String> variants = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] parts = trimmed.split("\\|", -1);
            if (parts.length >= 4 && !variants.contains(parts[0].strip())) {
                variants.add(parts[0].strip());
            }
        }
        return variants;
    }

    /** 解析参数声明。 */
    static List<ParamSpec> parseParams(String spec) {
        List<ParamSpec> params = new ArrayList<>();
        if (spec == null || spec.isBlank() || "-".equals(spec.strip())) {
            return params;
        }
        for (String item : spec.split(";")) {
            String trimmed = item.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] f = trimmed.split(":", -1);
            String name = f.length > 0 ? f[0].strip() : "";
            String type = f.length > 1 ? f[1].strip() : "string";
            boolean required = f.length > 2 && f[2].strip().equals("必填");
            String defaultValue = f.length > 3 && !"-".equals(f[3].strip()) ? f[3].strip() : null;
            List<String> allowed = new ArrayList<>();
            if (f.length > 4 && !"-".equals(f[4].strip())) {
                for (String v : f[4].split(",")) {
                    allowed.add(v.strip());
                }
            }
            params.add(new ParamSpec(name, type, required, defaultValue, allowed));
        }
        return params;
    }

    /**
     * 加载任务集。
     */
    public static List<Task> loadTasks(Path file) throws IOException {
        List<Task> tasks = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] parts = trimmed.split("\\|", -1);
            if (parts.length < 11) {
                continue;
            }
            tasks.add(new Task(
                    parts[0].strip(),
                    parts[1].strip(),
                    splitList(parts[2]),
                    parts[3].strip(),
                    parseMap(parts[4]),
                    dash(parts[5]),
                    parseMap(parts[6]),
                    dash(parts[7]),
                    dash(parts[8]),
                    splitList(parts[9]),
                    parts[10].strip()));
        }
        return tasks;
    }

    private static String dash(String value) {
        String v = value.strip();
        return "-".equals(v) || v.isEmpty() ? null : v;
    }

    private static List<String> splitList(String value) {
        List<String> result = new ArrayList<>();
        String v = value.strip();
        if (v.isEmpty() || "-".equals(v)) {
            return result;
        }
        for (String item : v.split(";")) {
            String t = item.strip();
            if (!t.isEmpty()) {
                result.add(t);
            }
        }
        return result;
    }

    private static Map<String, String> parseMap(String value) {
        Map<String, String> result = new LinkedHashMap<>();
        String v = value.strip();
        if (v.isEmpty() || "-".equals(v)) {
            return result;
        }
        for (String item : v.split(";")) {
            int eq = item.indexOf('=');
            if (eq > 0) {
                result.put(item.substring(0, eq).strip(), item.substring(eq + 1).strip());
            }
        }
        return result;
    }
}
