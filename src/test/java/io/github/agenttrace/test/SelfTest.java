package io.github.agenttrace.test;

import io.github.agenttrace.core.FailureMode;
import io.github.agenttrace.core.ParamSpec;
import io.github.agenttrace.core.Step;
import io.github.agenttrace.core.Task;
import io.github.agenttrace.core.ToolRegistry;
import io.github.agenttrace.core.ToolSpec;
import io.github.agenttrace.core.Trace;
import io.github.agenttrace.diag.FailureClassifier;
import io.github.agenttrace.eval.AgentMetrics;
import io.github.agenttrace.eval.HarnessCheck;
import io.github.agenttrace.eval.TrajectoryEvaluator;
import io.github.agenttrace.io.Console;
import io.github.agenttrace.io.CorpusLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 自测套件。
 *
 * <p>不引入测试框架 —— 从克隆到运行只有一步。
 */
public final class SelfTest {

    private static int passed = 0;
    private static int failed = 0;
    private static final List<String> FAILURES = new ArrayList<>();

    public static void main(String[] args) {
        System.out.println("AgentTrace 自测");
        System.out.println("=".repeat(70));

        testFailureMode();
        testParamSpec();
        testToolSpec();
        testSimulatorBasics();
        testSimulatorFailureModes();
        testRootCauseAttribution();
        testEvaluator();
        testHarnessCheck();
        testCorpusChecks();
        testConsoleWidth();

        System.out.println("=".repeat(70));
        System.out.printf("通过 %d 项，失败 %d 项%n", passed, failed);
        if (failed > 0) {
            System.out.println();
            FAILURES.forEach(f -> System.out.println("  [FAIL] " + f));
            System.exit(1);
        }
        System.out.println("全部通过");
    }

    // ── 失败模式 ────────────────────────────────────────────────────────
    private static void testFailureMode() {
        check("NONE 不是失败", !FailureMode.NONE.isFailure());
        check("UNKNOWN 是失败", FailureMode.UNKNOWN.isFailure());
        check("可自愈模式判定正确",
                FailureMode.OBSERVATION_IGNORED.isRecoverable()
                        && !FailureMode.ARGUMENT_MISSING.isRecoverable());
        check("每种失败都有中文名与改进方向",
                java.util.Arrays.stream(FailureMode.values())
                        .allMatch(m -> !m.displayName().isBlank() && !m.remedy().isBlank()));
    }

    // ── 参数声明 ────────────────────────────────────────────────────────
    private static void testParamSpec() {
        ParamSpec withDefault = new ParamSpec("topK", "integer", false, "5", List.of());
        check("默认值可识别", withDefault.hasDefault());
        check("开放取值时接受任意值", withDefault.accepts("abc"));

        ParamSpec enumerated = new ParamSpec("priority", "string", true, null, List.of("low", "high"));
        check("枚举值在范围内", enumerated.accepts("low"));
        check("枚举值超范围被拒", !enumerated.accepts("urgent"));
        check("无默认值时 hasDefault 为 false",
                !new ParamSpec("x", "string", true, null, List.of()).hasDefault());
    }

    // ── 工具描述 ────────────────────────────────────────────────────────
    private static void testToolSpec() {
        ToolSpec spec = new ToolSpec("search_docs", "在文档库中检索文档内容",
                List.of(new ParamSpec("query", "string", true, null, List.of()),
                        new ParamSpec("topK", "integer", false, "5", List.of())));
        check("按名取参数", spec.param("query") != null);
        check("不存在的参数返回 null", spec.param("missing") == null);
        check("必填参数列表正确", spec.requiredParams().equals(List.of("query")));
        check("完整描述含参数信息", spec.fullDescription().contains("query"));
    }

    // ── 模拟器基本行为 ──────────────────────────────────────────────────
    private static void testSimulatorBasics() {
        Task task = new Task("t1", "请检索文档库了解重排配置的说明",
                List.of("检索", "文档"), "search_docs",
                Map.of("query", "重排配置"), null, Map.of(), null, null,
                List.of("query_db"), "检索");
        ToolRegistry good = registry(List.of(
                new ToolSpec("search_docs", "在文档库中检索文档内容",
                        List.of(new ParamSpec("query", "string", true, null, List.of()))),
                new ToolSpec("query_db", "在数据库中查询表记录",
                        List.of(new ParamSpec("table", "string", true, null, List.of())))));

        Trace trace = new io.github.agenttrace.core.SimulatorAgent().run(task, good);
        check("描述完整时任务成功", trace.success());
        check("调用了正确的工具", trace.steps().get(0).toolName().equals("search_docs"));
        check("参数正确填入",
                trace.steps().get(0).arguments().get("query").equals("重排配置"));

        // 描述里没有参数声明 → Agent 不知道要传什么
        ToolRegistry vague = registry(List.of(
                new ToolSpec("search_docs", "检索文档", List.of()),
                new ToolSpec("query_db", "查询数据库", List.of())));
        Trace vagueTrace = new io.github.agenttrace.core.SimulatorAgent().run(task, vague);
        check("描述缺参数声明时参数缺失",
                vagueTrace.steps().get(0).failureMode() == FailureMode.ARGUMENT_MISSING);
        check("参数缺失后任务失败", !vagueTrace.success());
        check("失败后有重试步骤", vagueTrace.stepCount() > 2);
    }

    // ── 模拟器的失败模式 ────────────────────────────────────────────────
    private static void testSimulatorFailureModes() {
        // 工具选错：干扰工具的描述命中更多关键词
        Task ambiguous = new Task("t2", "查询数据库里 users 表的记录",
                List.of("查询", "数据库", "记录"), "query_db",
                Map.of("table", "users"), null, Map.of(), null, null,
                List.of("search_docs"), "查询");
        ToolRegistry diluted = registry(List.of(
                new ToolSpec("search_docs", "查询数据库也可以检索文档与记录",
                        List.of(new ParamSpec("query", "string", true, null, List.of()))),
                new ToolSpec("query_db", "在数据库中查询表记录",
                        List.of(new ParamSpec("table", "string", true, null, List.of())))));
        Trace wrong = new io.github.agenttrace.core.SimulatorAgent().run(ambiguous, diluted);
        check("关键词被稀释时选错工具",
                wrong.steps().get(0).failureMode() == FailureMode.TOOL_MISSELECTED);

        // 参数取值非法：描述里声明了取值范围，Agent 填了范围外的值
        Task badValue = new Task("t3", "创建一个标题为登录失败优先级为 urgent 的工单",
                List.of("创建", "工单"), "create_ticket",
                Map.of("title", "登录失败", "priority", "urgent"), null, Map.of(), null, null,
                List.of("send_email"), "工单");
        ToolRegistry enumerated = registry(List.of(
                new ToolSpec("create_ticket", "创建一个工单",
                        List.of(new ParamSpec("title", "string", true, null, List.of()),
                                new ParamSpec("priority", "string", true, null,
                                        List.of("low", "medium", "high"))))));
        Trace invalid = new io.github.agenttrace.core.SimulatorAgent().run(badValue, enumerated);
        check("取值超出范围判定为参数非法",
                invalid.steps().get(0).failureMode() == FailureMode.ARGUMENT_INVALID);

        // 工具缺失
        ToolRegistry empty = new ToolRegistry(List.of());
        Trace missing = new io.github.agenttrace.core.SimulatorAgent().run(badValue, empty);
        check("工具不在工具表中判定为工具缺失",
                missing.steps().get(0).failureMode() == FailureMode.TOOL_UNAVAILABLE);
    }

    // ── 根因归因 ────────────────────────────────────────────────────────
    private static void testRootCauseAttribution() {
        FailureClassifier classifier = new FailureClassifier();

        // 手工构造一条轨迹：第 0 步参数缺失，后面重试 + 循环 + 提前结束
        List<Step> steps = List.of(
                new Step(0, "调用", "search_docs", Map.of(), "缺少必填参数", false,
                        FailureMode.ARGUMENT_MISSING),
                new Step(1, "重试", "search_docs", Map.of(), "缺少必填参数", false,
                        FailureMode.ARGUMENT_MISSING),
                new Step(2, "再试", "search_docs", Map.of(), "没有新进展", false,
                        FailureMode.LOOP),
                new Step(3, "放弃", null, Map.of(), "无法完成任务", true,
                        FailureMode.EARLY_STOP));
        Trace trace = new Trace("t", "目标", steps, false, 100);

        var attribution = classifier.attribute(trace);
        check("根因是最早的未自愈失败", attribution.rootCause() == FailureMode.ARGUMENT_MISSING);
        check("根因步骤定位到第 0 步", attribution.rootCauseStep() == 0);
        check("后续失败被归为症状", attribution.symptomSteps().size() == 3);
        check("归因说明包含步骤号", attribution.explanation().contains("0"));

        // 全部失败都被自愈 → 根因是提前宣告完成
        List<Step> healed = List.of(
                new Step(0, "调用", "search_docs", Map.of(), "失败", false,
                        FailureMode.ARGUMENT_INVALID),
                new Step(1, "改用别的参数", "search_docs", Map.of("query", "x"), "成功", false,
                        FailureMode.NONE),
                new Step(2, "结束", null, Map.of(), "声明完成", true, FailureMode.EARLY_STOP));
        var healedAttr = classifier.attribute(new Trace("t2", "目标", healed, false, 50));
        check("失败被自愈后根因转为提前宣告完成",
                healedAttr.rootCause() == FailureMode.EARLY_STOP);

        // 成功轨迹
        List<Step> ok = List.of(
                new Step(0, "调用", "search_docs", Map.of("query", "x"), "成功", false,
                        FailureMode.NONE),
                new Step(1, "结束", null, Map.of(), "声明完成", true, FailureMode.NONE));
        var okAttr = classifier.attribute(new Trace("t3", "目标", ok, true, 20));
        check("成功轨迹归因为 NONE", okAttr.success() && okAttr.rootCause() == FailureMode.NONE);
    }

    // ── 评测器 ──────────────────────────────────────────────────────────
    private static void testEvaluator() {
        TrajectoryEvaluator evaluator = new TrajectoryEvaluator();
        List<Task> tasks = HarnessCheck.sampleTasks();
        ToolRegistry good = HarnessCheck.registryWithFullDescriptions();
        AgentMetrics metrics = evaluator.evaluate("完整描述", tasks, good);
        check("全部成功时成功率为 1", metrics.successRate() == 1.0);
        check("全部成功时根因分布为空", metrics.rootCauseDistribution().isEmpty());
        check("工具选择准确率为 1", metrics.toolSelectionAccuracy() == 1.0);
        check("参数准确率为 1", metrics.argumentAccuracy() == 1.0);

        // 数据长度错配必须抛异常
        boolean threw = false;
        try {
            evaluator.compute("错配", tasks, List.of());
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("任务与轨迹数量错配时抛异常", threw);
    }

    // ── 评测框架自校验 ──────────────────────────────────────────────────
    private static void testHarnessCheck() {
        HarnessCheck.Report report = HarnessCheck.run();
        check("内联样本自校验全部通过", report.allPassed());
        check("自校验项数不少于 6", report.results().size() >= 6);
    }

    // ── 语料校验 ────────────────────────────────────────────────────────
    private static void testCorpusChecks() {
        Path tools = Paths.get("corpus/tools.tsv");
        Path tasks = Paths.get("corpus/tasks.tsv");
        if (!Files.exists(tools) || !Files.exists(tasks)) {
            check("语料文件存在", false);
            return;
        }
        check("语料文件存在", true);
        try {
            HarnessCheck.Report report = HarnessCheck.runAgainstCorpus(tools, tasks);
            check("真实语料自校验全部通过", report.allPassed());
            for (HarnessCheck.Result result : report.results()) {
                if (!result.passed()) {
                    System.out.println("      " + result.name() + " → " + result.detail());
                }
            }
            // 参数解析：允许值用逗号分隔，不能与字段分隔符冲突
            var specs = CorpusLoader.loadTools(tools, "B");
            var createTicket = specs.stream()
                    .filter(s -> s.name().equals("create_ticket")).findFirst().orElseThrow();
            var priority = createTicket.param("priority");
            check("枚举参数解析出全部取值",
                    priority != null && priority.allowedValues().size() == 3);
            check("枚举参数默认值正确",
                    priority != null && "medium".equals(priority.defaultValue()));
            check("可选参数不计入必填",
                    !createTicket.requiredParams().contains("priority"));

            var loadedTasks = CorpusLoader.loadTasks(tasks);
            check("任务集加载数量正确", loadedTasks.size() == 12);
            check("多步任务被正确识别",
                    loadedTasks.stream().anyMatch(Task::isMultiStep));
            check("后续工具的参数独立于首步",
                    loadedTasks.stream().filter(Task::isMultiStep)
                            .allMatch(t -> !t.followUpParams().isEmpty()));
        } catch (Exception e) {
            check("语料加载无异常: " + e.getMessage(), false);
        }
    }

    // ── CJK 对齐 ────────────────────────────────────────────────────────
    private static void testConsoleWidth() {
        check("ASCII 宽度等于字符数", Console.displayWidth("abc") == 3);
        check("中文按双列计算", Console.displayWidth("中文") == 4);
        check("中英混排宽度正确", Console.displayWidth("重排RAG") == 4 + 3);
        check("右侧补齐到目标宽度", Console.displayWidth(Console.padRight("方案", 10)) == 10);
        check("单元格对齐到固定列宽", Console.displayWidth(Console.cell("混合召回 (RRF)", 24)) == 24);
        check("超宽文本截断不超宽",
                Console.displayWidth(Console.truncate("这是一段很长的中文文本内容", 10)) <= 10);
    }

    // ── 辅助 ────────────────────────────────────────────────────────────
    private static ToolRegistry registry(List<ToolSpec> specs) {
        return new ToolRegistry(specs);
    }

    private static void check(String name, boolean condition) {
        if (condition) {
            passed++;
            System.out.printf("  [PASS] %s%n", name);
        } else {
            failed++;
            FAILURES.add(name);
            System.out.printf("  [FAIL] %s%n", name);
        }
    }
}
