package io.github.agenttrace.cli;

import io.github.agenttrace.core.FailureMode;
import io.github.agenttrace.core.Step;
import io.github.agenttrace.core.Task;
import io.github.agenttrace.core.ToolRegistry;
import io.github.agenttrace.core.ToolSpec;
import io.github.agenttrace.core.Trace;
import io.github.agenttrace.diag.FailureClassifier;
import io.github.agenttrace.eval.AgentMetrics;
import io.github.agenttrace.eval.AbExperiment;
import io.github.agenttrace.eval.HarnessCheck;
import io.github.agenttrace.eval.TrajectoryEvaluator;
import io.github.agenttrace.io.Console;
import io.github.agenttrace.io.CorpusLoader;
import io.github.agenttrace.render.HtmlReport;
import io.github.agenttrace.render.TerminalImage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 命令行入口。
 *
 * <p>子命令：
 * <ul>
 *   <li>{@code ab} —— 工具描述方案对照实验</li>
 *   <li>{@code trace} —— 展示单个任务的完整轨迹与归因</li>
 *   <li>{@code harness} —— 评测框架自校验</li>
 *   <li>{@code demo} —— 生成演示用终端记录（可渲染为 PNG）</li>
 * </ul>
 */
public final class Cli {

    private Cli() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h") || args[0].equals("help")) {
            printHelp();
            return;
        }
        String command = args[0];
        Map<String, String> opts = parseOptions(args, 1);

        try {
            switch (command) {
                case "ab" -> cmdAb(opts);
                case "trace" -> cmdTrace(opts);
                case "harness" -> cmdHarness(opts);
                case "demo" -> cmdDemo(opts);
                default -> {
                    System.err.println("未知命令: " + command);
                    printHelp();
                    System.exit(2);
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println("参数错误: " + e.getMessage());
            System.exit(2);
        }
    }

    // ── ab ─────────────────────────────────────────────────────────────
    private static void cmdAb(Map<String, String> opts) throws IOException {
        Path toolsFile = requirePath(opts, "tools");
        Path tasksFile = requirePath(opts, "tasks");
        List<Task> tasks = CorpusLoader.loadTasks(tasksFile);
        List<String> variants = CorpusLoader.loadVariants(toolsFile);

        Map<String, ToolRegistry> registries = new LinkedHashMap<>();
        Map<String, String> descriptions = new LinkedHashMap<>();
        for (String variant : variants) {
            List<ToolSpec> specs = CorpusLoader.loadTools(toolsFile, variant);
            registries.put(variant, new ToolRegistry(specs));
            descriptions.put(variant, describeVariant(specs));
        }

        AbExperiment.Report report = new AbExperiment().run(tasks, registries, descriptions);
        System.out.print(reportText(report, tasks, variants));

        String htmlOut = opts.get("html");
        if (htmlOut != null && !htmlOut.isBlank()) {
            String html = HtmlReport.render("AgentTrace 工具描述对照实验", report, tasks);
            HtmlReport.write(Paths.get(htmlOut), html);
            System.out.println("HTML 报告已写入: " + htmlOut);
        }
    }

    // ── trace ──────────────────────────────────────────────────────────
    private static void cmdTrace(Map<String, String> opts) throws IOException {
        Path toolsFile = requirePath(opts, "tools");
        Path tasksFile = requirePath(opts, "tasks");
        String taskId = requireValue(opts, "task");
        String variant = opts.getOrDefault("variant", "B");

        List<Task> tasks = CorpusLoader.loadTasks(tasksFile);
        Task task = tasks.stream().filter(t -> t.id().equals(taskId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("找不到任务: " + taskId));
        ToolRegistry registry = new ToolRegistry(CorpusLoader.loadTools(toolsFile, variant));

        Trace trace = new io.github.agenttrace.core.SimulatorAgent().run(task, registry);
        FailureClassifier.Attribution attribution = new FailureClassifier().attribute(trace);

        System.out.println();
        System.out.println("任务 " + task.id() + "（描述方案 " + variant + "）");
        System.out.println("─".repeat(96));
        System.out.println("目标: " + task.goal());
        System.out.println("意图关键词: " + String.join(" / ", task.intentKeywords()));
        System.out.println("期望工具: " + String.join(" → ", task.requiredToolSequence()));
        System.out.println("─".repeat(96));
        for (Step step : trace.steps()) {
            String mark = step.failureMode().isFailure() ? "✗" : "✓";
            System.out.printf("%s %s%n", mark, step.describe());
            System.out.printf("    思考: %s%n", step.thought());
            System.out.printf("    观察: %s%n", step.observation());
        }
        System.out.println("─".repeat(96));
        System.out.println("结果: " + (trace.success() ? "成功" : "失败")
                + "   步数: " + trace.stepCount() + "   token: " + trace.totalTokens());
        System.out.println("根因: " + attribution.rootCause().displayName()
                + "  (第 " + attribution.rootCauseStep() + " 步)");
        System.out.println("说明: " + attribution.explanation());
        if (!attribution.symptomSteps().isEmpty()) {
            System.out.println("症状步骤（不是根因）:");
            for (Step symptom : attribution.symptomSteps()) {
                System.out.println("  " + symptom.describe() + " → " + symptom.failureMode().displayName());
            }
        }
        System.out.println("改进方向: " + attribution.rootCause().remedy());
        System.out.println();
    }

    // ── harness ────────────────────────────────────────────────────────
    private static void cmdHarness(Map<String, String> opts) throws IOException {
        System.out.println();
        System.out.println("评测框架自校验");
        System.out.println("─".repeat(96));
        HarnessCheck.Report report = HarnessCheck.run();
        for (HarnessCheck.Result result : report.results()) {
            System.out.printf("%s %-44s %s%n",
                    result.passed() ? "[PASS]" : "[FAIL]",
                    result.name(), result.detail());
        }
        System.out.println("─".repeat(96));

        // 对着真实语料再校验一遍 —— 语料格式出错时指标不会报错，只会把结果算错
        if (opts.containsKey("tools") && opts.containsKey("tasks")) {
            System.out.println();
            System.out.println("语料文件校验");
            System.out.println("─".repeat(96));
            HarnessCheck.Report corpusReport = HarnessCheck.runAgainstCorpus(
                    requirePath(opts, "tools"), requirePath(opts, "tasks"));
            for (HarnessCheck.Result result : corpusReport.results()) {
                System.out.printf("%s %-44s %s%n",
                        result.passed() ? "[PASS]" : "[FAIL]",
                        result.name(), result.detail());
            }
            System.out.println("─".repeat(96));
            report = new HarnessCheck.Report(
                    concat(report.results(), corpusReport.results()));
        }

        System.out.printf("通过 %d / %d%n", report.passedCount(), report.results().size());
        System.out.println();
        if (!report.allPassed()) {
            System.exit(1);
        }
    }

    private static List<HarnessCheck.Result> concat(List<HarnessCheck.Result> a,
                                                    List<HarnessCheck.Result> b) {
        List<HarnessCheck.Result> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    // ── demo ───────────────────────────────────────────────────────────
    private static void cmdDemo(Map<String, String> opts) throws IOException {
        Path toolsFile = requirePath(opts, "tools");
        Path tasksFile = requirePath(opts, "tasks");
        List<Task> tasks = CorpusLoader.loadTasks(tasksFile);
        List<String> variants = CorpusLoader.loadVariants(toolsFile);

        Map<String, ToolRegistry> registries = new LinkedHashMap<>();
        Map<String, String> descriptions = new LinkedHashMap<>();
        for (String variant : variants) {
            List<ToolSpec> specs = CorpusLoader.loadTools(toolsFile, variant);
            registries.put(variant, new ToolRegistry(specs));
            descriptions.put(variant, describeVariant(specs));
        }
        AbExperiment.Report report = new AbExperiment().run(tasks, registries, descriptions);

        List<String> lines = new ArrayList<>();
        lines.add("$ java -jar agenttrace.jar ab --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv");
        lines.addAll(List.of(reportText(report, tasks, variants).split("\n", -1)));
        lines.add("$ java -jar agenttrace.jar harness --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv");
        lines.addAll(List.of(harnessText(toolsFile, tasksFile).split("\n", -1)));

        String png = opts.get("png");
        if (png != null && !png.isBlank()) {
            String title = opts.getOrDefault("title", "AgentTrace — 工具描述对照实验");
            new TerminalImage(title).render(lines, Paths.get(png).toFile());
            System.out.println("终端截图已生成: " + png);
        } else {
            lines.forEach(System.out::println);
        }
    }

    // ── 报告文本 ────────────────────────────────────────────────────────
    private static String reportText(AbExperiment.Report report, List<Task> tasks, List<String> variants) {
        StringBuilder sb = new StringBuilder();
        sb.append('\n');
        sb.append("工具描述方案对照实验\n");
        sb.append("─".repeat(96)).append('\n');
        sb.append(String.format("任务 %d 条 / 描述方案 %d 套 / 工具 %d 个%n",
                tasks.size(), variants.size(), report.variants().isEmpty() ? 0
                        : report.variants().get(0).metrics().taskCount()));
        sb.append('\n');
        sb.append(String.format("%s %10s %12s %12s %10s %10s %12s%n",
                Console.cell("方案", 22), "成功率", "工具选择", "参数准确",
                "平均步数", "平均token", "症状/根因"));
        sb.append("─".repeat(96)).append('\n');
        for (AbExperiment.Variant variant : report.variants()) {
            AgentMetrics m = variant.metrics();
            sb.append(String.format("%s %10s %12s %12s %10s %10s %12s%n",
                    Console.cell(variant.name(), 22),
                    pct(m.successRate()), pct(m.toolSelectionAccuracy()), pct(m.argumentAccuracy()),
                    String.format("%.1f", m.averageSteps()), String.format("%.0f", m.averageTokens()),
                    String.format("%.1f", m.symptomToRootRatio())));
        }
        sb.append("─".repeat(96)).append('\n');

        sb.append("根因分布\n");
        sb.append("─".repeat(96)).append('\n');
        for (AbExperiment.Variant variant : report.variants()) {
            AgentMetrics m = variant.metrics();
            sb.append(String.format("  %s%n", Console.cell(variant.name(), 22)));
            if (m.rootCauseDistribution().isEmpty()) {
                sb.append("    全部成功\n");
            } else {
                m.rootCauseDistribution().forEach((mode, count) ->
                        sb.append(String.format("    %-14s %d%n", mode.displayName(), count)));
            }
        }
        sb.append("─".repeat(96)).append('\n');

        sb.append('\n');
        sb.append("结论\n");
        sb.append("─".repeat(96)).append('\n');
        for (String finding : report.findings()) {
            sb.append("  • ").append(finding).append('\n');
        }
        sb.append('\n');
        sb.append("  最优方案: ").append(report.bestVariant())
                .append("   成功率跨度: ").append(String.format("%.1f%%", report.successRateSpread() * 100));
        sb.append('\n');
        return sb.toString();
    }

    private static String harnessText(Path toolsFile, Path tasksFile) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append('\n');
        sb.append("评测框架自校验\n");
        sb.append("─".repeat(96)).append('\n');
        HarnessCheck.Report report = HarnessCheck.run();
        for (HarnessCheck.Result result : report.results()) {
            sb.append(String.format("%s %-44s %s%n",
                    result.passed() ? "[PASS]" : "[FAIL]", result.name(), result.detail()));
        }
        sb.append("─".repeat(96)).append('\n');
        sb.append('\n');
        sb.append("语料文件校验\n");
        sb.append("─".repeat(96)).append('\n');
        HarnessCheck.Report corpusReport = HarnessCheck.runAgainstCorpus(toolsFile, tasksFile);
        for (HarnessCheck.Result result : corpusReport.results()) {
            sb.append(String.format("%s %-44s %s%n",
                    result.passed() ? "[PASS]" : "[FAIL]", result.name(), result.detail()));
        }
        sb.append("─".repeat(96)).append('\n');
        sb.append(String.format("通过 %d / %d%n",
                report.passedCount() + corpusReport.passedCount(),
                report.results().size() + corpusReport.results().size()));
        sb.append('\n');
        return sb.toString();
    }

    /** 汇总一个描述方案的总字数。 */
    private static String describeVariant(List<ToolSpec> specs) {
        StringBuilder sb = new StringBuilder();
        for (ToolSpec spec : specs) {
            sb.append(spec.fullDescription());
        }
        return sb.toString();
    }

    // ── helpers ─────────────────────────────────────────────────────────
    private static Map<String, String> parseOptions(String[] args, int from) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = from; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                continue;
            }
            String key = arg.substring(2);
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                opts.put(key, args[++i]);
            } else {
                opts.put(key, "true");
            }
        }
        return opts;
    }

    private static Path requirePath(Map<String, String> opts, String key) {
        String value = requireValue(opts, key);
        Path path = Paths.get(value);
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("路径不存在: " + value);
        }
        return path;
    }

    private static String requireValue(Map<String, String> opts, String key) {
        String value = opts.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少必需参数 --" + key);
        }
        return value;
    }

    private static String pct(double value) {
        return String.format("%.1f%%", value * 100);
    }

    private static void printHelp() {
        System.out.println("""
                AgentTrace —— Agent 轨迹诊断与工具调用评测工具

                用法:
                  java -jar agenttrace.jar <命令> [选项]

                命令:
                  ab        工具描述方案对照实验
                  trace     展示单个任务的完整轨迹与根因归因
                  harness   评测框架自校验（验证指标本身可信）
                  demo      生成演示用的终端记录（可渲染为 PNG）

                通用选项:
                  --tools <file>    工具描述语料 TSV（必填）
                  --tasks <file>    任务集 TSV（必填）

                ab 额外选项:
                  --html <file>     把报告写成自包含的 HTML 页面

                trace 额外选项:
                  --task <id>       任务 id（必填）
                  --variant <name>  描述方案，默认 B

                demo 额外选项:
                  --png <file>      把终端记录渲染成 PNG
                  --title <text>    图片窗口标题

                示例:
                  java -jar agenttrace.jar ab --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv
                  java -jar agenttrace.jar trace --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv --task t07
                  java -jar agenttrace.jar harness
                """);
    }
}
