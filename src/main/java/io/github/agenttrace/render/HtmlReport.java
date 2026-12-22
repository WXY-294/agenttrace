package io.github.agenttrace.render;

import io.github.agenttrace.core.FailureMode;
import io.github.agenttrace.core.Task;
import io.github.agenttrace.eval.AgentMetrics;
import io.github.agenttrace.eval.AbExperiment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * HTML 报告生成器。
 *
 * <p>完全自包含（内联 CSS，无外部资源、无 JavaScript），
 * 可直接作为静态站点发布，也可离线打开。
 */
public final class HtmlReport {

    private HtmlReport() {
    }

    /**
     * 生成报告。
     */
    public static String render(String title, AbExperiment.Report report, List<Task> tasks) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n");
        sb.append("<meta charset=\"UTF-8\">\n");
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n");
        sb.append("<title>").append(escape(title)).append("</title>\n");
        sb.append("<style>\n").append(css()).append("</style>\n");
        sb.append("</head>\n<body>\n");

        sb.append("<header class=\"hero\">\n");
        sb.append("  <div class=\"badge\">AgentTrace</div>\n");
        sb.append("  <h1>").append(escape(title)).append("</h1>\n");
        sb.append("  <p class=\"subtitle\">工具描述质量如何决定 Agent 表现 —— 一次可复现的对照实验</p>\n");
        sb.append("</header>\n<main>\n");

        sb.append("<section class=\"card\">\n  <h2>对照实验结果</h2>\n");
        sb.append("  <table>\n    <thead>\n      <tr>");
        sb.append("<th>方案</th><th>成功率</th><th>工具选择准确率</th><th>参数准确率</th>");
        sb.append("<th>平均步数</th><th>平均 token</th><th>症状/根因</th></tr>\n    </thead>\n    <tbody>\n");
        double bestSuccess = report.variants().stream()
                .mapToDouble(v -> v.metrics().successRate()).max().orElse(0);
        for (AbExperiment.Variant variant : report.variants()) {
            AgentMetrics m = variant.metrics();
            sb.append("      <tr>");
            sb.append("<td class=\"label\">").append(escape(variant.name())).append("</td>");
            sb.append(cell(m.successRate(), bestSuccess));
            sb.append(cell(m.toolSelectionAccuracy(), 1));
            sb.append(cell(m.argumentAccuracy(), 1));
            sb.append("<td class=\"num\">").append(String.format("%.1f", m.averageSteps())).append("</td>");
            sb.append("<td class=\"num\">").append(String.format("%.0f", m.averageTokens())).append("</td>");
            sb.append("<td class=\"num\">").append(String.format("%.1f", m.symptomToRootRatio())).append("</td>");
            sb.append("</tr>\n");
        }
        sb.append("    </tbody>\n  </table>\n");
        sb.append("  <p class=\"note\">三套方案的工具名、参数与行为完全相同，唯一变量是描述的写法。"
                + "成功率跨度 ").append(String.format("%.1f%%", report.successRateSpread() * 100))
                .append("。</p>\n</section>\n");

        // 根因分布
        sb.append("<section class=\"card\">\n  <h2>根因分布</h2>\n");
        for (AbExperiment.Variant variant : report.variants()) {
            AgentMetrics m = variant.metrics();
            sb.append("  <h3>").append(escape(variant.name())).append("</h3>\n");
            if (m.rootCauseDistribution().isEmpty()) {
                sb.append("  <p class=\"note\">全部任务成功，无失败根因。</p>\n");
                continue;
            }
            sb.append("  <table>\n    <thead>\n      <tr><th>根因</th><th>数量</th><th>改进方向</th></tr>\n    </thead>\n    <tbody>\n");
            for (Map.Entry<FailureMode, Integer> entry : m.rootCauseDistribution().entrySet()) {
                sb.append("      <tr><td class=\"label\">").append(entry.getKey().displayName()).append("</td>");
                sb.append("<td class=\"num\">").append(entry.getValue()).append("</td>");
                sb.append("<td class=\"remedy\">").append(escape(entry.getKey().remedy())).append("</td></tr>\n");
            }
            sb.append("    </tbody>\n  </table>\n");
        }
        sb.append("</section>\n");

        // 结论
        sb.append("<section class=\"card\">\n  <h2>结论</h2>\n  <ul class=\"findings\">\n");
        for (String finding : report.findings()) {
            sb.append("    <li>").append(escape(finding)).append("</li>\n");
        }
        sb.append("  </ul>\n  <p class=\"note\">最优方案：<strong>").append(escape(report.bestVariant()))
                .append("</strong></p>\n</section>\n");

        sb.append("</main>\n");
        sb.append("<footer>\n  <p>由 <strong>AgentTrace</strong> 生成</p>\n</footer>\n");
        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    /** 写入文件。 */
    public static void write(Path path, String html) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, html, StandardCharsets.UTF_8);
    }

    private static String cell(double value, double best) {
        String cls = value >= best - 1e-9 ? "num good" : "num";
        return "<td class=\"" + cls + "\">" + String.format("%.3f", value) + "</td>";
    }

    private static String escape(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String css() {
        return """
                :root {
                  --bg: #0d1117; --surface: #161b22; --border: #30363d;
                  --text: #e6edf3; --muted: #8b949e; --accent: #58a6ff; --good: #3fb950;
                }
                * { box-sizing: border-box; }
                body { margin:0; background:var(--bg); color:var(--text);
                  font-family:-apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif;
                  line-height:1.65; }
                .hero { padding:48px 32px 36px; border-bottom:1px solid var(--border);
                  background:linear-gradient(180deg,#161b22 0%,#0d1117 100%); }
                .badge { display:inline-block; padding:3px 12px; border:1px solid var(--border);
                  border-radius:999px; font-size:13px; color:var(--accent); margin-bottom:14px; }
                .hero h1 { margin:0 0 8px; font-size:30px; }
                .subtitle { margin:0; color:var(--muted); font-size:15px; }
                main { max-width:1080px; margin:0 auto; padding:28px 32px 56px; }
                .card { background:var(--surface); border:1px solid var(--border);
                  border-radius:10px; padding:22px 24px; margin-bottom:22px; }
                .card h2 { margin:0 0 16px; font-size:18px; }
                .card h3 { margin:20px 0 10px; font-size:15px; color:var(--muted); }
                table { width:100%; border-collapse:collapse; font-size:14px; }
                th,td { padding:9px 12px; text-align:right; border-bottom:1px solid var(--border); }
                th { color:var(--muted); font-weight:600; font-size:13px; }
                th:first-child,td:first-child { text-align:left; }
                tbody tr:last-child td { border-bottom:none; }
                td.num { font-variant-numeric:tabular-nums;
                  font-family:ui-monospace,"SF Mono",Menlo,Consolas,monospace; }
                td.good { color:var(--good); font-weight:600; }
                td.label { font-weight:600; }
                td.remedy { text-align:left; color:var(--muted); font-size:13px; }
                .note { margin:14px 0 0; font-size:13px; color:var(--muted); }
                .findings { margin:0; padding-left:22px; }
                .findings li { margin-bottom:10px; }
                footer { border-top:1px solid var(--border); padding:22px 32px;
                  text-align:center; color:var(--muted); font-size:13px; }
                footer strong { color:var(--accent); }
                @media (max-width:720px){ main{padding:20px 16px 40px} .hero{padding:34px 18px 26px}
                  .hero h1{font-size:23px} table{font-size:12px} th,td{padding:8px 6px} }
                """;
    }
}
