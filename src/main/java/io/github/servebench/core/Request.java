package io.github.servebench.core;

/**
 * 一个推理请求。
 *
 * @param id             请求 id
 * @param promptTokens   提示词 token 数
 * @param maxOutputTokens 期望生成的 token 数上限
 * @param arrivalMs     到达时刻（相对仿真起点的毫秒数）
 * @param prefixKey      共享前缀标识；相同 key 的请求前缀内容相同，可命中前缀缓存
 * @param prefixTokens   共享前缀的 token 数
 */
public record Request(
        String id,
        int promptTokens,
        int maxOutputTokens,
        long arrivalMs,
        String prefixKey,
        int prefixTokens) {

    /** 到达时刻（别名为 arrivalMs 保持可读性）。 */
    public long arrivalMs() {
        return arrivalMs;
    }

    /** 是否有可共享的前缀。 */
    public boolean hasSharedPrefix() {
        return prefixKey != null && !prefixKey.isBlank() && prefixTokens > 0;
    }

    /** 本请求的 token 总数（输入 + 输出）。 */
    public int totalTokens() {
        return promptTokens + maxOutputTokens;
    }

    /** 简短描述。 */
    public String describe() {
        return id + "(in=" + promptTokens + ", out=" + maxOutputTokens + ")";
    }
}
