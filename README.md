# ServeBench

**推理服务调度与成本压测台** · 同一份负载，看清调度策略对吞吐、尾延迟和成本的影响

> 同样是推理请求，为什么有的服务又快又省，有的却排队几十分钟？
> ServeBench 用可复现的离散事件仿真，把调度策略变成唯一变量。

[![CI](https://github.com/WXY-294/servebench/actions/workflows/ci.yml/badge.svg)](https://github.com/WXY-294/servebench/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-MIT-green?style=flat-square)](LICENSE)

**English:** a discrete-event simulator for LLM serving policies — FCFS, static batching and continuous batching — measuring TTFT, TPOT, tail latency, KV prefix-cache hits and cost per million output tokens.

![ServeBench 实际仿真输出](docs/demo.png)

[打开完整对照报告](docs/report.html) · [设计决策与边界](DESIGN.md)

---

## 这是什么

大模型推理的瓶颈往往不在模型，而在**请求怎么被调度**：

- 先来先服务一次只跑一条，GPU 大量时间空转
- 静态批处理凑一批一起跑，但批内最长的请求会拖住所有短请求
- 连续批处理每个解码步都重新调度，完成的请求立即让出位置
- 分块 KV Cache 与前缀缓存，让共享 system prompt 的请求复用显存和 prefill 计算

ServeBench 做三件事：

1. **仿真推理服务** —— 分块 KV 池、前缀缓存、分块 prefill、三种调度策略
2. **量化服务质量** —— TTFT / TPOT / E2E 的 P50、P95、P99，以及吞吐与显存峰值
3. **把指标换算成钱** —— 按 GPU 卡时计算每百万输出 token 的成本

所有负载使用固定种子生成。**同一份请求、同一套硬件配置，唯一变量是调度策略。**

> **重要边界**：这是调度策略的相对比较工具，**不是真实 GPU benchmark**。prefill / decode 使用固定耗时，
> 不模拟算子级性能、网络通信、投机解码或量化；GPU 价格取公开区间中间值。数字适合回答
> 「换调度策略，吞吐、尾延迟和成本会怎样变化」，不适合回答「某模型在生产环境一定能达到多少 QPS」。
> 完整假设见 [DESIGN.md](DESIGN.md)。

---

## 快速开始

需要 JDK 17 或更高版本。

```bash
git clone https://github.com/WXY-294/servebench.git
cd servebench
```

Windows 用 `build.bat`，macOS / Linux / WSL 用：

```bash
chmod +x build.sh && ./build.sh
```

构建会编译、打包、运行 94 项自测和 11 项评测框架自校验。

```bash
# 5 种负载 × 3 种调度策略的完整对照
java -jar build/servebench.jar ab

# 生成自包含 HTML 报告
java -jar build/servebench.jar ab --html report.html

# 查看单个请求的生命周期
java -jar build/servebench.jar trace --policy STATIC_BATCH

# 评测框架自校验
java -jar build/servebench.jar harness

# 换 GPU 规格
java -jar build/servebench.jar ab --gpu H100-80G
```

---

## 示例结果

默认配置：A100-80G（$1.80/小时）、5 种负载、3 种调度策略。

### 五种负载的平均变化（连续批相对静态批）

| 指标 | 变化 |
|---|---:|
| 平均输出吞吐 | **+60.0%** |
| 平均 E2E P99 | **−46.7%** |
| 平均每百万 token 成本 | **−35.9%** |

### 混合流量详情

| 策略 | 吞吐 tok/s | TTFT P99 | E2E P99 | 显存峰值 | 前缀命中 | 每百万 token |
|---|---:|---:|---:|---:|---:|---:|
| 先来先服务 | 48.1 | 847300ms | 854880ms | 5% | 0% | $10.404 |
| 静态批处理 | 1057.5 | 26960ms | 35465ms | 69% | 62% | $0.473 |
| **连续批处理** | **2147.1** | **6815ms** | **14855ms** | **87%** | **66%** | **$0.233** |

在混合流量下，连续批相对静态批：输出吞吐 **+103.0%**、E2E P99 **−58.1%**、每百万 token **−50.7%**。

### 当前仿真假设下的三条观察

1. **连续批的核心收益是「完成即让位」。** 静态批必须等整批最长的请求跑完才能处理下一批；
   短问答负载下，静态批 E2E P99 为 5590ms，连续批为 2680ms。
2. **前缀缓存对共享 system prompt 的场景最直接。** 共享前缀负载下命中率达到 81.9%，
   大部分 KV 块不需要重新计算和分配。
3. **显存没跑满时，加卡换不来吞吐。** 短问答负载下连续批的显存峰值利用率只有 28.8%，
   瓶颈在调度与请求到达节奏，而不是显存容量。

这些是当前仿真假设下的观察，不是生产集群上的实测结论。

---

## 它怎么工作

| 组件 | 做法 |
|---|---|
| 分块 KV Cache | 固定大小块按需分配；相同前缀指向同一批物理块；引用计数归零才回收 |
| `FCFS` | 一次只跑一条，作为不批处理的下界基线 |
| `STATIC_BATCH` | 攒批窗口到期或批满后发车，整批跑完才换批 |
| `CONTINUOUS_BATCH` | 每个解码步重新调度，完成即让位 |
| 指标 | TTFT、TPOT、E2E、吞吐、前缀命中率、每百万 token 成本 |
| 自校验 | 11 项闸门：单请求延迟、三种策略结果必须不同、队头阻塞、前缀缓存、显存受限排队等 |

**这些检查不是装饰。** 开发中真实出现过一次严重 bug：批次接纳循环忽略了串行限制，
导致 FCFS 也同时跑多条请求，静态批与 FCFS 算出完全相同的数字；加入「三种策略必须不同」的
回归检查后，这类错误会立即暴露。完整实现与假设见 [DESIGN.md](DESIGN.md)。

---

## 项目结构

```text
servebench/
├── src/main/java/io/github/servebench/
│   ├── core/       请求、序列状态、KV 块池、仿真器、调度策略
│   ├── metrics/    TTFT / TPOT / E2E / 吞吐
│   ├── eval/       负载生成、对照实验、评测框架自校验
│   ├── cost/       GPU 规格与成本模型
│   ├── render/     终端图与 HTML 报告
│   ├── io/ · cli/
├── src/test/java/  自测 94 项
├── docs/           demo.png / report.html
├── build.sh / build.bat
└── DESIGN.md
```

---

## 相关项目

[DocLens](https://github.com/WXY-294/doclens) —— RAG 文档切分与召回评测 ·
[MemoryLayer](https://github.com/WXY-294/memorylayer) —— Agent 记忆检索与生命周期管理 ·
[AgentTrace](https://github.com/WXY-294/agenttrace) —— Agent 轨迹诊断与工具调用评测

## License 与联系

MIT © 2026 WXY-294 · 联系：[2949719173@qq.com](mailto:2949719173@qq.com)
