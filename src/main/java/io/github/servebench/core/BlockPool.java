package io.github.servebench.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分块 KV Cache 池。
 *
 * <p>这是 PagedAttention 思想的实现：KV Cache 不按「每条序列一个连续大块」分配，
 * 而是切成固定大小的<b>块</b>（block），按需分配。
 *
 * <p>这么做带来两个性质：
 * <ol>
 *   <li><b>没有内部碎片</b> —— 显存浪费只存在于最后一块，浪费比例 ≤ 块大小/序列长度</li>
 *   <li><b>可以共享</b> —— 若多条请求的前若干块内容相同（典型的共享 system prompt），
 *       它们可以指向<b>同一批物理块</b>，显存占用不随请求数线性增长</li>
 * </ol>
 *
 * <p>第二点是本项目里「前缀缓存」能力的来源，也是生产推理服务降低 TTFT 的主要手段。
 */
public final class BlockPool {

    /** 一个块的元信息。 */
    private static final class Block {
        /** 内容哈希 —— 用于判断两块内容是否相同。 */
        final long contentHash;
        /** 引用计数 —— 共享块的最后一个使用者释放时才真正回收。 */
        int refCount;

        Block(long contentHash) {
            this.contentHash = contentHash;
        }
    }

    private final int blockSize;
    private final int totalBlocks;
    private final Map<Long, Integer> hashToBlock = new LinkedHashMap<>();
    private final List<Block> blocks = new ArrayList<>();
    private final List<Integer> freeList = new ArrayList<>();

    private long allocatedBlocks;
    private long cacheHitBlocks;
    private long cacheMissBlocks;
    private long peakUsedBlocks;

    public BlockPool(int blockSize, int totalBlocks) {
        this.blockSize = blockSize;
        this.totalBlocks = totalBlocks;
        for (int i = 0; i < totalBlocks; i++) {
            freeList.add(i);
            // blocks 按物理块 id 索引，未分配的位置为 null
            blocks.add(null);
        }
    }

    public int blockSize() {
        return blockSize;
    }

    public int totalBlocks() {
        return totalBlocks;
    }

    /**
     * 为一条序列分配 KV 块。
     *
     * @param contentHashes 每块的内容哈希，按顺序
     * @return 分配的物理块 id 列表；显存不足时返回 {@code null}
     */
    public List<Integer> allocate(List<Long> contentHashes) {
        List<Integer> assigned = new ArrayList<>();
        // 先把能命中前缀缓存的块接上
        for (Long hash : contentHashes) {
            Integer existing = hashToBlock.get(hash);
            if (existing != null) {
                blocks.get(existing).refCount++;
                cacheHitBlocks++;
                assigned.add(existing);
            } else {
                assigned.add(null); // 占位，等下分配新块
            }
        }
        // 再为未命中的块分配物理空间
        int needed = 0;
        for (Integer item : assigned) {
            if (item == null) {
                needed++;
            }
        }
        if (freeList.size() < needed) {
            // 显存不足 —— 回滚已分配的引用
            for (Integer item : assigned) {
                if (item != null) {
                    blocks.get(item).refCount--;
                }
            }
            return null;
        }
        for (int i = 0; i < assigned.size(); i++) {
            if (assigned.get(i) == null) {
                int physical = freeList.remove(freeList.size() - 1);
                Block block = new Block(contentHashes.get(i));
                blocks.set(physical, block);
                block.refCount = 1;
                hashToBlock.put(contentHashes.get(i), physical);
                allocatedBlocks++;
                cacheMissBlocks++;
                assigned.set(i, physical);
            }
        }
        long used = totalBlocks - freeList.size();
        peakUsedBlocks = Math.max(peakUsedBlocks, used);
        return assigned;
    }

    /**
     * 释放一条序列持有的块。
     */
    public void release(List<Integer> assigned) {
        if (assigned == null) {
            return;
        }
        for (Integer physical : assigned) {
            if (physical == null) {
                continue;
            }
            Block block = blocks.get(physical);
            block.refCount--;
            if (block.refCount <= 0) {
                hashToBlock.remove(block.contentHash, physical);
                freeList.add(physical);
                blocks.set(physical, null);
            }
        }
    }

    /** 已使用的块数。 */
    public int usedBlocks() {
        return totalBlocks - freeList.size();
    }

    /** 剩余可用块数。 */
    public int freeBlocks() {
        return freeList.size();
    }

    /** 峰值使用块数。 */
    public long peakUsedBlocks() {
        return peakUsedBlocks;
    }

    /** 前缀缓存命中率（按块计）。 */
    public double cacheHitRate() {
        long total = cacheHitBlocks + cacheMissBlocks;
        return total == 0 ? 0 : (double) cacheHitBlocks / total;
    }

    /** 命中的块数。 */
    public long cacheHitBlocks() {
        return cacheHitBlocks;
    }

    /** 未命中的块数。 */
    public long cacheMissBlocks() {
        return cacheMissBlocks;
    }

    /**
     * 某条序列需要多少个块。
     *
     * <p>用于判断「这条请求是否<b>永远</b>装不下」—— 如果它需要的块数超过整个池子，
     * 那就不是排队问题而是不可行，必须显式拒绝，否则仿真会陷入死循环。
     */
    public int blocksNeeded(int tokenCount) {
        return (tokenCount + blockSize - 1) / blockSize;
    }

    /** 计算一段 token 序列的分块内容哈希。 */
    public List<Long> hashBlocks(String contentKey, int tokenCount) {
        List<Long> hashes = new ArrayList<>();
        int blockCount = (tokenCount + blockSize - 1) / blockSize;
        for (int i = 0; i < blockCount; i++) {
            // 用内容标识 + 块序号构造哈希 —— 相同前缀自然产生相同哈希
            hashes.add(mix(contentKey.hashCode() * 31L + i));
        }
        return hashes;
    }

    /** 一个简单的 64 位混合哈希。 */
    private static long mix(long value) {
        long z = value + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
