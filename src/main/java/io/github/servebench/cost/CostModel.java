package io.github.servebench.cost;

import io.github.servebench.metrics.ServeMetrics;

import java.util.List;

/**
 * 成本模型：把仿真结果换算成钱。
 *
 * <p>推理服务的成本有两个来源，量级差很远：
 * <ul>
 *   <li><b>GPU 占用时间</b> —— 按卡时计费，是「idle 也要付」的部分</li>
 *   <li><b>Token 消耗</b> —— 自建部署时其实不额外计费，但走 API 时按 token 计费</li>
 * </ul>
 *
 * <p>本工具算的是<b>自建部署</b>的成本：GPU 占用时间 × 单价。
 * 这个口径的好处是它惩罚「吞吐低」和「显存利用率低」两种浪费 ——
 * 而这两种浪费在按 token 计费的模式下会被掩盖。
 */
public final class CostModel {

    /** GPU 规格与单价。 */
    public record GpuSpec(String name, double pricePerHourUsd, double kvBlocksPerGpu) {
    }

    /** 常见规格（价格取公开区间的中间值，仅用于相对比较）。 */
    public static final List<GpuSpec> STANDARD = List.of(
            new GpuSpec("A100-80G", 1.80, 4096),
            new GpuSpec("A100-40G", 1.30, 2048),
            new GpuSpec("H100-80G", 2.50, 6144),
            new GpuSpec("L40S-48G", 1.10, 3072));

    private final GpuSpec spec;

    public CostModel(GpuSpec spec) {
        this.spec = spec;
    }

    public GpuSpec spec() {
        return spec;
    }

    /**
     * 本次仿真消耗的 GPU 时间成本（美元）。
     */
    public double costUsd(ServeMetrics metrics) {
        double hours = metrics.makespanMs() / 3_600_000.0;
        return hours * spec.pricePerHourUsd();
    }

    /**
     * 每百万输出 token 的成本（美元）。
     *
     * <p>这是最常被引用的口径。它同时受吞吐与显存利用率影响 ——
     * 调度策略让同样的请求更快跑完，成本就降下来了。
     */
    public double costPerMillionTokensUsd(ServeMetrics metrics) {
        if (metrics.totalOutputTokens() == 0) {
            return 0;
        }
        double perMillion = costUsd(metrics) * 1_000_000.0 / metrics.totalOutputTokens();
        return perMillion;
    }

    /**
     * 单请求平均成本（美元）。
     */
    public double costPerRequestUsd(ServeMetrics metrics) {
        if (metrics.requestCount() == 0) {
            return 0;
        }
        return costUsd(metrics) / metrics.requestCount();
    }
}
