package io.github.servebench.cli;

import io.github.servebench.core.Request;
import io.github.servebench.core.SchedulerPolicy;
import io.github.servebench.core.ServerSimulator;
import io.github.servebench.cost.CostModel;
import io.github.servebench.eval.AbExperiment;
import io.github.servebench.eval.HarnessCheck;
import io.github.servebench.eval.WorkloadGenerator;
import io.github.servebench.io.Console;
import io.github.servebench.metrics.ServeMetrics;
import io.github.servebench.render.HtmlReport;
import io.github.servebench.render.TerminalImage;

import java.io.IOException;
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
 *   <li>{@code ab} —— 调度策略 × 负载 的对照实验</li>
 *   <li>{@code trace} —— 单个请求的完整生命周期（到达 → 排队 → prefill → decode → 完成）</li>
 *   <li>{@code harness} —— 仿真器与指标的自校验</li>
 *   <li>{@code demo} —— 生成演示用的终端记录（可渲染为 PNG）</li>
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
                case "harness" -> cmdHarness();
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
        List<WorkloadGenerator.Workload> workloads = WorkloadGenerator.standardWorkloads();
        ServerSimulator.Config baseConfig = ServerSimulator.Config.defaults(
                SchedulerPolicy.CONTINUOUS_BATCH);
        CostModel costModel = new CostModel(pickGpu(opts));

        AbExperiment.Report report = new AbExperiment(costModel).run(workloads, baseConfig);
        System.out.print(reportText(report, costModel));

        String htmlOut = opts.get("html");
        if (htmlOut != null && !htmlOut.isBlank()) {
            String html = HtmlReport.render("ServeBench 调度策略对照实验", report, costModel);
            HtmlReport.write(Paths.get(htmlOut), html);
            System.out.println("HTML 报告已写入: " + htmlOut);
        }
    }

    // ── trace ──────────────────────────────────────────────────────────
    private static void cmdTrace(Map<String, String> opts) throws IOException {
        WorkloadGenerator.Workload workload = WorkloadGenerator.standardWorkloads().get(0);
        SchedulerPolicy policy = SchedulerPolicy.valueOf(
                opts.getOrDefault("policy", "CONTINUOUS_BATCH").toUpperCase());
        ServerSimulator.Config config = ServerSimulator.Config.defaults(policy);

        // 追踪一条请求：先看看它在混合负载里的完整生命周期
        WorkloadGenerator.Workload mixed = WorkloadGenerator.standardWorkloads().get(4);
        List<Request> requests = WorkloadGenerator.generate(mixed);
        Request target = requests.get(Integer.parseInt(opts.getOrDefault("index", "3")));

        System.out.println();
        System.out.println("单请求生命周期（负载「" + mixed.name() + "」，策略 " + policy.displayName() + "）");
        System.out.println("─".repeat(96));
        System.out.println("请求: " + target.describe() + "  到达时刻 " + target.arrivalMs() + "ms");
        System.out.println("共享前缀: " + (target.hasSharedPrefix()
                ? target.prefixKey() + " / " + target.prefixTokens() + " token" : "无"));
        System.out.println("─".repeat(96));

        // 单独跑这一条请求，展示会话细节
        ServeMetrics single = new ServerSimulator(config).simulate(List.of(target));
        System.out.printf("排队时延:   %d ms%n", single.ttftP50());
        System.out.printf("TTFT:        %.0f ms%n", single.ttftP50());
        System.out.printf("端到端延迟:  %.0f ms%n", single.e2eP99());
        System.out.printf("输出 token:  %d%n", single.totalOutputTokens());
        System.out.printf("前缀命中率:  %.1f%%%n", single.cacheHitRate() * 100);

        System.out.println();
        System.out.println("同一负载下三种策略的对比");
        System.out.println("─".repeat(96));
        System.out.printf("%-16s %12s %12s %12s %12s%n",
                "策略", "吞吐tok/s", "TTFT P99", "E2E P99", "显存峰值");
        for (SchedulerPolicy p : SchedulerPolicy.values()) {
            ServerSimulator.Config c = new ServerSimulator.Config(
                    config.blockSize(), config.totalBlocks(), config.maxBatchSize(),
                    config.prefillChunkTokens(), config.decodeStepMs(),
                    config.prefillChunkMs(), config.batchWindowMs(), p);
            ServeMetrics m = new ServerSimulator(c).simulate(requests);
            System.out.printf("%-16s %12s %12s %12s %12s%n",
                    p.displayName(), fmt(m.throughputTokensPerSec()),
                    fmt(m.ttftP99()), fmt(m.e2eP99()),
                    String.format("%.0f%%", m.peakMemoryRatio() * 100));
        }
        System.out.println();
    }

    // ── harness ────────────────────────────────────────────────────────
    private static void cmdHarness() {
        HarnessCheck.Report report = HarnessCheck.run();
        System.out.println();
        System.out.println("仿真器与指标自校验");
        System.out.println("─".repeat(96));
        for (HarnessCheck.Result result : report.results()) {
            System.out.printf("%s %-44s %s%n",
                    result.passed() ? "[PASS]" : "[FAIL]", result.name(), result.detail());
        }
        System.out.println("─".repeat(96));
        System.out.printf("通过 %d / %d%n", report.passedCount(), report.results().size());
        System.out.println();
        if (!report.allPassed()) {
            System.exit(1);
        }
    }

    // ── demo ───────────────────────────────────────────────────────────
    private static void cmdDemo(Map<String, String> opts) throws IOException {
        List<WorkloadGenerator.Workload> workloads = WorkloadGenerator.standardWorkloads();
        ServerSimulator.Config baseConfig = ServerSimulator.Config.defaults(
                SchedulerPolicy.CONTINUOUS_BATCH);
        CostModel costModel = new CostModel(pickGpu(opts));
        AbExperiment.Report report = new AbExperiment(costModel).run(workloads, baseConfig);

        List<String> lines = new ArrayList<>();
        lines.add("$ java -jar servebench.jar ab");
        lines.addAll(List.of(reportText(report, costModel).split("\n", -1)));
        lines.add("$ java -jar servebench.jar harness");
        lines.addAll(List.of(harnessText().split("\n", -1)));

        String png = opts.get("png");
        if (png != null && !png.isBlank()) {
            String title = opts.getOrDefault("title", "ServeBench — 推理服务调度对照");
            new TerminalImage(title).render(lines, Paths.get(png).toFile());
            System.out.println("终端截图已生成: " + png);
        } else {
            lines.forEach(System.out::println);
        }
    }

    // ── 报告文本 ────────────────────────────────────────────────────────
    private static String reportText(AbExperiment.Report report, CostModel costModel) {
        StringBuilder sb = new StringBuilder();
        sb.append('\n');
        sb.append("推理服务调度策略对照实验\n");
        sb.append("─".repeat(96)).append('\n');
        sb.append(String.format("GPU %s（$%.2f/小时） | 负载 %d 种 | 策略 %d 种%n",
                costModel.spec().name(), costModel.spec().pricePerHourUsd(),
                report.comparisons().size(), SchedulerPolicy.values().length));
        sb.append('\n');

        for (AbExperiment.WorkloadComparison comparison : report.comparisons()) {
            sb.append("负载：").append(comparison.workload()).append('\n');
            sb.append(String.format("%s %12s %12s %12s %12s %12s %14s%n",
                    Console.cell("策略", 16), "吞吐tok/s", "TTFT P99", "E2E P99",
                    "显存峰值", "前缀命中", "每百万token"));
            sb.append("─".repeat(96)).append('\n');
            for (AbExperiment.Cell cell : comparison.cells()) {
                ServeMetrics m = cell.metrics();
                sb.append(String.format("%s %12s %12s %12s %12s %12s %14s%n",
                        Console.cell(cell.policy().displayName(), 16),
                        fmt(m.throughputTokensPerSec()), fmt(m.ttftP99()), fmt(m.e2eP99()),
                        String.format("%.0f%%", m.peakMemoryRatio() * 100),
                        String.format("%.0f%%", m.cacheHitRate() * 100),
                        String.format("$%.3f", cell.costPerMillionTokens())));
            }
            sb.append("─".repeat(96)).append('\n');
        }

        sb.append('\n');
        sb.append("结论\n");
        sb.append("─".repeat(96)).append('\n');
        for (String finding : report.findings()) {
            sb.append("  • ").append(finding).append('\n');
        }
        sb.append('\n');
        return sb.toString();
    }

    private static String harnessText() {
        HarnessCheck.Report report = HarnessCheck.run();
        StringBuilder sb = new StringBuilder();
        sb.append('\n');
        sb.append("仿真器与指标自校验\n");
        sb.append("─".repeat(96)).append('\n');
        for (HarnessCheck.Result result : report.results()) {
            sb.append(String.format("%s %-44s %s%n",
                    result.passed() ? "[PASS]" : "[FAIL]", result.name(), result.detail()));
        }
        sb.append("─".repeat(96)).append('\n');
        sb.append(String.format("通过 %d / %d%n", report.passedCount(), report.results().size()));
        sb.append('\n');
        return sb.toString();
    }

    // ── helpers ─────────────────────────────────────────────────────────
    private static CostModel.GpuSpec pickGpu(Map<String, String> opts) {
        String name = opts.getOrDefault("gpu", "A100-80G");
        for (CostModel.GpuSpec spec : CostModel.STANDARD) {
            if (spec.name().equalsIgnoreCase(name)) {
                return spec;
            }
        }
        return CostModel.STANDARD.get(0);
    }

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

    private static String fmt(double value) {
        return String.format("%.1f", value);
    }

    private static void printHelp() {
        System.out.println("""
                ServeBench —— 推理服务调度与成本压测台

                用法:
                  java -jar servebench.jar <命令> [选项]

                命令:
                  ab        调度策略 × 负载 的对照实验
                  trace     单个请求的生命周期与策略对比
                  harness   仿真器与指标自校验
                  demo      生成演示用的终端记录（可渲染为 PNG）

                选项:
                  --gpu <name>       GPU 规格，默认 A100-80G
                  --policy <name>    调度策略 FCFS|STATIC_BATCH|CONTINUOUS_BATCH
                  --index <n>        trace 查看第 n 个请求（默认 3）
                  --html <file>      ab 把报告写成自包含的 HTML 页面
                  --png <file>       demo 把终端记录渲染成 PNG
                  --title <text>     demo 图片窗口标题

                示例:
                  java -jar servebench.jar ab
                  java -jar servebench.jar ab --html report.html
                  java -jar servebench.jar trace --policy STATIC_BATCH
                  java -jar servebench.jar harness
                """);
    }
}
