package io.github.servebench.eval;

import io.github.servebench.core.Request;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 负载生成器。
 *
 * <p>用<b>固定种子</b>生成可复现的请求流 —— 这是本工具能被量化对比的前提：
 * 换调度策略时，其他一切必须完全相同。
 *
 * <p>四种典型负载：
 * <ul>
 *   <li><b>短问答</b> —— prompt 短、输出短，延迟敏感</li>
 *   <li><b>长文档摘要</b> —— prompt 很长、输出中等，显存压力主要来自 prefill</li>
 *   <li><b>代码生成</b> —— 输出很长，生成阶段主导</li>
 *   <li><b>共享前缀</b> —— 大量请求共用同一个 system prompt，考察前缀缓存</li>
 * </ul>
 */
public final class WorkloadGenerator {

    /** 负载定义。 */
    public record Workload(
            String name,
            String description,
            int requestCount,
            int arrivalIntervalMs,
            int promptTokensMin,
            int promptTokensMax,
            int outputTokensMin,
            int outputTokensMax,
            int sharedPrefixPercent,
            int sharedPrefixTokens,
            long seed) {
    }

    private WorkloadGenerator() {
    }

    /**
     * 生成请求流。
     *
     * <p>到达时刻用<b>固定间隔</b>而不是泊松过程 —— 固定间隔让结果更容易复现与解读，
     * 而负载的多样性由长度分布与前缀共享比例提供。
     */
    public static List<Request> generate(Workload workload) {
        Random random = new Random(workload.seed());
        List<Request> requests = new ArrayList<>(workload.requestCount());
        long arrival = 0;

        for (int i = 0; i < workload.requestCount(); i++) {
            int prompt = workload.promptTokensMin()
                    + random.nextInt(Math.max(1, workload.promptTokensMax() - workload.promptTokensMin() + 1));
            int output = workload.outputTokensMin()
                    + random.nextInt(Math.max(1, workload.outputTokensMax() - workload.outputTokensMin() + 1));

            boolean useShared = random.nextInt(100) < workload.sharedPrefixPercent();
            String prefixKey = useShared ? "shared-" + workload.name() : null;
            int prefixTokens = useShared ? workload.sharedPrefixTokens() : 0;

            requests.add(new Request(
                    workload.name() + "-req-" + String.format("%04d", i),
                    prompt, output, arrival, prefixKey, prefixTokens));
            arrival += workload.arrivalIntervalMs();
        }
        return requests;
    }

    /**
     * 内置的标准负载集。
     */
    public static List<Workload> standardWorkloads() {
        List<Workload> list = new ArrayList<>();
        list.add(new Workload("短问答", "prompt 与输出都短，延迟敏感，考察调度对 TTFT 的影响",
                120, 20, 120, 400, 40, 120, 0, 0, 20260101L));
        list.add(new Workload("长文档摘要", "prompt 很长，prefill 主导，考察显存压力",
                60, 60, 3000, 6000, 200, 400, 0, 0, 20260102L));
        list.add(new Workload("代码生成", "输出很长，生成阶段主导",
                60, 60, 400, 900, 600, 1200, 0, 0, 20260103L));
        list.add(new Workload("共享前缀", "大量请求共用同一段 system prompt，考察前缀缓存收益",
                150, 15, 1500, 2000, 150, 300, 80, 1200, 20260104L));
        list.add(new Workload("混合流量", "短问答与长文档摘要按比例混合，最接近真实线上",
                150, 25, 200, 3500, 60, 500, 30, 900, 20260105L));
        return list;
    }
}
