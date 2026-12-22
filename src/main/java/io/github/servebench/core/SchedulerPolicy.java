package io.github.servebench.core;

/**
 * 调度策略。
 *
 * <p>这是本项目最核心的变量 —— <b>同样的硬件、同样的请求，调度策略不同，
 * 吞吐与尾延迟可以差出数倍</b>。
 */
public enum SchedulerPolicy {

    /**
     * 先来先服务（单请求串行）。
     *
     * <p>一次只服务一条请求。显存利用率与吞吐都最低，但延迟分布最均匀 ——
     * 没有排队，所有请求的延迟都只取决于自己有多长。
     */
    FCFS("先来先服务", "一次只服务一条请求，无批处理收益，但延迟最均匀") {
        @Override
        public boolean allowConcurrent() {
            return false;
        }

        @Override
        public boolean admitWhileBusy() {
            return false;
        }
    },

    /**
     * 静态批处理。
     *
     * <p>凑够一批一起跑，<b>整批跑完才处理下一批</b>。
     * 吞吐高，但批内最长的请求会拖住整批 —— 这就是「长请求拖累短请求」的来源。
     */
    STATIC_BATCH("静态批处理", "凑批执行，整批跑完才换下一批；吞吐高但存在队头阻塞") {
        @Override
        public boolean allowConcurrent() {
            return true;
        }

        @Override
        public boolean admitWhileBusy() {
            return false;
        }
    },

    /**
     * 连续批处理（Continuous Batching）。
     *
     * <p>每一步都重新调度：完成的序列立即让出位置，新请求随时补进来。
     * 这消除了静态批的队头阻塞，是现代推理服务的标准做法。
     */
    CONTINUOUS_BATCH("连续批处理", "每个解码步重新调度，完成的序列立即让位，新请求随时补入") {
        @Override
        public boolean allowConcurrent() {
            return true;
        }

        @Override
        public boolean admitWhileBusy() {
            return true;
        }
    };

    private final String displayName;
    private final String description;

    SchedulerPolicy(String displayName, String description) {
        this.displayName = displayName;
        this.description = description;
    }

    public String displayName() {
        return displayName;
    }

    public String description() {
        return description;
    }

    /** 是否允许多条序列同时占用 GPU。 */
    public abstract boolean allowConcurrent();

    /** 已有请求在跑时，是否允许新请求进入。 */
    public abstract boolean admitWhileBusy();

    /**
     * 是否需要「攒批窗口」。
     *
     * <p>只有静态批处理需要 —— 它必须先把一批请求攒齐再一次性发出去。
     * 先来先服务一次只跑一条，不需要攒；连续批每步都重新调度，也不需要攒。
     */
    public boolean formsBatches() {
        return allowConcurrent() && !admitWhileBusy();
    }
}
