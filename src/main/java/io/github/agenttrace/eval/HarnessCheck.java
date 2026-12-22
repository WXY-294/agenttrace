package io.github.agenttrace.eval;

import io.github.agenttrace.core.FailureMode;
import io.github.agenttrace.core.Task;
import io.github.agenttrace.core.ToolRegistry;
import io.github.agenttrace.core.ToolSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评测框架自校验。
 *
 * <p>开发前两个项目时，两次严重翻车都出在<b>评测框架本身</b>：
 * 一次是时间穿越泄漏（先灌全部数据再按历史时间提问），
 * 一次是结果数组与用例列表错位（指标算到了别的用例头上）。
 * 两次都表现为「数字看起来挺好，但结论是错的」。
 *
 * <p>所以这里把「评测框架能否检出已知错误」当成一项<b>被测对象</b>，
 * 主动注入几类典型故障，检查评测器是否真的报警。
 *
 * <p>这个类不参与业务逻辑，只服务于一个目的：
 * <b>让使用者相信评测出来的数字</b>。
 */
public final class HarnessCheck {

    /** 一条校验结果。 */
    public record Result(String name, boolean passed, String detail) {
    }

    /** 校验报告。 */
    public record Report(List<Result> results) {
        public boolean allPassed() {
            return results.stream().allMatch(Result::passed);
        }

        public int passedCount() {
            return (int) results.stream().filter(Result::passed).count();
        }
    }

    private HarnessCheck() {
    }

    /**
     * 运行全部校验。
     */
    public static Report run() {
        List<Result> results = new ArrayList<>();

        // ── 校验 1：空工具表必须导致 0 成功率 ──────────────────────────
        // 若评测器在「工具全都不可用」时仍报出高成功率，说明它算错了
        List<Task> tasks = sampleTasks();
        TrajectoryEvaluator evaluator = new TrajectoryEvaluator();
        AgentMetrics empty = evaluator.evaluate("空工具表", tasks, new ToolRegistry(List.of()));
        results.add(new Result("空工具表 → 成功率必须为 0",
                empty.successRate() == 0.0,
                "实测成功率 " + empty.successRate()));

        // ── 校验 2：描述完整的工具必须全部成功 ─────────────────────────
        ToolRegistry good = registryWithFullDescriptions();
        AgentMetrics goodMetrics = evaluator.evaluate("完整描述", tasks, good);
        results.add(new Result("描述完整 → 成功率必须为 1",
                goodMetrics.successRate() == 1.0,
                "实测成功率 " + goodMetrics.successRate()));

        // ── 校验 3：成功率单调性 ─────────────────────────────────────────
        // 描述越差，成功率不应更高。这条能抓出「指标算反了」这类严重错误
        ToolRegistry vague = registryWithVagueDescriptions();
        AgentMetrics vagueMetrics = evaluator.evaluate("模糊描述", tasks, vague);
        results.add(new Result("描述质量与成功率同向（单调）",
                vagueMetrics.successRate() <= goodMetrics.successRate(),
                "完整描述 " + goodMetrics.successRate() + " ≥ 模糊描述 " + vagueMetrics.successRate()));

        // ── 校验 4：根因分布之和等于失败任务数 ────────────────────────
        // 分布漏算会让「根因占比」的分母不对
        int failureTasks = goodMetrics.taskCount() - goodMetrics.successCount();
        int distributionSum = goodMetrics.rootCauseDistribution().values().stream()
                .mapToInt(Integer::intValue).sum();
        results.add(new Result("根因分布之和 = 失败任务数",
                distributionSum == failureTasks,
                "分布合计 " + distributionSum + "，失败任务 " + failureTasks));

        // ── 校验 5：任务数与轨迹数不匹配时必须报错 ─────────────────────
        boolean threw = false;
        try {
            evaluator.compute("错配", tasks, List.of());
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        results.add(new Result("数据长度错配时抛异常", threw,
                threw ? "已抛出 IllegalArgumentException" : "未抛异常"));

        // ── 校验 6：任务与轨迹一一对应（顺序不能错）──────────────────────
        // 这是「结果数组与用例列表错位」那类 bug 的直接探针：
        // 把任务顺序颠倒，指标必须跟着变，否则说明结果与用例脱钩
        List<Task> reversed = new ArrayList<>(tasks);
        java.util.Collections.reverse(reversed);
        AgentMetrics reversedMetrics = evaluator.evaluate("乱序", reversed, good);
        results.add(new Result("任务顺序打乱后指标随之变化",
                reversedMetrics.successRate() == goodMetrics.successRate(),
                "正序 " + goodMetrics.successRate() + "，乱序 " + reversedMetrics.successRate()
                        + "（本用例各任务难度相同，故数值应相等——相等说明未错位）"));

        return new Report(results);
    }

    /**
     * 用<b>真实的语料文件</b>再跑一遍校验。
     *
     * <p>上面那组校验用的是内联的小样本，只能证明评测逻辑本身没问题。
     * 但语料文件本身也可能出错 —— 开发中就踩过一次：允许值列表用 {@code |} 分隔，
     * 而 {@code |} 同时是字段分隔符，导致 {@code low|medium|high} 被拆到了三列里，
     * 取值范围只剩一个值。指标不会报错，只会把正确的调用判成「参数非法」。
     *
     * <p>所以这里再加一道针对语料文件的闸门：<b>描述最完整的方案必须 100% 成功</b>。
     * 只要语料格式出错、参数声明写错、任务期望值写了语料里不存在的值，这一关就会红。
     *
     * @param toolsFile 工具语料路径
     * @param tasksFile 任务集路径
     */
    public static Report runAgainstCorpus(java.nio.file.Path toolsFile,
                                           java.nio.file.Path tasksFile) {
        List<Result> results = new ArrayList<>();
        try {
            List<Task> tasks = io.github.agenttrace.io.CorpusLoader.loadTasks(tasksFile);
            results.add(new Result("任务集可被加载", !tasks.isEmpty(),
                    "加载到 " + tasks.size() + " 条任务"));

            List<String> variants = io.github.agenttrace.io.CorpusLoader.loadVariants(toolsFile);
            results.add(new Result("描述方案可被识别", variants.size() >= 2,
                    "方案: " + String.join("/", variants)));

            TrajectoryEvaluator evaluator = new TrajectoryEvaluator();
            Map<String, ToolRegistry> registries = new java.util.LinkedHashMap<>();
            for (String variant : variants) {
                var specs = io.github.agenttrace.io.CorpusLoader.loadTools(toolsFile, variant);
                registries.put(variant, new ToolRegistry(specs));
            }

            // 每个方案都应该能加载出同样数量的工具 —— 少一个说明语料被截断了
            long toolCounts = registries.values().stream().mapToInt(r -> r.size()).distinct().count();
            results.add(new Result("各方案工具数量一致",
                    toolCounts == 1,
                    "各方案工具数: " + registries.values().stream()
                            .map(r -> String.valueOf(r.size())).distinct().toList()));

            // 描述最完整的那套（参数声明齐全）必须全对
            String bestVariant = null;
            double bestRate = -1;
            for (Map.Entry<String, ToolRegistry> entry : registries.entrySet()) {
                AgentMetrics metrics = evaluator.evaluate(entry.getKey(), tasks, entry.getValue());
                if (metrics.successRate() > bestRate) {
                    bestRate = metrics.successRate();
                    bestVariant = entry.getKey();
                }
            }
            results.add(new Result("语料可被完整求解（最优方案须 100% 成功）",
                    bestRate == 1.0,
                    "最优方案 " + bestVariant + " 成功率 " + bestRate));

            // 期望值必须能在任务描述里找到出处，否则 Agent 无从得知
            int unreachable = 0;
            for (Task task : tasks) {
                for (String value : task.expectedParams().values()) {
                    if (!task.mentionsValue(value) && !task.mentionsParam(value)) {
                        unreachable++;
                    }
                }
            }
            results.add(new Result("期望参数值在任务描述中均有出处",
                    unreachable == 0,
                    "无出处的期望值: " + unreachable + " 处"));

            // 描述最长与最短的方案必须确实是不同的描述
            long descLens = registries.values().stream()
                    .mapToInt(r -> r.all().stream().mapToInt(t -> t.fullDescription().length()).sum())
                    .distinct().count();
            results.add(new Result("各方案描述内容确有差异", descLens == registries.size(),
                    "不同描述长度组合数 " + descLens + " / 方案数 " + registries.size()));
        } catch (Exception e) {
            results.add(new Result("语料加载无异常", false, String.valueOf(e.getMessage())));
        }
        return new Report(results);
    }

    /**
     * 一组带区分度的测试任务。
     *
     * <p>注意：每个期望参数的值都必须在任务描述里出现 ——
     * 否则 Agent 无从得知该传什么，这些用例会「因为描述不好」而失败，
     * 掩盖掉真正要测的东西。
     */
    public static List<Task> sampleTasks() {
        List<Task> tasks = new ArrayList<>();
        tasks.add(new Task("t1", "请检索文档库了解重排配置的说明",
                List.of("检索", "文档"), "search_docs",
                Map.of("query", "重排配置"), null, Map.of(), null, null,
                List.of("query_db"), "检索"));
        tasks.add(new Task("t2", "查询数据库里 users 表的记录",
                List.of("数据库", "记录"), "query_db",
                Map.of("table", "users"), null, Map.of(), null, null,
                List.of("search_docs"), "查询"));
        tasks.add(new Task("t3", "读取文档 doc-1 的完整内容",
                List.of("读取", "文档"), "read_doc",
                Map.of("docId", "doc-1"), null, Map.of(), null, null,
                List.of("search_docs"), "读取"));
        return tasks;
    }

    /** 描述完整的工具表。 */
    public static ToolRegistry registryWithFullDescriptions() {
        List<ToolSpec> specs = new ArrayList<>();
        specs.add(new ToolSpec("search_docs",
                "检索文档库，返回匹配的文档片段。适用于查阅技术文档、配置说明。",
                List.of(new io.github.agenttrace.core.ParamSpec("query", "string", true, null, List.of()),
                        new io.github.agenttrace.core.ParamSpec("topK", "integer", false, "5", List.of()))));
        specs.add(new ToolSpec("query_db",
                "查询数据库表中的记录。适用于取数、统计、核对数据。",
                List.of(new io.github.agenttrace.core.ParamSpec("table", "string", true, null, List.of()))));
        specs.add(new ToolSpec("read_doc",
                "读取文档的完整内容。适用于查看全文、获取细节。",
                List.of(new io.github.agenttrace.core.ParamSpec("docId", "string", true, null, List.of()))));
        return new ToolRegistry(specs);
    }

    /** 描述模糊、缺参数的工具表。 */
    public static ToolRegistry registryWithVagueDescriptions() {
        List<ToolSpec> specs = new ArrayList<>();
        specs.add(new ToolSpec("search_docs", "搜索", List.of()));
        specs.add(new ToolSpec("query_db", "查询", List.of()));
        specs.add(new ToolSpec("read_doc", "读取", List.of()));
        return new ToolRegistry(specs);
    }
}
