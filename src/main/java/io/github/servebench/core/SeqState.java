package io.github.servebench.core;

import java.util.List;

/**
 * 一条正在服务的序列的状态。
 *
 * <p>状态机：
 * <pre>
 *   WAITING ──(被调度器选中)──▶ PREFILL ──(prefill 完成)──▶ DECODE ──(生成完毕)──▶ DONE
 * </pre>
 */
public final class SeqState {

    /** 序列状态。 */
    public enum Phase {
        /** 排队等待。 */
        WAITING,
        /** 正在做 prefill（计算 prompt）。 */
        PREFILL,
        /** 正在逐 token 解码。 */
        DECODE,
        /** 已完成。 */
        DONE
    }

    private final Request request;
    private final List<Integer> blocks;
    private Phase phase = Phase.WAITING;

    private long admittedMs;
    private long firstTokenMs = -1;
    private long finishedMs = -1;
    private int prefillDone;
    private int generatedTokens;
    private long queuedMs;

    public SeqState(Request request, List<Integer> blocks) {
        this.request = request;
        this.blocks = blocks;
    }

    public Request request() {
        return request;
    }

    public List<Integer> blocks() {
        return blocks;
    }

    public Phase phase() {
        return phase;
    }

    public void setPhase(Phase phase) {
        this.phase = phase;
    }

    public long admittedMs() {
        return admittedMs;
    }

    public void setAdmittedMs(long admittedMs) {
        this.admittedMs = admittedMs;
    }

    public long firstTokenMs() {
        return firstTokenMs;
    }

    public void setFirstTokenMs(long firstTokenMs) {
        this.firstTokenMs = firstTokenMs;
    }

    public long finishedMs() {
        return finishedMs;
    }

    public void setFinishedMs(long finishedMs) {
        this.finishedMs = finishedMs;
    }

    public int prefillDone() {
        return prefillDone;
    }

    public void setPrefillDone(int prefillDone) {
        this.prefillDone = prefillDone;
    }

    public int generatedTokens() {
        return generatedTokens;
    }

    public void incrementGenerated() {
        generatedTokens++;
    }

    public long queuedMs() {
        return queuedMs;
    }

    public void setQueuedMs(long queuedMs) {
        this.queuedMs = queuedMs;
    }

    /** 首 token 延迟：从请求到达算到第一个 token 产出。 */
    public long ttftMs() {
        return firstTokenMs < 0 ? -1 : firstTokenMs - request.arrivalMs();
    }

    /** 端到端延迟：从请求到达算到生成结束。 */
    public long e2eMs() {
        return finishedMs < 0 ? -1 : finishedMs - request.arrivalMs();
    }

    /**
     * 每 token 延迟：解码阶段的平均耗时。
     *
     * <p>这是「输出速度」指标，与 TTFT 一起构成用户能感知的两个维度。
     */
    public double tpotMs() {
        if (firstTokenMs < 0 || finishedMs < 0 || generatedTokens <= 1) {
            return 0;
        }
        return (double) (finishedMs - firstTokenMs) / (generatedTokens - 1);
    }

    /** 是否已完成。 */
    public boolean isDone() {
        return phase == Phase.DONE;
    }
}
