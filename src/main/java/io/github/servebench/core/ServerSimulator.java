package io.github.servebench.core;

import io.github.servebench.metrics.ServeMetrics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 推理服务仿真器。
 *
 * <p>这是一个<b>离散事件仿真</b>：把时间切成一个个 tick，每个 tick 推进一次
 * 「调度 → 执行」的循环。它建模的是<b>调度行为与显存占用</b>，
 * 而不是 GPU kernel 的浮点性能。
 *
 * <p><b>建模了什么</b>：
 * <ul>
 *   <li>请求到达与排队</li>
 *   <li>三种调度策略（先来先服务 / 静态批 / 连续批）的行为差异</li>
 *   <li>分块 KV Cache 的显存占用与前缀缓存复用</li>
 *   <li>分块 prefill（chunked prefill）—— 长 prompt 分片计算，避免长时间独占</li>
 *   <li>显存不足时的排队等待</li>
 * </ul>
 *
 * <p><b>没建模什么</b>（诚实边界）：
 * <ul>
 *   <li>GPU kernel 层面的浮点性能（矩阵乘的实际耗时）</li>
 *   <li>量化对数值精度的影响</li>
 *   <li>多卡张量并行与流水线并行</li>
 *   <li>真实请求到达的突发性（这里用可复现的合成负载）</li>
 * </ul>
 *
 * <p>所以本工具给出的是<b>调度策略的相对影响</b>，
 * 用来回答「换个调度方式能省多少、延迟能降多少」这类问题，
 * 而不是「这台机器每秒能出多少 token」这种绝对性能问题。
 */
public final class ServerSimulator {

    /** 硬件与服务的配置。 */
    public record Config(
            int blockSize,
            int totalBlocks,
            int maxBatchSize,
            int prefillChunkTokens,
            int decodeStepMs,
            int prefillChunkMs,
            int batchWindowMs,
            SchedulerPolicy policy) {

        public Config {
            if (blockSize <= 0 || totalBlocks <= 0) {
                throw new IllegalArgumentException("blockSize 与 totalBlocks 必须为正");
            }
            if (prefillChunkTokens <= 0) {
                throw new IllegalArgumentException("prefillChunkTokens 必须为正");
            }
            if (batchWindowMs < 0) {
                throw new IllegalArgumentException("batchWindowMs 不能为负");
            }
        }

        /** 默认配置：等价于一块 A100 级别的服务配置。 */
        public static Config defaults(SchedulerPolicy policy) {
            return new Config(16, 4096, 64, 512, 20, 60, 50, policy);
        }
    }

    private final Config config;

    public ServerSimulator(Config config) {
        this.config = config;
    }

    /**
     * 跑一次仿真。
     *
     * @param requests 请求列表（无需预先排序）
     */
    public ServeMetrics simulate(List<Request> requests) {
        // 块池是<b>每次仿真独立</b>的 —— 若复用同一个池，两次仿真的
        // 显存状态会互相污染，结果不可复现。
        BlockPool pool = new BlockPool(config.blockSize(), config.totalBlocks());

        List<Request> incoming = new ArrayList<>(requests);
        incoming.sort(Comparator.comparingLong(Request::arrivalMs));

        List<SeqState> running = new ArrayList<>();
        List<SeqState> finished = new ArrayList<>();
        List<Request> waiting = new ArrayList<>();
        int infeasible = 0;

        long now = 0;
        long makespan = 0;
        int next = 0;

        while (next < incoming.size() || !running.isEmpty() || !waiting.isEmpty()) {
            // ── 1. 把已到达的请求放进等待队列 ────────────────────────────
            while (next < incoming.size() && incoming.get(next).arrivalMs() <= now) {
                waiting.add(incoming.get(next++));
            }
            // 没有请求可服务时，时间跳到下一个请求到达
            if (running.isEmpty() && waiting.isEmpty() && next < incoming.size()) {
                now = incoming.get(next).arrivalMs();
                continue;
            }

            // ── 2. 调度：挑选可以进入本轮执行的请求 ──────────────────────
            infeasible += admit(waiting, running, now, pool);

            // ── 3. 执行本轮 ────────────────────────────────────────────
            if (running.isEmpty()) {
                // 服务端无事可做 —— 把时间推进到下一个「有意义」的时刻
                long resumeAt = Long.MAX_VALUE;
                if (!waiting.isEmpty()) {
                    if (config.policy().formsBatches()) {
                        // 攒批窗口到期就能开批
                        resumeAt = waiting.get(0).arrivalMs() + config.batchWindowMs();
                    } else {
                        // 显存不足导致的等待，只能等显存释放，
                        // 这里保守地推进 1ms 再试
                        resumeAt = now + 1;
                    }
                }
                if (next < incoming.size()) {
                    resumeAt = Math.min(resumeAt, incoming.get(next).arrivalMs());
                }
                if (resumeAt == Long.MAX_VALUE) {
                    resumeAt = now + 1;
                }
                now = Math.max(now + 1, resumeAt);
                continue;
            }

            long stepMs = executeStep(running, now);
            now += stepMs;

            // ── 4. 收集完成的序列，释放显存 ─────────────────────────────
            for (SeqState seq : new ArrayList<>(running)) {
                if (seq.isDone()) {
                    pool.release(seq.blocks());
                    finished.add(seq);
                    running.remove(seq);
                }
            }
            makespan = Math.max(makespan, now);
        }

        return new ServeMetrics(config.policy(), requests.size(), finished, makespan,
                pool.cacheHitRate(), pool.cacheHitBlocks(), pool.cacheMissBlocks(),
                pool.peakUsedBlocks(), config.totalBlocks(), infeasible);
    }

    /**
     * 调度一轮：把等待队列里的请求送进运行队列。
     *
     * @return 本轮被判定为不可行而拒绝的请求数
     */
    private int admit(List<Request> waiting, List<SeqState> running, long now, BlockPool pool) {
        if (waiting.isEmpty()) {
            return 0;
        }
        // 先来先服务：一次只跑一条，已有请求在跑就不再接纳
        if (!config.policy().allowConcurrent() && !running.isEmpty()) {
            return 0;
        }
        // 静态批：批次没跑完就不接纳新请求（整批跑完才换下一批）
        if (!config.policy().admitWhileBusy() && !running.isEmpty()) {
            return 0;
        }
        // 静态批还需要<b>攒批窗口</b>：请求稀疏到达时，若不等一会儿，
        // 永远凑不满一批，静态批就退化成了先来先服务。
        // 真实推理服务的静态批调度也是这么做的 —— 等到批满或等够时间再发。
        if (config.policy().formsBatches() && running.isEmpty()) {
            long oldestWaiting = waiting.get(0).arrivalMs();
            boolean batchFull = waiting.size() >= config.maxBatchSize();
            boolean windowExpired = now - oldestWaiting >= config.batchWindowMs();
            if (!batchFull && !windowExpired) {
                return 0;
            }
        }

        // 本轮最多能接纳多少条：串行策略一次一条，其余最多一批
        int limit = config.policy().allowConcurrent() ? config.maxBatchSize() : 1;
        int rejected = 0;

        while (!waiting.isEmpty() && running.size() < limit) {
            Request request = waiting.get(0);
            List<Long> hashes = pool.hashBlocks(
                    request.hasSharedPrefix() ? request.prefixKey() : request.id(),
                    request.promptTokens());
            List<Integer> blocks = pool.allocate(hashes);
            if (blocks == null) {
                // 这条请求需要的块数超过整个池子 —— 它永远装不下，
                // 属于不可行请求，必须显式拒绝；否则它会一直排在队头，
                // 仿真变成死循环。
                if (pool.blocksNeeded(request.promptTokens()) > pool.totalBlocks()) {
                    waiting.remove(0);
                    rejected++;
                    continue;
                }
                // 显存暂时不足 —— 停止接纳，等已有请求释放
                break;
            }
            waiting.remove(0);
            SeqState seq = new SeqState(request, blocks);
            seq.setPhase(SeqState.Phase.PREFILL);
            seq.setAdmittedMs(now);
            seq.setQueuedMs(now - request.arrivalMs());
            running.add(seq);
        }
        return rejected;
    }

    /**
     * 执行一个 tick：所有 prefill 中的序列推进一个分块，所有 decode 中的序列产出一个 token。
     *
     * @return 本 tick 消耗的时间
     */
    private long executeStep(List<SeqState> running, long now) {
        boolean anyPrefill = false;
        boolean anyDecode = false;

        for (SeqState seq : running) {
            if (seq.phase() == SeqState.Phase.PREFILL) {
                int chunk = Math.min(config.prefillChunkTokens(),
                        seq.request().promptTokens() - seq.prefillDone());
                seq.setPrefillDone(seq.prefillDone() + chunk);
                anyPrefill = true;
                if (seq.prefillDone() >= seq.request().promptTokens()) {
                    seq.setPhase(SeqState.Phase.DECODE);
                    // prefill 完成时产出第一个 token
                    seq.setFirstTokenMs(now + config.prefillChunkMs());
                    seq.incrementGenerated();
                }
            } else if (seq.phase() == SeqState.Phase.DECODE) {
                anyDecode = true;
            }
        }

        // 有序列在 decode 时才能推进 token
        if (anyDecode) {
            for (SeqState seq : running) {
                if (seq.phase() == SeqState.Phase.DECODE && seq.firstTokenMs() >= 0) {
                    seq.incrementGenerated();
                    if (seq.generatedTokens() >= seq.request().maxOutputTokens()) {
                        seq.setPhase(SeqState.Phase.DONE);
                        seq.setFinishedMs(now + config.decodeStepMs());
                    } else {
                        seq.setFinishedMs(now + config.decodeStepMs());
                    }
                }
            }
            return config.decodeStepMs();
        }
        if (anyPrefill) {
            return config.prefillChunkMs();
        }
        return 1;
    }

    public Config config() {
        return config;
    }

}
