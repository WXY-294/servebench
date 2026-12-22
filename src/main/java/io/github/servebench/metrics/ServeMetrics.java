package io.github.servebench.metrics;

import io.github.servebench.core.SchedulerPolicy;
import io.github.servebench.core.SeqState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 推理服务的服务质量指标。
 *
 * <p>用户能感知的是<b>两个维度</b>：
 * <ul>
 *   <li><b>TTFT</b>（首 token 延迟）—— 用户按下回车到看到第一个字</li>
 *   <li><b>TPOT</b>（每 token 延迟）—— 之后的输出速度</li>
 * </ul>
 * 只看其中一个都会误判：TTFT 低但 TPOT 差意味着「秒回一个字」，
 * TPOT 好但 TTFT 差意味着「等半天然后秒出」。
 */
public record ServeMetrics(
        SchedulerPolicy policy,
        int requestCount,
        long makespanMs,
        double cacheHitRate,
        long cacheHitBlocks,
        long cacheMissBlocks,
        long peakUsedBlocks,
        int totalBlocks,
        List<Double> ttftList,
        List<Double> tpotList,
        List<Long> e2eList,
        int totalOutputTokens,
        int infeasibleRequests) {

    /** 由仿真器构造。 */
    public ServeMetrics(SchedulerPolicy policy, int requestCount, List<SeqState> finished,
                        long makespanMs, double cacheHitRate, long cacheHitBlocks,
                        long cacheMissBlocks, long peakUsedBlocks, int totalBlocks,
                        int infeasibleRequests) {
        this(policy, requestCount, makespanMs, cacheHitRate, cacheHitBlocks, cacheMissBlocks,
                peakUsedBlocks, totalBlocks, extract(finished, 0), extract(finished, 1),
                extractE2e(finished), sumOutput(finished), infeasibleRequests);
    }

    private static List<Double> extract(List<SeqState> finished, int which) {
        List<Double> values = new ArrayList<>();
        for (SeqState seq : finished) {
            if (which == 0 && seq.ttftMs() >= 0) {
                values.add((double) seq.ttftMs());
            } else if (which == 1 && seq.tpotMs() > 0) {
                values.add(seq.tpotMs());
            }
        }
        Collections.sort(values);
        return values;
    }

    private static List<Long> extractE2e(List<SeqState> finished) {
        List<Long> values = new ArrayList<>();
        for (SeqState seq : finished) {
            if (seq.e2eMs() >= 0) {
                values.add(seq.e2eMs());
            }
        }
        Collections.sort(values);
        return values;
    }

    private static int sumOutput(List<SeqState> finished) {
        int sum = 0;
        for (SeqState seq : finished) {
            sum += seq.generatedTokens();
        }
        return sum;
    }

    /** TTFT 的 P50（毫秒）。 */
    public double ttftP50() {
        return percentile(ttftList, 0.50);
    }

    /** TTFT 的 P95（毫秒）。 */
    public double ttftP95() {
        return percentile(ttftList, 0.95);
    }

    /** TTFT 的 P99（毫秒）。 */
    public double ttftP99() {
        return percentile(ttftList, 0.99);
    }

    /** 端到端延迟的 P99（毫秒）。 */
    public double e2eP99() {
        if (e2eList.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(0.99 * e2eList.size()) - 1;
        return e2eList.get(Math.max(0, Math.min(index, e2eList.size() - 1)));
    }

    /** 端到端延迟的 P95（毫秒）。 */
    public double e2eP95() {
        if (e2eList.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(0.95 * e2eList.size()) - 1;
        return e2eList.get(Math.max(0, Math.min(index, e2eList.size() - 1)));
    }

    /** 平均每 token 延迟（毫秒）。 */
    public double avgTpot() {
        if (tpotList.isEmpty()) {
            return 0;
        }
        double sum = 0;
        for (double v : tpotList) {
            sum += v;
        }
        return sum / tpotList.size();
    }

    /** 输出吞吐（token / 秒）。 */
    public double throughputTokensPerSec() {
        if (makespanMs <= 0) {
            return 0;
        }
        return totalOutputTokens * 1000.0 / makespanMs;
    }

    /** 请求吞吐（请求 / 秒）。 */
    public double requestsPerSec() {
        if (makespanMs <= 0) {
            return 0;
        }
        return requestCount * 1000.0 / makespanMs;
    }

    /** 实际完成的请求数。 */
    public int completedRequests() {
        return e2eList.size();
    }

    /** 峰值显存占用率。 */
    public double peakMemoryRatio() {
        return totalBlocks == 0 ? 0 : (double) peakUsedBlocks / totalBlocks;
    }

    /** 列表的某个分位。 */
    static double percentile(List<Double> sorted, double q) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(q * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }
}
