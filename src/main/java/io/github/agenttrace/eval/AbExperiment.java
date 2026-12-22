package io.github.agenttrace.eval;

import io.github.agenttrace.core.Task;
import io.github.agenttrace.core.ToolRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具描述方案的对照实验。
 *
 * <p>回答的问题是：<b>同样一套工具，描述写法不同，Agent 表现差多少？</b>
 *
 * <p>实验变量只有一个 —— 描述方案。工具名、参数、任务集、Agent 行为全部固定。
 * 因此结果差异只能归因于描述质量。
 */
public final class AbExperiment {

    /** 单个方案的评测结果。 */
    public record Variant(String name, String description, AgentMetrics metrics) {
    }

    /** 完整实验报告。 */
    public record Report(
            List<Variant> variants,
            String bestVariant,
            double successRateSpread,
            List<String> findings) {
    }

    private final TrajectoryEvaluator evaluator = new TrajectoryEvaluator();

    /**
     * 跑一组方案对照。
     *
     * @param tasks     任务集
     * @param registries 各方案的描述
     */
    public Report run(List<Task> tasks, Map<String, ToolRegistry> registries,
                      Map<String, String> descriptions) {
        List<Variant> variants = new ArrayList<>();
        for (Map.Entry<String, ToolRegistry> entry : registries.entrySet()) {
            String name = entry.getKey();
            AgentMetrics metrics = evaluator.evaluate(name, tasks, entry.getValue());
            variants.add(new Variant(name, descriptions.getOrDefault(name, ""), metrics));
        }

        Variant best = variants.stream()
                .max((a, b) -> Double.compare(a.metrics().successRate(), b.metrics().successRate()))
                .orElse(variants.isEmpty() ? null : variants.get(0));

        double max = variants.stream().mapToDouble(v -> v.metrics().successRate()).max().orElse(0);
        double min = variants.stream().mapToDouble(v -> v.metrics().successRate()).min().orElse(0);

        return new Report(variants, best == null ? "-" : best.name(), max - min, findings(variants, best));
    }

    /**
     * 从对照结果里归纳可执行的结论。
     *
     * <p>结论不是「A 差 B 好」，而是「<b>差在哪一环</b>」——
     * 工具选择准确率低说明描述缺意图关键词，参数准确率低说明描述缺参数契约。
     */
    private List<String> findings(List<Variant> variants, Variant best) {
        List<String> findings = new ArrayList<>();
        if (variants.isEmpty()) {
            return findings;
        }

        // 1) 描述质量与工具选择准确率的关系
        List<Variant> bySelection = new ArrayList<>(variants);
        bySelection.sort((a, b) -> Double.compare(
                b.metrics().toolSelectionAccuracy(), a.metrics().toolSelectionAccuracy()));
        if (bySelection.size() >= 2) {
            Variant top = bySelection.get(0);
            Variant bottom = bySelection.get(bySelection.size() - 1);
            findings.add(String.format(
                    "工具选择准确率：%s %.0f%% vs %s %.0f%% —— 描述里是否出现任务的意图关键词，"
                            + "直接决定 Agent 能否认出该用哪个工具",
                    top.name(), top.metrics().toolSelectionAccuracy() * 100,
                    bottom.name(), bottom.metrics().toolSelectionAccuracy() * 100));
        }

        // 2) 描述质量与参数准确率的关系
        List<Variant> byArgument = new ArrayList<>(variants);
        byArgument.sort((a, b) -> Double.compare(
                b.metrics().argumentAccuracy(), a.metrics().argumentAccuracy()));
        if (byArgument.size() >= 2) {
            Variant top = byArgument.get(0);
            Variant bottom = byArgument.get(byArgument.size() - 1);
            findings.add(String.format(
                    "参数准确率：%s %.0f%% vs %s %.0f%% —— 参数有没有类型、默认值与取值范围，"
                            + "决定 Agent 是能填对还是只能瞎猜",
                    top.name(), top.metrics().argumentAccuracy() * 100,
                    bottom.name(), bottom.metrics().argumentAccuracy() * 100));
        }

        // 3) 冗余的代价：篇幅最长但表现未必最好
        Variant longest = variants.stream()
                .max((a, b) -> Integer.compare(a.description().length(), b.description().length()))
                .orElse(null);
        if (longest != null && best != null && !longest.name().equals(best.name())) {
            findings.add(String.format(
                    "描述最长的方案是 %s（%d 字），但最优是 %s —— 篇幅本身不是质量，"
                            + "关键词被无关内容稀释反而会拉低选择准确率",
                    longest.name(), longest.description().length(), best.name()));
        } else if (longest != null && best != null) {
            findings.add(String.format(
                    "描述最长的 %s 同时也是最优（%d 字）—— 有效信息的密度比总长度更重要",
                    longest.name(), longest.description().length()));
        }

        // 4) 失败会连带产生多少症状
        if (best != null && best.metrics().symptomToRootRatio() > 0) {
            findings.add(String.format(
                    "最优方案下平均每 1 个根因伴随 %.1f 个症状步骤 —— "
                            + "只看最后一个失败会严重误判根因",
                    best.metrics().symptomToRootRatio()));
        }

        return findings;
    }
}
