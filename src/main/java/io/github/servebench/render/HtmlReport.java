package io.github.servebench.render;

import io.github.servebench.cost.CostModel;
import io.github.servebench.eval.AbExperiment;
import io.github.servebench.metrics.ServeMetrics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * HTML 报告生成器。
 *
 * <p>完全自包含（内联 CSS，无外部资源、无 JavaScript），可直接发布为静态站点。
 */
public final class HtmlReport {

    private HtmlReport() {
    }

    /**
     * 生成报告。
     */
    public static String render(String title, AbExperiment.Report report, CostModel costModel) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n");
        sb.append("<meta charset=\"UTF-8\">\n");
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n");
        sb.append("<title>").append(escape(title)).append("</title>\n");
        sb.append("<style>\n").append(css()).append("</style>\n");
        sb.append("</head>\n<body>\n");

        sb.append("<header class=\"hero\">\n");
        sb.append("  <div class=\"badge\">ServeBench</div>\n");
        sb.append("  <h1>").append(escape(title)).append("</h1>\n");
        sb.append("  <p class=\"subtitle\">同一份负载、同一套硬件，换个调度策略能省多少</p>\n");
        sb.append("</header>\n<main>\n");

        sb.append("<section class=\"card\">\n  <h2>硬件与成本口径</h2>\n  <div class=\"meta-grid\">\n");
        sb.append("    <div class=\"meta-item\">GPU：").append(escape(costModel.spec().name()))
                .append("</div>\n");
        sb.append("    <div class=\"meta-item\">单价：$")
                .append(String.format("%.2f", costModel.spec().pricePerHourUsd()))
                .append(" / 小时</div>\n");
        sb.append("    <div class=\"meta-item\">成本口径：GPU 占用时间 × 单价</div>\n");
        sb.append("    <div class=\"meta-item\">负载：固定种子生成，完全可复现</div>\n");
        sb.append("  </div>\n</section>\n");

        for (AbExperiment.WorkloadComparison comparison : report.comparisons()) {
            sb.append("<section class=\"card\">\n  <h2>负载：").append(escape(comparison.workload()))
                    .append("</h2>\n");
            sb.append("  <table>\n    <thead>\n      <tr>");
            sb.append("<th>调度策略</th><th>吞吐 tok/s</th><th>TTFT P99</th><th>E2E P99</th>");
            sb.append("<th>显存峰值</th><th>前缀命中率</th><th>每百万 token</th></tr>\n    </thead>\n    <tbody>\n");
            double bestThroughput = comparison.cells().stream()
                    .mapToDouble(c -> c.metrics().throughputTokensPerSec()).max().orElse(0);
            double bestP99 = comparison.cells().stream()
                    .mapToDouble(c -> c.metrics().e2eP99()).min().orElse(Double.MAX_VALUE);
            for (AbExperiment.Cell cell : comparison.cells()) {
                ServeMetrics m = cell.metrics();
                sb.append("      <tr>");
                sb.append("<td class=\"label\">").append(escape(cell.policy().displayName()))
                        .append("</td>");
                sb.append(num(m.throughputTokensPerSec(), bestThroughput));
                sb.append(num(m.ttftP99(), bestP99, true));
                sb.append(num(m.e2eP99(), bestP99, true));
                sb.append("<td class=\"num\">")
                        .append(String.format("%.0f%%", m.peakMemoryRatio() * 100)).append("</td>");
                sb.append("<td class=\"num\">")
                        .append(String.format("%.0f%%", m.cacheHitRate() * 100)).append("</td>");
                sb.append("<td class=\"num\">$")
                        .append(String.format("%.3f", cell.costPerMillionTokens())).append("</td>");
                sb.append("</tr>\n");
            }
            sb.append("    </tbody>\n  </table>\n</section>\n");
        }

        sb.append("<section class=\"card\">\n  <h2>结论</h2>\n  <ul class=\"findings\">\n");
        for (String finding : report.findings()) {
            sb.append("    <li>").append(escape(finding)).append("</li>\n");
        }
        sb.append("  </ul>\n</section>\n");

        sb.append("</main>\n");
        sb.append("<footer>\n  <p>由 <strong>ServeBench</strong> 生成</p>\n</footer>\n");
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

    private static String num(double value, double best) {
        return num(value, best, false);
    }

    private static String num(double value, double best, boolean lowerIsBetter) {
        boolean isBest = lowerIsBetter
                ? value <= best + 1e-9
                : value >= best - 1e-9;
        String cls = isBest ? "num good" : "num";
        return "<td class=\"" + cls + "\">" + String.format("%.1f", value) + "</td>";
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
                  --bg:#0d1117; --surface:#161b22; --border:#30363d;
                  --text:#e6edf3; --muted:#8b949e; --accent:#58a6ff; --good:#3fb950;
                }
                * { box-sizing:border-box; }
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
                .meta-grid { display:flex; flex-wrap:wrap; gap:10px; }
                .meta-item { background:#0d1117; border:1px solid var(--border); border-radius:6px;
                  padding:6px 12px; font-size:13px; color:var(--muted); }
                table { width:100%; border-collapse:collapse; font-size:14px; }
                th,td { padding:9px 12px; text-align:right; border-bottom:1px solid var(--border); }
                th { color:var(--muted); font-weight:600; font-size:13px; }
                th:first-child,td:first-child { text-align:left; }
                tbody tr:last-child td { border-bottom:none; }
                td.num { font-variant-numeric:tabular-nums;
                  font-family:ui-monospace,"SF Mono",Menlo,Consolas,monospace; }
                td.good { color:var(--good); font-weight:600; }
                td.label { font-weight:600; }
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
