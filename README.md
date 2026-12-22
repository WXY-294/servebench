# ServeBench

**推理服务调度与成本压测台** · 同一份负载，看清调度策略对吞吐、尾延迟和成本的影响

> 同样是推理请求，为什么有的服务又快又省，有的却排队几十分钟？
> ServeBench 用可复现的离散事件仿真，把调度策略变成唯一变量，量化 TTFT、TPOT、P99 尾延迟、KV 前缀缓存命中率和每百万 token 成本。

[![License](https://img.shields.io/badge/license-MIT-green?style=flat-square)]()
[![Self-tests](https://img.shields.io/badge/self--tests-94%20passed-brightgreen?style=flat-square)]()
[![Harness](https://img.shields.io/badge/harness-11%2F11-brightgreen?style=flat-square)]()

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

---

## 快速开始

环境要求：JDK 17 或更高版本。

```bash
git clone https://github.com/WXY-294/servebench.git
cd servebench
```

### 编译与自测

**Windows**

```bat
build.bat
```

**macOS / Linux / WSL**

```bash
chmod +x build.sh
./build.sh
```

构建会完成：编译 → 打包 → 运行 94 项自测 → 运行 11 项评测框架自校验。

### 运行

```bash
# 5 种负载 × 3 种调度策略的完整对照
java -jar build/servebench.jar ab

# 生成自包含 HTML 报告
java -jar build/servebench.jar ab --html report.html

# 查看单个请求的生命周期与三种策略对比
java -jar build/servebench.jar trace --policy STATIC_BATCH

# 评测框架自校验
java -jar build/servebench.jar harness

# 生成终端演示图
java -Djava.awt.headless=true -jar build/servebench.jar demo --png demo.png
```

GPU 规格可通过 `--gpu` 切换：

```bash
java -jar build/servebench.jar ab --gpu H100-80G
```

---

## 实际效果

默认配置：A100-80G（$1.80/小时）、5 种负载、3 种调度策略。

### 核心结论

| 指标 | 静态批处理 | 连续批处理 | 变化 |
|---|---:|---:|---:|
| 平均输出吞吐 | — | — | **+60.0%** |
| 平均 E2E P99 | — | — | **−46.7%** |
| 平均每百万 token 成本 | — | — | **−35.9%** |

以最接近线上情况的「混合流量」为例：

| 策略 | 吞吐 tok/s | TTFT P99 | E2E P99 | 显存峰值 | 前缀命中 | 每百万 token |
|---|---:|---:|---:|---:|---:|---:|
| 先来先服务 | 48.1 | 847300ms | 854880ms | 5% | 0% | $10.404 |
| 静态批处理 | 1057.5 | 26960ms | 35465ms | 69% | 62% | $0.473 |
| **连续批处理** | **2147.1** | **6815ms** | **14855ms** | **87%** | **66%** | **$0.233** |

在混合流量下，连续批相对静态批：

- 输出吞吐 **提升 103.0%**
- E2E P99 **降低 58.1%**
- 每百万 token 成本 **降低 50.7%**

### 三个可以直接拿去用的结论

**① 连续批的核心收益不是“更会攒批”，而是“完成即让位”。**

静态批必须等整批最长的请求跑完才能处理下一批。短问答负载下，静态批 E2E P99 为 5590ms，连续批为 2680ms —— 相差 2.1 倍。长请求不再拖住短请求，尾延迟才会下降。

**② 前缀缓存是共享 system prompt 场景下最直接的优化。**

共享前缀负载下，前缀缓存命中率达到 81.9%。这意味着大部分 KV 块不需要重新计算和分配，prefill 成本与显存压力同步下降。

**③ 显存没跑满时，加卡换不来吞吐。**

短问答负载下，连续批的显存峰值利用率只有 28.8%。此时瓶颈是调度与请求到达节奏，而不是显存容量。盲目增加 GPU 只会提高单位时间成本。

---

## 它怎么工作

### 分块 KV Cache

把 KV Cache 切成固定大小的块，每条序列按需分配：

- 最后一块之外的内部碎片被消除
- 相同前缀可以指向同一批物理块
- 引用计数归零时才真正回收物理块

### 三种调度策略

| 策略 | 接纳规则 | 核心问题 |
|---|---|---|
| `FCFS` | 一次只跑一条 | GPU 空转，作为不批处理的下界基线 |
| `STATIC_BATCH` | 攒批窗口到期或批满后发车，整批跑完才换批 | 队头阻塞：长请求拖住短请求 |
| `CONTINUOUS_BATCH` | 每个解码步重新调度，完成即让位 | 调度开销更高，但尾延迟更低 |

### 指标体系

- **TTFT**：请求到达 → 第一个 token 产出
- **TPOT**：解码阶段平均每 token 耗时
- **E2E**：请求到达 → 最后一个 token 产出
- **吞吐**：总输出 token / 仿真总时长
- **前缀命中率**：命中的 KV 块 / 总 KV 块
- **每百万 token 成本**：GPU 占用时间 × 卡时单价 / 输出 token 数

---

## 让指标本身可信

本项目把「评测框架能否检出已知错误」当成被测对象。

11 项自校验覆盖：

- 单请求延迟等于理论值
- 吞吐等于总输出 token / 总时长
- 三种调度策略必须给出三种不同结果
- 静态批的队头阻塞必须可复现
- 共享前缀必须提高命中率
- 无共享前缀时命中率必须为 0
- 显存受限时排队而不是丢请求
- TTFT 非负且有序
- 相同前缀复用同一物理块
- 释放共享块需要引用计数归零
- 超出池容量的请求被标记为不可行，而不是让仿真死循环

**这些检查不是装饰。** 开发过程中真实出现过一次严重错误：批次接纳循环忽略了串行限制，导致 FCFS 也同时跑多条请求，静态批与 FCFS 算出了完全相同的数字。加入“三种策略必须不同”的回归检查后，这类错误会立即暴露。

---

## 项目结构

```text
servebench/
├── build.sh / build.bat       # 构建、自测、评测闸门
├── docs/
│   ├── demo.png               # README 首屏终端截图
│   ├── report.html            # 自包含对照报告
│   └── index.html             # Pages 跳转页
├── src/main/java/io/github/servebench/
│   ├── core/                  # 请求、序列状态、KV 块池、仿真器、调度策略
│   ├── metrics/               # TTFT / TPOT / E2E 与吞吐指标
│   ├── eval/                  # 负载生成、对照实验、评测框架自校验
│   ├── cost/                  # GPU 规格与成本模型
│   ├── render/                # 终端图与 HTML 报告
│   ├── io/                    # CJK 显示宽度对齐
│   └── cli/                   # 命令行入口
├── src/test/java/             # 94 项自测
└── DESIGN.md                  # 设计决策、假设与局限
```

---

## 适用边界

ServeBench 是**调度策略的相对比较工具**，不是真实 GPU benchmark：

- prefill 与 decode 使用固定耗时，不模拟算子级性能
- GPU 价格是公开区间的中间值，仅用于相对成本比较
- 前缀命中按 KV 块统计，不展开真实 token 内容
- 不模拟网络、批处理通信、投机解码、量化等复杂因素

因此，适合回答：

> 在相同硬件与请求分布下，换一种调度策略，吞吐、尾延迟和成本会怎样变化？

不适合回答：

> 某个具体模型在真实生产环境一定能达到多少 QPS？

完整假设见 [DESIGN.md](DESIGN.md)。

---

## 相关项目

- [DocLens](https://github.com/WXY-294/doclens) —— RAG 文档切分与召回评测
- [MemoryLayer](https://github.com/WXY-294/memorylayer) —— Agent 记忆检索与生命周期管理
- [AgentTrace](https://github.com/WXY-294/agenttrace) —— Agent 轨迹诊断与工具调用评测

---

## License

MIT © 2026 WXY-294
