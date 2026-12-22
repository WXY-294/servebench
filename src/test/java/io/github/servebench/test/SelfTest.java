package io.github.servebench.test;

import io.github.servebench.core.BlockPool;
import io.github.servebench.core.Request;
import io.github.servebench.core.SchedulerPolicy;
import io.github.servebench.core.SeqState;
import io.github.servebench.core.ServerSimulator;
import io.github.servebench.cost.CostModel;
import io.github.servebench.eval.AbExperiment;
import io.github.servebench.eval.HarnessCheck;
import io.github.servebench.eval.WorkloadGenerator;
import io.github.servebench.io.Console;
import io.github.servebench.metrics.ServeMetrics;

import java.util.ArrayList;
import java.util.List;

/**
 * 自测套件。
 *
 * <p>不引入测试框架 —— 从克隆到运行只有一步：
 * <pre>
 *   ./build.sh test
 * </pre>
 *
 * <p>覆盖三层：
 * <ol>
 *   <li><b>数据结构</b> —— 请求、序列状态、块池的语义是否正确</li>
 *   <li><b>仿真器</b> —— 调度策略的行为是否与理论一致、是否可复现</li>
 *   <li><b>评测框架</b> —— 指标与对照实验能否检出已知错误</li>
 * </ol>
 */
public final class SelfTest {

    private static int passed = 0;
    private static int failed = 0;
    private static final List<String> FAILURES = new ArrayList<>();

    public static void main(String[] args) {
        System.out.println("ServeBench 自测");
        System.out.println("=".repeat(70));

        testRequest();
        testSeqState();
        testBlockPool();
        testSchedulerPolicy();
        testServeMetrics();
        testCostModel();
        testSimulatorDeterminism();
        testSimulatorPolicies();
        testSimulatorMemoryPressure();
        testWorkloadGenerator();
        testAbExperiment();
        testHarnessCheck();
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

    // ── 请求 ────────────────────────────────────────────────────────────
    private static void testRequest() {
        Request plain = new Request("r1", 100, 50, 0, null, 0);
        check("无前缀时 hasSharedPrefix 为 false", !plain.hasSharedPrefix());
        check("token 总数 = 输入 + 输出", plain.totalTokens() == 150);
        check("描述包含 id 与 token 数",
                plain.describe().contains("r1") && plain.describe().contains("100"));

        Request shared = new Request("r2", 100, 50, 0, "sys", 1200);
        check("有前缀时 hasSharedPrefix 为 true", shared.hasSharedPrefix());

        check("空白前缀不算共享",
                !new Request("r3", 100, 50, 0, "  ", 1200).hasSharedPrefix());
        check("前缀 token 数为 0 时不算共享",
                !new Request("r4", 100, 50, 0, "sys", 0).hasSharedPrefix());
    }

    // ── 序列状态 ────────────────────────────────────────────────────────
    private static void testSeqState() {
        Request request = new Request("s1", 100, 10, 1000, null, 0);
        SeqState seq = new SeqState(request, List.of());

        check("初始状态为等待", seq.phase() == SeqState.Phase.WAITING);
        check("未产出首 token 时 TTFT 为 -1", seq.ttftMs() == -1);
        check("未完成时端到端延迟为 -1", seq.e2eMs() == -1);
        check("未产出 token 时 TPOT 为 0", seq.tpotMs() == 0);

        seq.setPhase(SeqState.Phase.DECODE);
        seq.setFirstTokenMs(1300);
        seq.setFinishedMs(1480);
        seq.setQueuedMs(120);
        for (int i = 0; i < 10; i++) {
            seq.incrementGenerated();
        }

        check("TTFT 从到达时刻算起", seq.ttftMs() == 300);
        check("端到端延迟从到达时刻算起", seq.e2eMs() == 480);
        check("排队时长被记录", seq.queuedMs() == 120);
        // 10 个 token 中第 1 个由 prefill 产出，剩下 9 个解码步
        check("TPOT = 解码耗时 / 解码步数", Math.abs(seq.tpotMs() - 180.0 / 9) < 1e-9);
        seq.setPhase(SeqState.Phase.DONE);
        check("完成后 isDone 为 true", seq.isDone());
    }

    // ── 分块 KV 池 ─────────────────────────────────────────────────────
    private static void testBlockPool() {
        BlockPool pool = new BlockPool(16, 64);
        check("块大小可读", pool.blockSize() == 16);
        check("总块数可读", pool.totalBlocks() == 64);
        check("初始时全部空闲", pool.freeBlocks() == 64 && pool.usedBlocks() == 0);

        // 相同内容 key 产生相同哈希
        List<Long> a = pool.hashBlocks("sys", 100);
        List<Long> b = pool.hashBlocks("sys", 100);
        check("相同内容产生相同哈希", a.equals(b));
        check("哈希块数向上取整", a.size() == 7);
        check("不同内容产生不同哈希", !a.equals(pool.hashBlocks("other", 100)));

        // 分配与释放
        List<Integer> allocated = pool.allocate(a);
        check("分配成功", allocated != null);
        check("占用块数正确", pool.usedBlocks() == 7);
        check("首次分配全部未命中", pool.cacheHitRate() == 0.0);

        // 再次分配同样内容 → 全部命中，且复用同一批物理块
        List<Integer> again = pool.allocate(a);
        check("相同内容复用同一批物理块", again.equals(allocated));
        check("命中后占用块数不变", pool.usedBlocks() == 7);
        // 第一次分配 7 次未命中，第二次 7 次命中 → 命中率 0.5
        check("命中率按命中/未命中块数统计", Math.abs(pool.cacheHitRate() - 0.5) < 1e-9);

        // 引用计数：释放其一不回收，全部释放才回收
        pool.release(again);
        check("共享块引用计数未归零时不回收", pool.usedBlocks() == 7);
        pool.release(allocated);
        check("全部释放后块被回收", pool.usedBlocks() == 0);
        check("回收后重新分配是新块", !pool.allocate(a).equals(allocated));

        // 显存不足
        BlockPool tiny = new BlockPool(16, 4);
        check("显存不足时分配返回 null", tiny.allocate(tiny.hashBlocks("x", 200)) == null);
        check("显存不足时不留下占用", tiny.usedBlocks() == 0);
    }

    // ── 调度策略 ────────────────────────────────────────────────────────
    private static void testSchedulerPolicy() {
        check("先来先服务不并发", !SchedulerPolicy.FCFS.allowConcurrent());
        check("先来先服务不需要攒批", !SchedulerPolicy.FCFS.formsBatches());
        check("静态批允许并发", SchedulerPolicy.STATIC_BATCH.allowConcurrent());
        check("静态批需要攒批", SchedulerPolicy.STATIC_BATCH.formsBatches());
        check("连续批不需要攒批", !SchedulerPolicy.CONTINUOUS_BATCH.formsBatches());
        check("每种策略都有中文名与说明",
                java.util.Arrays.stream(SchedulerPolicy.values())
                        .allMatch(p -> !p.displayName().isBlank() && !p.description().isBlank()));
    }

    // ── 指标 ────────────────────────────────────────────────────────────
    private static void testServeMetrics() {
        ServeMetrics metrics = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.CONTINUOUS_BATCH))
                .simulate(requests(30, 200, 80, 10));

        check("请求数被记录", metrics.requestCount() == 30);
        check("所有请求都完成", metrics.ttftList().size() == 30);
        check("端到端延迟样本数一致", metrics.e2eList().size() == 30);
        check("TTFT 列表有序", isSorted(metrics.ttftList()));
        check("端到端延迟列表有序", isSortedLong(metrics.e2eList()));
        check("吞吐 = 输出 token / 总时长",
                Math.abs(metrics.throughputTokensPerSec()
                        - metrics.totalOutputTokens() * 1000.0 / metrics.makespanMs()) < 1e-6);
        check("请求吞吐为正", metrics.requestsPerSec() > 0);
        check("显存峰值占比在 0~1 之间",
                metrics.peakMemoryRatio() > 0 && metrics.peakMemoryRatio() <= 1.0);
        check("P95 不小于 P50", metrics.ttftP95() >= metrics.ttftP50());
        check("E2E P99 不小于 P95", metrics.e2eP99() >= metrics.e2eP95());
        check("TPOT 均值非负", metrics.avgTpot() >= 0);
    }

    // ── 成本模型 ────────────────────────────────────────────────────────
    private static void testCostModel() {
        CostModel model = new CostModel(CostModel.STANDARD.get(0));
        ServeMetrics metrics = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.CONTINUOUS_BATCH))
                .simulate(requests(20, 200, 80, 10));

        double expected = metrics.makespanMs() / 3_600_000.0 * 1.80;
        check("GPU 时间成本 = 时长 × 单价",
                Math.abs(model.costUsd(metrics) - expected) < 1e-12);
        check("每百万 token 成本为正", model.costPerMillionTokensUsd(metrics) > 0);
        check("单请求成本 = 总成本 / 请求数",
                Math.abs(model.costPerRequestUsd(metrics)
                        - model.costUsd(metrics) / metrics.requestCount()) < 1e-12);

        check("GPU 规格表非空", !CostModel.STANDARD.isEmpty());
        check("每种 GPU 都有名称与单价",
                CostModel.STANDARD.stream()
                        .allMatch(g -> !g.name().isBlank() && g.pricePerHourUsd() > 0));
    }

    // ── 仿真器：可复现性 ───────────────────────────────────────────────
    private static void testSimulatorDeterminism() {
        List<Request> input = requests(25, 300, 60, 15);
        ServeMetrics first = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.CONTINUOUS_BATCH)).simulate(input);
        ServeMetrics second = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.CONTINUOUS_BATCH)).simulate(input);

        check("相同输入得到相同吞吐",
                first.throughputTokensPerSec() == second.throughputTokensPerSec());
        check("相同输入得到相同 TTFT 列表", first.ttftList().equals(second.ttftList()));
        check("相同输入得到相同端到端延迟列表", first.e2eList().equals(second.e2eList()));
        check("相同输入得到相同显存峰值", first.peakUsedBlocks() == second.peakUsedBlocks());
    }

    // ── 仿真器：调度策略行为 ───────────────────────────────────────────
    private static void testSimulatorPolicies() {
        List<Request> input = requests(20, 200, 50, 20);
        ServeMetrics fcfs = run(SchedulerPolicy.FCFS, input);
        ServeMetrics staticBatch = run(SchedulerPolicy.STATIC_BATCH, input);
        ServeMetrics continuous = run(SchedulerPolicy.CONTINUOUS_BATCH, input);

        check("先来先服务吞吐最低", fcfs.throughputTokensPerSec() < staticBatch.throughputTokensPerSec());
        check("静态批吞吐高于先来先服务",
                staticBatch.throughputTokensPerSec() > fcfs.throughputTokensPerSec());
        check("连续批吞吐高于静态批",
                continuous.throughputTokensPerSec() > staticBatch.throughputTokensPerSec());
        check("三种策略结果互不相同",
                fcfs.throughputTokensPerSec() != staticBatch.throughputTokensPerSec()
                        && staticBatch.throughputTokensPerSec() != continuous.throughputTokensPerSec());

        // 先来先服务是串行的：总时长 ≈ 各请求耗时之和
        long serialMakespan = fcfs.makespanMs();
        long continuousMakespan = continuous.makespanMs();
        check("串行执行的总时长明显更长", serialMakespan > continuousMakespan * 1.5);

        // 队头阻塞：静态批的 P99 更高
        check("静态批的端到端 P99 高于连续批",
                staticBatch.e2eP99() > continuous.e2eP99());
    }

    // ── 仿真器：显存压力 ───────────────────────────────────────────────
    private static void testSimulatorMemoryPressure() {
        // 只有 64 个块，每条请求要 200 token / 16 = 13 块 → 装得下但要排队
        ServerSimulator.Config tight = new ServerSimulator.Config(
                16, 64, 64, 512, 20, 60, 50, SchedulerPolicy.CONTINUOUS_BATCH);
        List<Request> input = requests(30, 200, 40, 5);
        ServeMetrics metrics = new ServerSimulator(tight).simulate(input);

        check("显存受限时不丢请求", metrics.completedRequests() == input.size());
        check("显存受限时不超分配", metrics.peakUsedBlocks() <= 64);
        check("显存受限时有排队（TTFT 明显大于 0）", metrics.ttftP99() > 0);

        // 一条请求需要的 KV 块超过整个池子 → 永远装不下，必须被显式拒绝，
        // 而不是永远排在队头让仿真死循环。
        List<Request> oversized = List.of(new Request("huge", 100_000, 40, 0, null, 0));
        ServeMetrics rejected = new ServerSimulator(tight).simulate(oversized);
        check("超出池容量的请求被标记为不可行", rejected.infeasibleRequests() == 1);
        check("不可行请求不计入完成数", rejected.completedRequests() == 0);
    }

    // ── 负载生成器 ──────────────────────────────────────────────────────
    private static void testWorkloadGenerator() {
        List<WorkloadGenerator.Workload> workloads = WorkloadGenerator.standardWorkloads();
        check("标准负载集非空", workloads.size() >= 5);
        check("每个负载都有中文名与说明",
                workloads.stream().allMatch(w -> !w.name().isBlank() && !w.description().isBlank()));
        check("负载名互不相同",
                workloads.stream().map(WorkloadGenerator.Workload::name).distinct().count()
                        == workloads.size());

        WorkloadGenerator.Workload sample = workloads.get(0);
        List<Request> first = WorkloadGenerator.generate(sample);
        List<Request> second = WorkloadGenerator.generate(sample);

        check("请求数与负载定义一致", first.size() == sample.requestCount());
        check("固定种子 → 完全可复现",
                first.stream().map(Request::id).collect(java.util.stream.Collectors.toList())
                        .equals(second.stream().map(Request::id)
                                .collect(java.util.stream.Collectors.toList())));
        check("可复现的不只是 id，长度也一致",
                first.get(0).promptTokens() == second.get(0).promptTokens()
                        && first.get(0).maxOutputTokens() == second.get(0).maxOutputTokens());
        check("到达时刻单调不减",
                isSortedLong(first.stream().map(Request::arrivalMs).toList()));
        check("到达间隔符合定义",
                first.get(1).arrivalMs() - first.get(0).arrivalMs() == sample.arrivalIntervalMs());
        check("负载长度落在声明区间内",
                first.stream().allMatch(r -> r.promptTokens() >= sample.promptTokensMin()
                        && r.promptTokens() <= sample.promptTokensMax()));

        // 共享前缀负载必须真的带上前缀
        WorkloadGenerator.Workload shared = workloads.stream()
                .filter(w -> w.sharedPrefixPercent() > 0).findFirst().orElseThrow();
        List<Request> sharedRequests = WorkloadGenerator.generate(shared);
        check("共享前缀负载确实存在带前缀的请求",
                sharedRequests.stream().anyMatch(Request::hasSharedPrefix));
    }

    // ── 对照实验 ────────────────────────────────────────────────────────
    private static void testAbExperiment() {
        CostModel costModel = new CostModel(CostModel.STANDARD.get(0));
        AbExperiment.Report report = new AbExperiment(costModel).run(
                WorkloadGenerator.standardWorkloads(),
                ServerSimulator.Config.defaults(SchedulerPolicy.CONTINUOUS_BATCH));

        check("对照覆盖全部负载", report.comparisons().size()
                == WorkloadGenerator.standardWorkloads().size());
        check("每个负载三种策略",
                report.comparisons().stream()
                        .allMatch(c -> c.cells().size() == SchedulerPolicy.values().length));
        check("结论非空", !report.findings().isEmpty());
        check("每条结论都有实质内容",
                report.findings().stream().allMatch(f -> f.length() > 20));

        // 主结论必须是连续批相对静态批的改善
        boolean hasHeadline = report.findings().stream()
                .anyMatch(f -> f.contains("连续批相对静态批"));
        check("主结论以「连续批 vs 静态批」为对比项", hasHeadline);

        // 成本口径：连续批每百万 token 成本必须低于静态批
        boolean cheaper = report.comparisons().stream().allMatch(c -> {
            AbExperiment.Cell s = c.cells().stream()
                    .filter(x -> x.policy() == SchedulerPolicy.STATIC_BATCH).findFirst().orElseThrow();
            AbExperiment.Cell cb = c.cells().stream()
                    .filter(x -> x.policy() == SchedulerPolicy.CONTINUOUS_BATCH).findFirst().orElseThrow();
            return cb.costPerMillionTokens() <= s.costPerMillionTokens();
        });
        check("连续批的每百万 token 成本不高于静态批", cheaper);
    }

    // ── 评测框架自校验 ──────────────────────────────────────────────────
    private static void testHarnessCheck() {
        HarnessCheck.Report report = HarnessCheck.run();
        for (HarnessCheck.Result result : report.results()) {
            if (!result.passed()) {
                System.out.println("      " + result.name() + " → " + result.detail());
            }
        }
        check("评测框架自校验全部通过", report.allPassed());
        check("自校验项数不少于 10", report.results().size() >= 10);
    }

    // ── CJK 对齐 ────────────────────────────────────────────────────────
    private static void testConsoleWidth() {
        check("ASCII 宽度等于字符数", Console.displayWidth("abc") == 3);
        check("中文按双列计算", Console.displayWidth("中文") == 4);
        check("中英混排宽度正确", Console.displayWidth("吞吐tok") == 4 + 3);
        check("右侧补齐到目标宽度", Console.displayWidth(Console.padRight("策略", 10)) == 10);
        check("单元格对齐到固定列宽", Console.displayWidth(Console.cell("连续批处理", 16)) == 16);
        check("超宽文本截断不超宽",
                Console.displayWidth(Console.truncate("这是一段很长的中文文本内容", 10)) <= 10);
        check("null 输入不抛异常", Console.displayWidth(null) == 0);
    }

    // ── 辅助 ────────────────────────────────────────────────────────────
    private static List<Request> requests(int count, int prompt, int output, int interval) {
        List<Request> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new Request("req-" + i, prompt, output, (long) i * interval, null, 0));
        }
        return list;
    }

    private static ServeMetrics run(SchedulerPolicy policy, List<Request> requests) {
        return new ServerSimulator(ServerSimulator.Config.defaults(policy)).simulate(requests);
    }

    private static boolean isSorted(List<Double> values) {
        for (int i = 1; i < values.size(); i++) {
            if (values.get(i) < values.get(i - 1)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSortedLong(List<Long> values) {
        for (int i = 1; i < values.size(); i++) {
            if (values.get(i) < values.get(i - 1)) {
                return false;
            }
        }
        return true;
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
