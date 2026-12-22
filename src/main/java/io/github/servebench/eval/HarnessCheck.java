package io.github.servebench.eval;

import io.github.servebench.core.BlockPool;
import io.github.servebench.core.Request;
import io.github.servebench.core.SchedulerPolicy;
import io.github.servebench.core.ServerSimulator;
import io.github.servebench.metrics.ServeMetrics;

import java.util.ArrayList;
import java.util.List;

/**
 * 评测框架自校验。
 *
 * <p>前三个项目里，两次严重翻车都出在<b>评测框架本身</b>：时间穿越泄漏、
 * 结果数组与用例列表错位。两次都表现为「数字看起来挺好，但结论是错的」。
 *
 * <p>所以本项目把「仿真器与指标能否检出已知错误」当成一项<b>被测对象</b>。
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

        // ── 校验 1：单请求的延迟必须等于理论值 ─────────────────────────
        // 一个请求、prompt 100 token（1 个 prefill 分块）、输出 10 token。
        // 理论值：prefill 结束时即产出第一个 token，因此只需要再解码 9 次
        //   = 1 * prefillChunkMs + (10 - 1) * decodeStepMs
        ServerSimulator.Config config = new ServerSimulator.Config(16, 4096, 64, 512, 20, 60, 50, SchedulerPolicy.FCFS);
        List<Request> single = List.of(new Request("solo", 100, 10, 0, null, 0));
        ServeMetrics solo = new ServerSimulator(config).simulate(single);
        long expected = 60 + (10 - 1) * 20;
        results.add(new Result("单请求延迟 = 理论值",
                solo.makespanMs() == expected,
                "实测 " + solo.makespanMs() + "ms，理论 " + expected + "ms"));

        // ── 校验 2：吞吐必须等于总输出 token / 总时长 ──────────────────
        double expectedThroughput = solo.totalOutputTokens() * 1000.0 / solo.makespanMs();
        results.add(new Result("吞吐 = 总输出 token / 总时长",
                Math.abs(solo.throughputTokensPerSec() - expectedThroughput) < 1e-6,
                "实测 " + solo.throughputTokensPerSec() + " tok/s"));

        // ── 校验 3：连续批的吞吐必须高于先来先服务 ────────────────────
        List<Request> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            many.add(new Request("r" + i, 200, 100, i * 10, null, 0));
        }
        ServeMetrics fcfs = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.FCFS)).simulate(many);
        ServeMetrics continuous = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.CONTINUOUS_BATCH)).simulate(many);
        results.add(new Result("连续批吞吐 > 先来先服务",
                continuous.throughputTokensPerSec() > fcfs.throughputTokensPerSec(),
                String.format("连续批 %.1f > 先来先服务 %.1f tok/s",
                        continuous.throughputTokensPerSec(), fcfs.throughputTokensPerSec())));

        // ── 校验 3b：三种策略必须给出三种不同的结果 ─────────────────────
        // 曾经踩过的坑：admit() 的批次循环忽略了 allowConcurrent()，
        // 导致先来先服务一次也塞进多条请求，静态批与先来先服务
        // 算出了完全相同的数字 —— 结论看起来成立，其实两个变量根本没被分开。
        ServeMetrics staticBatch = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.STATIC_BATCH)).simulate(many);
        boolean threeDistinct = fcfs.throughputTokensPerSec() != staticBatch.throughputTokensPerSec()
                && staticBatch.throughputTokensPerSec() != continuous.throughputTokensPerSec()
                && fcfs.throughputTokensPerSec() != continuous.throughputTokensPerSec();
        results.add(new Result("三种调度策略给出三种不同结果",
                threeDistinct,
                String.format("先来先服务 %.1f / 静态批 %.1f / 连续批 %.1f tok/s",
                        fcfs.throughputTokensPerSec(), staticBatch.throughputTokensPerSec(),
                        continuous.throughputTokensPerSec())));

        // ── 校验 3c：静态批的队头阻塞必须可复现 ─────────────────────────
        // 静态批整批跑完才换下一批，批内最长的请求会拖住所有短请求，
        // 所以它的端到端 P99 必须高于连续批。
        results.add(new Result("静态批端到端 P99 > 连续批（队头阻塞可复现）",
                staticBatch.e2eP99() > continuous.e2eP99(),
                String.format("静态批 %.0fms > 连续批 %.0fms",
                        staticBatch.e2eP99(), continuous.e2eP99())));

        // ── 校验 4：共享前缀必须让前缀缓存命中率大于 0 ─────────────────
        List<Request> sharedRequests = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            sharedRequests.add(new Request("s" + i, 1600, 50, i * 10, "sys", 1200));
        }
        ServeMetrics sharedMetrics = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.CONTINUOUS_BATCH)).simulate(sharedRequests);
        results.add(new Result("共享前缀 → 前缀缓存命中率 > 0",
                sharedMetrics.cacheHitRate() > 0,
                "命中率 " + String.format("%.1f%%", sharedMetrics.cacheHitRate() * 100)));

        // ── 校验 5：无共享前缀时命中率必须为 0 ─────────────────────────
        ServeMetrics noShared = new ServerSimulator(
                ServerSimulator.Config.defaults(SchedulerPolicy.CONTINUOUS_BATCH)).simulate(many);
        results.add(new Result("无共享前缀 → 命中率 = 0",
                noShared.cacheHitRate() == 0.0,
                "命中率 " + noShared.cacheHitRate()));

        // ── 校验 6：显存不足时请求必须排队而不是丢失 ───────────────────
        ServerSimulator.Config tiny = new ServerSimulator.Config(16, 64, 64, 512, 20, 60, 50, SchedulerPolicy.CONTINUOUS_BATCH);
        ServeMetrics tinyMetrics = new ServerSimulator(tiny).simulate(many);
        results.add(new Result("显存受限 → 排队而非丢请求",
                tinyMetrics.ttftList().size() == many.size(),
                "完成 " + tinyMetrics.ttftList().size() + " / " + many.size() + " 条"));

        // ── 校验 7：TTFT 必须不小于 0，且随到达时间递增 ───────────────
        boolean monotone = true;
        double last = -1;
        for (double ttft : solo.ttftList()) {
            if (ttft < 0 || ttft < last) {
                monotone = false;
            }
            last = ttft;
        }
        results.add(new Result("TTFT 非负且有序", monotone, "样本 " + solo.ttftList().size() + " 条"));

        // ── 校验 8：块池的共享与释放必须正确 ───────────────────────────
        // 1600 token / 16 每块 = 100 块，池要有 256 块才装得下
        BlockPool pool = new BlockPool(16, 256);
        List<Long> hashes = pool.hashBlocks("sys", 1600);
        List<Integer> first = pool.allocate(hashes);
        List<Integer> second = pool.allocate(hashes);
        boolean shared = first.get(0).equals(second.get(0));
        // 首块相同即说明前缀被复用
        int usedBefore = pool.usedBlocks();
        pool.release(first);
        int usedAfterFirst = pool.usedBlocks();
        pool.release(second);
        int usedAfterBoth = pool.usedBlocks();
        results.add(new Result("相同前缀复用同一物理块",
                shared, "首个块 " + first.get(0) + " / " + second.get(0)));
        results.add(new Result("释放共享块需引用计数归零",
                usedAfterFirst == usedBefore && usedAfterBoth == 0,
                "分配后 " + usedBefore + " → 释放其一 " + usedAfterFirst + " → 全部释放 " + usedAfterBoth));

        return new Report(results);
    }
}
