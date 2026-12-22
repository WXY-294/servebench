package io.github.servebench.eval;

import io.github.servebench.core.Request;
import io.github.servebench.core.SchedulerPolicy;
import io.github.servebench.core.ServerSimulator;
import io.github.servebench.cost.CostModel;
import io.github.servebench.metrics.ServeMetrics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 调度策略对照实验。
 *
 * <p>回答的问题是：<b>同一份负载、同一套硬件，换个调度策略能省多少、延迟能降多少？</b>
 *
 * <p>实验变量只有一个 —— 调度策略。负载（固定种子生成）、硬件配置、请求流全部固定，
 * 因此结果差异只能归因于调度策略。
 */
public final class AbExperiment {

    /** 单个组合的结果。 */
    public record Cell(
            String workload,
            SchedulerPolicy policy,
            ServeMetrics metrics,
            double costUsd,
            double costPerMillionTokens) {
    }

    /** 一个负载下三种策略的对比。 */
    public record WorkloadComparison(
            String workload,
            List<Cell> cells,
            SchedulerPolicy bestThroughput,
            SchedulerPolicy bestP99) {
    }

    /** 完整报告。 */
    public record Report(
            List<WorkloadComparison> comparisons,
            List<String> findings) {
    }

    private final CostModel costModel;

    public AbExperiment(CostModel costModel) {
        this.costModel = costModel;
    }

    /**
     * 跑全部负载 × 全部策略的对照。
     */
    public Report run(List<WorkloadGenerator.Workload> workloads,
                      ServerSimulator.Config baseConfig) {
        List<WorkloadComparison> comparisons = new ArrayList<>();

        for (WorkloadGenerator.Workload workload : workloads) {
            List<Request> requests = WorkloadGenerator.generate(workload);
            List<Cell> cells = new ArrayList<>();

            for (SchedulerPolicy policy : SchedulerPolicy.values()) {
                ServerSimulator.Config config = new ServerSimulator.Config(
                        baseConfig.blockSize(), baseConfig.totalBlocks(),
                        baseConfig.maxBatchSize(), baseConfig.prefillChunkTokens(),
                        baseConfig.decodeStepMs(), baseConfig.prefillChunkMs(),
                        baseConfig.batchWindowMs(), policy);
                ServeMetrics metrics = new ServerSimulator(config).simulate(requests);
                cells.add(new Cell(workload.name(), policy, metrics,
                        costModel.costUsd(metrics),
                        costModel.costPerMillionTokensUsd(metrics)));
            }

            Cell bestThroughput = cells.stream()
                    .max((a, b) -> Double.compare(a.metrics().throughputTokensPerSec(),
                            b.metrics().throughputTokensPerSec())).orElse(cells.get(0));
            Cell bestP99 = cells.stream()
                    .min((a, b) -> Double.compare(a.metrics().e2eP99(),
                            b.metrics().e2eP99())).orElse(cells.get(0));

            comparisons.add(new WorkloadComparison(workload.name(), cells,
                    bestThroughput.policy(), bestP99.policy()));
        }

        return new Report(comparisons, findings(comparisons));
    }

    /**
     * 从对照结果里归纳可执行的结论。
     */
    private List<String> findings(List<WorkloadComparison> comparisons) {
        List<String> findings = new ArrayList<>();
        if (comparisons.isEmpty()) {
            return findings;
        }

        // 1) 主结论：连续批相对静态批的吞吐与尾延迟改善
        //    静态批才是线上真正在用的对比项 —— 先来先服务只是一个「不批处理」的下界基线。
        double throughputGain = 0;
        double p99Change = 0;
        double costChange = 0;
        int counted = 0;
        for (WorkloadComparison comparison : comparisons) {
            Cell staticBatch = comparison.cells().stream()
                    .filter(c -> c.policy() == SchedulerPolicy.STATIC_BATCH).findFirst().orElse(null);
            Cell continuous = comparison.cells().stream()
                    .filter(c -> c.policy() == SchedulerPolicy.CONTINUOUS_BATCH).findFirst().orElse(null);
            if (staticBatch == null || continuous == null
                    || staticBatch.metrics().throughputTokensPerSec() == 0) {
                continue;
            }
            throughputGain += (continuous.metrics().throughputTokensPerSec()
                    / staticBatch.metrics().throughputTokensPerSec() - 1);
            p99Change += (continuous.metrics().e2eP99() - staticBatch.metrics().e2eP99())
                    / Math.max(1, staticBatch.metrics().e2eP99());
            costChange += (continuous.costPerMillionTokens() - staticBatch.costPerMillionTokens())
                    / Math.max(1e-9, staticBatch.costPerMillionTokens());
            counted++;
        }
        if (counted > 0) {
            findings.add(String.format(
                    "连续批相对静态批：吞吐平均提升 %.1f%%，端到端 P99 平均降低 %.1f%%，"
                            + "每百万 token 成本平均降低 %.1f%%",
                    throughputGain / counted * 100, -p99Change / counted * 100,
                    -costChange / counted * 100));
        }

        // 1b) 批处理是推理服务的第一性前提 —— 先来先服务作为下界基线
        double fcfsRatio = 0;
        int fcfsCounted = 0;
        for (WorkloadComparison comparison : comparisons) {
            Cell fcfs = comparison.cells().stream()
                    .filter(c -> c.policy() == SchedulerPolicy.FCFS).findFirst().orElse(null);
            Cell continuous = comparison.cells().stream()
                    .filter(c -> c.policy() == SchedulerPolicy.CONTINUOUS_BATCH).findFirst().orElse(null);
            if (fcfs == null || continuous == null || continuous.metrics().throughputTokensPerSec() == 0) {
                continue;
            }
            fcfsRatio += fcfs.metrics().throughputTokensPerSec()
                    / continuous.metrics().throughputTokensPerSec();
            fcfsCounted++;
        }
        if (fcfsCounted > 0) {
            findings.add(String.format(
                    "先来先服务（不批处理）作为下界基线，吞吐只有连续批的 %.1f%% —— "
                            + "批处理不是优化项，而是推理服务的前提",
                    fcfsRatio / fcfsCounted * 100));
        }

        // 2) 静态批的队头阻塞
        for (WorkloadComparison comparison : comparisons) {
            Cell staticBatch = comparison.cells().stream()
                    .filter(c -> c.policy() == SchedulerPolicy.STATIC_BATCH).findFirst().orElse(null);
            Cell continuous = comparison.cells().stream()
                    .filter(c -> c.policy() == SchedulerPolicy.CONTINUOUS_BATCH).findFirst().orElse(null);
            if (staticBatch == null || continuous == null) {
                continue;
            }
            if (continuous.metrics().e2eP99() < staticBatch.metrics().e2eP99() * 0.9) {
                findings.add(String.format(
                        "负载「%s」下静态批的 P99（%.0fms）是连续批（%.0fms）的 %.1f 倍 —— "
                                + "批内最长的请求拖住了整批",
                        comparison.workload(), staticBatch.metrics().e2eP99(),
                        continuous.metrics().e2eP99(),
                        staticBatch.metrics().e2eP99()
                                / Math.max(1, continuous.metrics().e2eP99())));
            }
        }

        // 3) 前缀共享的收益
        for (WorkloadComparison comparison : comparisons) {
            Cell continuous = comparison.cells().stream()
                    .filter(c -> c.policy() == SchedulerPolicy.CONTINUOUS_BATCH).findFirst().orElse(null);
            if (continuous == null) {
                continue;
            }
            if (continuous.metrics().cacheHitRate() > 0.5) {
                findings.add(String.format(
                        "负载「%s」的前缀缓存命中率 %.1f%%，prefill 计算量大幅下降，"
                                + "这是共享 system prompt 场景下最直接的优化手段",
                        comparison.workload(), continuous.metrics().cacheHitRate() * 100));
            }
        }

        // 4) 显存利用率
        for (WorkloadComparison comparison : comparisons) {
            Cell continuous = comparison.cells().stream()
                    .filter(c -> c.policy() == SchedulerPolicy.CONTINUOUS_BATCH).findFirst().orElse(null);
            if (continuous != null && continuous.metrics().peakMemoryRatio() < 0.5) {
                findings.add(String.format(
                        "负载「%s」下显存峰值利用率仅 %.1f%% —— 显存没跑满，"
                                + "加卡或调大 batch 都换不来吞吐，说明瓶颈在调度而不在资源",
                        comparison.workload(), continuous.metrics().peakMemoryRatio() * 100));
            }
        }

        return findings;
    }
}
