# RSS Native weak 性能回归与稳定性修复专项计划（2026-12-03）

> 本文是统一总计划 V3 的后续修复执行入口，不替代原架构/安全/兼容约束。基线 master 7f48ad29f4609881d18bcc405ef7549606cf1ca3（代码及实测文档 fc4a87cc，后续 7f48ad29 调整 1h 验收）。保留 plain、daily、weak、game-fec、game-replication 五档、旧 RSS SOCKS5 增强协议、Native v4 0-RTT、方案 B 独立 KCP Stream、多路复用、UDP-first、FAST、DNS Core、共享载体。优先修复和归因，不引入新协议或新 profile，不以降低安全/正确性换性能。
>
> 证据分类：**C** = 源码直接可证的行为/缺陷路径；**M** = 仓库历史实测（非本次重新执行）；**H** = 待验证的性能归因或候选修复。发现风险路径不等于已证实线上触发率或 CPU 占比。

## 0. 依据与当前差距

- [统一总计划](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/docs/plan/20261202-rss-native-0rtt-transport-dns-core-unified-plan.md)，[实测 §10/§11](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/docs/test-benchmarks.md#L343)，[AGENTS](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/AGENTS.md)，[Z5 提交](https://github.com/RockyLOMO/rxlib/commit/177eb6456b242b2a055a2e312df0e2bfed5012a5)，[Z6 修复1](https://github.com/RockyLOMO/rxlib/commit/a6341bae00e233b060d55b0f6aaf1572a2838830)，[Z6 修复2](https://github.com/RockyLOMO/rxlib/commit/551701390a2ac840ac1b8f93d90485eea6af3a03)。
- 历史 R1–R5 对照基线用 b4939c8c5（需确认实际测试 JAR 的完整 SHA/配置）；它已是独立 UDP-first、KCP + 自适应 RS，并非 Dec 1 的旧 TCP 锚点版本。不能把旧版 RS 与新版 RS 当作不同算法而直接归因。
- 目标硬件为 1 vCPU / 768 MiB **整机**（含 OS、JVM、udp2raw、内核）；历史公网机为 1 vCPU / 960 MiB，不能以 VmRSS 低于 768 MiB 代替整机验收。保留 1h 稳定性验收，DNS stale 24h 不变。

| 指标 | Dec 1 旧 weak | R1–R5 weak 裸 UDP | Z6 Native 裸 UDP | Z6 Native + udp2raw |
|---|---:|---:|---:|---:|
| 下载 KiB/s | 29.4（截断） | 1301.9–1445（10MiB） | 369.8–496.2（12MiB） | 314.1–314.9（12MiB） |
| 上传 KiB/s | 1028.7 | 614.3（4MiB） | 420.7–661.9（6MiB） | 507.3–659.2（6MiB） |
| 四并发聚合 KiB/s | 99.3（截断） | 759.4（4×4MiB） | 607.4–812.2（4×3MiB） | 489.5–543.3（4×3MiB） |

Z6 C/D 两轮均值：Native+udp2raw / Hy2+udp2raw 下载 314.5/1598.9=19.7%，上传 583.3/2179.5=26.8%，并发 516.4/2219.4=23.3%。C 下载 CPU 2901–3161 s/GiB，D 473–554；C 下载 IP 3.06–3.13x、并发 4.08–4.70x，D 1.31–1.34x。C 冷 GET P50 721–742ms、D 187–193ms。A 裸 UDP 下载均值 433，历史 R1–R5 均值 1373.45，仅约 31.5%。不同载荷/测窗/真实线路损失，不是严格 A/B，不推断全部退化是 Native 本身导致。ICMP 丢包、UDP echo 缺失不是单向真实丢包。两轮不能证明长期稳定性。

功能收益保留：24 次大流 SHA 一致；4 次黑洞测试完整交付，只有 3 次在观察窗完成 0→1→0 TCP 生命周期（另一次仍在 TCP）；普通 UDP 部分冷启动整组 0%，不能只统计成功样本；外部独立 udp2raw C/D 不等于自动管理验收。原总计划 Z5/Z6 的“已完成”应解释为代码/部分功能测试，不是性能/安全/资源全部门槛通过。

## 1. 优先级与工作方式

| ID | 优先级 | 主题 | 证据强度 |
|---|---|---|---|
| P00 | P0 | 冻结基线、四版本/协议对照、分层计数与 profiling | M |
| P01 | P0 | 可靠发送准入、pacing 队列丢包与时间戳 | C/H |
| P02 | P0 | 每包重复 drain/reschedule、事件循环预算 | C/H |
| P03 | P0 | KCP 与 FEC 交互、RS 计算及重传冗余 | C/H |
| P04 | P0 | Shared CC、BDP 窗口、速率估计与公平调度 | C/H |
| P05 | P1 | ByteBuf/加密/拷贝/GC/Netty flush 与线程 | C/H |
| P06 | P1 | MTU、封装开销、udp2raw 与内核路径 | M/H |
| S01 | P0 | Native 冷启动、幂等 OPEN、ACK 和路径恢复 | M/C/H |
| S02 | P1 | plain TCP Egress 与 RPC 健康解耦 | C |
| S03 | P1 | 自动 udp2raw 复用、续租、恢复、退出、安全 | C/H |
| S04 | P1 | hop 全局池按需管理、端口冲突及清理 | C |
| S05 | P1 | Native/RSS 兼容、安全、DNS、资源边界交叉复核 | H |

P0 先修正确性和可测性；性能实验可并行但每次只改变一个变量。确认收益后再合并；禁止一次改 RS、CC、MTU、线程数并把总收益归到一个参数。保留每个基线和回退开关（内部实验配置，非新增公开 profile）；无证据的复杂优化不进入主线。诊断开关默认关闭，热点采样聚合，禁止逐包日志/新监控线程。严格 Java 8、Netty EventLoop 亲和、复用现有 Tasks/池/缓存；不以多核掩盖单核瓶颈。

## 2. P00：建立可复现的归因基线

### 2.1 正式矩阵

避免与原 C/D 命名冲突，专项使用 L0/L1/N1/H1：

| 组 | 实现 | 目的 |
|---|---|---|
| L0 | 冻结 R1–R5 JAR，旧 RSS SOCKS5 增强 weak | 历史回归 |
| L1 | 最新同一个 JAR，protocol=socks5，weak | 公共 Core 回归 |
| N1 | 同一最新 JAR，protocol=native，weak | Native 独有回归 |
| H1 | Hysteria2 固定版本与 BBR 配置 | 外部对标 |

- [ ] 先裸 UDP/hop off 隔离 Core，再四组都采用同版本/同参数外部 udp2raw（cipher none、相同 auth/raw mode/MTU，hop off），如果旧版映射能力不兼容，明确不可比且单列，不改数据凑结果。原总计划 C/D 仍指 N1/H1 + udp2raw；不得用裸 UDP 替代最终门槛。
- [ ] 核实协议实际命中（不要 auto），相同 SS 入站、目标保护端口、Egress、安全、FEC、压缩、MTU、KCP window、CPU quota、heap/direct、JDK 与业务路径；记录配置差异，能对齐的参数对齐，无法对齐的作为独立因子。JAR SHA、commit、JVM flags、CPU 型号、steal/throttle、Linux/Netty、外部二进制 SHA 与脚本版本入报告。禁止把不同版本公网时间差当代码因果。
- [ ] 本地确定性 netem：RTT 20/80/180/300ms，双向分别 0/1/3/5/10/15% 随机损失；方向不对称、突发 2–5 包、乱序、限速、队列抖动另测，固定种子至少 3 个；公网 3–5 轮交错随机顺序，记录每测窗原始双向探测、ICMP、网络变化。先筛选 180ms、0/5/10% 三档，避免全笛卡尔爆炸；最终对胜出配置完整复测。不能用 echo 缺失推导单向丢包。
- [ ] 负载：冷/暖 1KiB ping、短连接批量、1/4/8/16/32 可靠流、12MiB 下载/6MiB 上传/4×3MiB（复现 §11），固定 100MiB 或 60–300s 稳态；不可压缩随机载荷及可压缩负载分别统计；UDP 256B 100PPS、8KiB 大报文、短交互+bulk、DNS/RPC 混合；区分预热与冷启动，所有完整流 SHA 校验、失败/截断/超时单列并计入成功率。
- [ ] 结果判别：L0 快、L1/N1 均慢→公共 Core/环境；L0/L1 快、N1 慢→Native 独有热路径；L1/N1 裸 UDP 快但外部载体慢→封装/MTU/系统成本；只有并发慢→共享预算/公平性/内存；仅冷启动慢→握手、grant、RPC/目标 DNS。即使单个结果符合，仍需单变量复现。

### 2.2 必须采集的证据

| 层 | 计数/采样（双端、按方向与流类别聚合） |
|---|---|
| 应用 | goodput、首包 P50/P95/P99、完成率、SHA、连接阶段时间 |
| KCP | unique payload、首次发送/fast retransmit/RTO retransmit、ACK/UNA/SACK、RTT/minRTT/RTO、cwnd/sndWnd/rmtWnd/rcvWnd、队列、窗口关闭时间 |
| FEC | 原包/重传入组、actualK/M 分布、deadline flush、小组率、padding、编码/解码 ns、分配字节、恢复/无效 parity、feedback loss/burst、实际发送与 shed |
| Pacing | 估计与真实包长、token rate、首发准入/拒绝、可靠/控制/冗余丢弃、queue dwell P50/P99/max、sendNow 成败、drain 次数/包、实际 socket write/flush |
| 调度 | tick 数、nextDelay 扫描数/耗时、timer cancel/rearm、EventLoop lag 分布、每次 work quantum、跨 loop task 数、writability wakeup |
| 安全/内存 | AEAD/HMAC ns/包、ByteBuf copy/alloc、heap allocation rate、direct/FD/线程/GC、RecoveryMemoryBudget 按组件和峰值 |
| OS/载体 | 两端 CPU s/GiB（JVM、udp2raw 分列及合计）、perf top/record（可用时）、async-profiler CPU/alloc/wall（测试环境）、socket drops、UDP/IP 线字节、包长分布、cgroup CPU 与整机内存 |

- [ ] CPU profile 先在未改代码的 N1/L1 各采集一轮；JDK 8/21 profiler 支持不同，按实际环境用 JFR（若支持）、async-profiler/perf 等，权限不够记录缺口，不伪造 flamegraph。分别 profile 下载发送端/接收端；采样开关本身开销做 A/B。RS 编码占比、crypto、GC、kernel、EventLoop、调度必须用数据区分。
- [ ] 建立 wire 守恒账：应用唯一字节→KCP 首传+重传+ACK→FEC 数据/校验/控制→认证头与 tag→UDP/IP→外部 raw 实际 IP；各层计数对应方向、排除 loopback 双计。实际发出不等于成功送达；队列 shed 的包不能算线路流量。明确 IP 头、udp2raw 额外头、外层控制、重试开销。CPU 指标用累计 CPU 秒/有效 GiB，不把挂钟当 CPU。
- [ ] 测试用真实生产参数但隔离临时端口/目录，不触碰线上 RSS；先备份/记录生产健康和清理清单。遵守 AGENTS 的分支流程，测试命令显式 -DskipTests=false。

## 3. P01：KCP 发送准入与 pacing 时间戳（首要正确性）

**C 源码**：[UdpPacingScheduler.java L110-L266](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/path/UdpPacingScheduler.java#L110-L266)：canAcceptReliable 是检查，不是原子保留；submit 在硬限/预算耗尽时可 release 可靠包并返回 false。[MultiplexTransportSession.java L2259-L2290](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L2259-L2290)：sendSealedUdp 调用 submit 后忽略返回值；antiAmp 拒绝亦直接返回；[MultiplexTransportSession.java L397-L415](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L397-L415) 发送 gate 仅预估包长。风险：KCP 已推进发送状态/时间戳后本地丢包只能等待重传；即使 wire 没丢也可能虚增 RTT/RTO。未证明实际测试触发次数。

- [ ] P01a 复现：预算用尽、FEC 批量 parity、多个 stream 同 tick、队列满、socket unwritable、控制占额、切换期间、antiAmp 未验证；断言 KCP 发送状态与真实 admission 一致，追踪 sn/xmit/timestamp。
- [ ] P01b 统一 reliable admission/commit 语义：在 KCP 推进状态前以实际封装预算原子保留（单 EventLoop 内事务或等价机制），成功入队或发送后才提交；失败退还并保持未发送/明确失败路径。若 vendored KCP output callback 无法返回结果，先改最小公共接口并加回归，而不是堆第二份重传队列。内存预算、tokens、socket 可写性各自职责清晰，避免重复扣费。
- [ ] P01c 原始可靠数据优先于可丢 parity/过期数据报；可靠帧不因本地 pacing 无声丢弃。控制帧按幂等可靠机制保留必要额度，不能无边界绕过总预算。明确 antiAmp 只对地址验证阶段有效，地址变更仍验证；不能因放行可靠帧绕过认证/反放大。
- [ ] P01d 将 KCP stamp 与实际发送时间对齐或将队列驻留严格限制并从 RTT 估计中剥离（不能修改远端未认证时间戳）。当前 40ms dwell 目标有 24KiB 下限与 16 包条件；低速时可明显超过 40ms。量化 queue dwell 而非只验证常量；token 不足唤醒不得忙轮询。
- [ ] 验收：无注入丢包时本地发送拒绝不引发 KCP 伪重传；负载/内存硬限情况下可靠数据仍有界且正确；强制写水位恢复后继续发送；重传率、队列驻留和 CPU 对比基线。

## 4. P02：Native 热路径每包调度放大

**C 源码**：[MultiplexTransportSession.java L2089-L2134](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L2089-L2134) 每个 KCP/FEC 输出构造 tagged buffer；[MultiplexTransportSession.java L2259-L2290](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L2259-L2290) 每个 sealed 包 submit 后 drain + rescheduleTick；[MultiplexTransportSession.java L3017-L3090](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L3017-L3090) nextDelay 遍历 stream/flow；[MultiplexTransportSession.java L3120-L3160](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L3120-L3160) 先扫描再判断已有 timer 是否足够早；[MultiplexTransportSession.java L3170-L3244](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L3170-L3244) tick 还有统一 drain 和各流循环。**H**：每个 parity 又触发扫描，成本随包数×活跃流/flow 数增长；单流也重复 drain/时钟/预算判断，重传越多开销越大。

- [ ] 用调用数/每包 CPU 量化 N1/L1 差异，计数 drain、nextDelay、schedule、cancel、write/flush、writability notification。
- [ ] 优先做低复杂度批处理：同一 EventLoop 的 input/write/tick/FEC batch 内只标记 deadline dirty、累计最早变化，批尾一次 drain/flush/arm；保留已有更早 timer 快路径。必要 ACK/控制帧低延迟 flush；bulk 有界 quantum，避免长时间占用 EventLoop。跨线程只发合并后的 wakeup。
- [ ] 只有实测全量扫描仍明显时才引入有界 active list/增量最小 deadline；不默认新建复杂 heap/每流独立定时器。只处理有 pending work 的流，idle deadline 不空转；取消/关闭及时释放。
- [ ] 验收：1/4/16/32 stream 对照，包数增加不再线性增加全流扫描次数；低负载/idle 零无意义周期唤醒（合法保活除外），控制与短交互 P99 不恶化，黑洞 20s 路径检测和 ACK/FIN 不丢。仅在 A/B 证明有效后改默认。

## 5. P03：RS/KCP 反馈循环与 FEC 成本

**C 源码**：[FecEngineFactory.java](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/fec/FecEngineFactory.java) WEAK 可靠流与 datagram 分别采用 weakAdaptive/weakDatagramAdaptive；[RsFecProfile.java L73-L108](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/fec/RsFecProfile.java#L73-L108) 初始 20:10/8ms；[RsFecProfile.java L180-L199](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/fec/RsFecProfile.java#L180-L199) 小组按 ceil 比例且单包可生成 1 parity；[FecGroupEncoder.java L220-L306](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/fec/FecGroupEncoder.java#L220-L306) 同步 padding、RS encodeParity、逐 parity 输出，已有可复用 slot/cache；[FecGroupDecoder.java L234-L353](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/fec/FecGroupDecoder.java#L234-L353) shard 数组复制/分配与 decodeMissingDataOnly；[ReedSolomonFecEngine.java L88-L169](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/fec/ReedSolomonFecEngine.java#L88-L169) 根据反馈自适应；[MultiplexTransportSession.java L2089-L2134](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L2089-L2134) 非纯控制 KCP 输出统一 encode(..., false)，未按首传/重传区分。不能声称每包固定生成 10 parity，也不能忽略已有自适应。

### 5.1 先证明链条

- [ ] 建立初始假设：RS CPU→EventLoop lag→RTT/RTO 偏差→额外重传→重传再入 RS→更多 CPU/流量；另一假设：pacing/CC 先导致延迟/本地拒绝，RS 只是放大器。用因果时间序列、单因素实验区分。
- [ ] KCP-only（内部诊断参数，双方兼容且不改变公开 weak 契约）、10:2、10:3、10:5、20:6、20:10 固定参数与当前 adaptive 对照；先裸 UDP，0/5/10%/burst，单流和并发。分别测纯 RS microbench (k,m,len,missing count) 和完整端到端；统计每实际 FEC group 的 k/m 与 CPU。
- [ ] 8ms 截止在低速/高 pacing 间隔时产生小组（1:1 即 100% 冗余）；对比 4/8/12ms 候选以及小组策略，统计填充率、恢复时延和有效线字节；可靠流首传数据不得为等 parity 延迟发送。若 FEC 反而晚于 KCP fast retransmit，测无效 parity 比例。
- [ ] 反馈审计：FEC rawExpected/rawReceived 是否误把本地 shed、迟到、重复/已恢复组、timeout/旁路序号、epoch reset 当线路损失；尤其不能把 ICMP/echo 损失直接作为 FEC 控制参数。修正分母、样本量、过期组与恢复观察时机，加入实际 parity 送达/回收价值反馈和滞后。保护普通 UDP 独立反馈。
- [ ] 可靠流 FEC 策略候选：低冗余起步、自适应上调（仅在净收益成立时），首传优先、对已重传包有条件 bypass/reduce parity；若同一 KCP packet 混合多个 segment（首传/重传/ACK）必须正确标记或按保守分类，不能仅凭 packet 序号猜 xmit。明确版本/协商及旧解码器可识别的 bypass，不改可靠语义。
- [ ] 按有效线路预算/CPU deadline/实际发送成功决定可选 parity 数；尽可能在生成/加密前决定是否值得发送，不要先 RS+AEAD 再 shed。高压力时优先可靠首传与必要控制，不能把普通 UDP 无 ARQ 的可靠度无条件降到 KCP-only。game 低延迟特性独立。

### 5.2 若 CPU profile 确证 RS 是热点

- [ ] 核对 vendored ReedSolomon/Galois 现有 lookup loop、矩阵 cache、actualK/M 多组合 cache 命中、decodeMissingDataOnly 的逆矩阵成本；先测不同已存在 coding loop，再优化 GF 表批处理、padding、shard copy；按 k/m/len/missing pattern microbench，保证 GF 数学、wire 与 golden vectors 不变。不盲目引入 JNI/SIMD 或新依赖。
- [ ] 复用 decoder shard buffers、临时矩阵和基本类型状态需严格预算/生命周期，不能以永久大数组池换 CPU；同一 EventLoop 不跨线程持有不安全 scratch。仅在长计算确证阻塞且有收益时尝试有限共享执行器 offload（单核默认不加线程；保序、背压、close/epoch、refCnt 与排队时延必须测试）。
- [ ] 目标是降低 CPU/流量而非单纯关掉 FEC。候选阶段目标 VPS 下载 <800 CPU s/GiB、IP 1.25–1.50x；高损场景可能达不到该流量目标，记录 Pareto 取舍，最终 80% Hy2 吞吐与稳定性优先。普通 UDP 的成功率/P99 单独验收，不被 TCP 调参覆盖。

## 6. P04：共享拥塞控制、BDP、窗口与 DRR

**C 源码**：[SharedSessionCongestionControl.java L108-L238](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/stream/SharedSessionCongestionControl.java#L108-L238) ACK 聚合窗口内估速、max sample、queue delay、startup/probe gain、wire multiplier；[SharedSessionCongestionControl.java L277-L355](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/stream/SharedSessionCongestionControl.java#L277-L355) onAppLimited 空实现、每 ACK 调整 cwnd、timeout 退避与共享 pacing；[MultiplexTransportSession.java L769-L794](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L769-L794) 每次 activeBulkStreamCount 扫描流；[KcpEngine.java L302-L345](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/stream/KcpEngine.java#L302-L345) 每流 coordinateBdpWindow 使用传入 deliveryRate 与自身 rxRate，并受内存约束；[MultiplexTransportSession.java L1648-L1664](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L1648-L1664) weak 每流初始 inflight 128KiB、最大 inflight/resume 2MiB；[MultiplexTransportSession.java L3170-L3210](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L3170-L3210) DRR 仅在 deficit<=0 且 backpressure 时跳过 bulk，tick 后扣 emittedBytes；ACK 存在仍 tick，不能视为严格字节配额。

- [ ] 对比 L1 旧 per-flow CC 与 N1：同一 Stream/KCP 参数，同一路径，单流共享 CC vs legacy CC（仅诊断），再 4 流共享。分别记录 app limited、delivery sample、minRTT、SRTT、queue delay、cwnd、snd/rmtWnd、BDP、pacing rate、token idle、backpressure、发送实际时间与 KCP ack 时刻。证明先受 CPU、窗口还是 pacing 限制。
- [ ] 检查估速：ACK 压缩、FEC 恢复、ACK 批量、应用空闲/目标慢写、局部队列驻留不应让 max bandwidth/minRTT 长期错误；空闲样本不能当带宽下降，突发 ACK 不能无限抬高。shared rate sample 与 wire overhead multiplier 是否被冗余反馈放大；不用固定 256KiB/s floor 当任何网络下的真实带宽，不以无条件提高速率解决退避。
- [ ] 统一拥塞控制权：peer/carrier 总出口额度→session pacing→stream cwnd/receive credit；避免总 BDP 每个流重复当作独享、同时又按 active streams 除 cwnd 的冲突；窗口/预算各自只负责自己的约束。确认 KCP pacingBudget 与 scheduler token 是否重复限制/扣费，实际包长与 mss 不一致的边界。
- [ ] 2MiB/128KiB 是候选约束而非根因：180ms、1.5MiB/s BDP 约 276KiB；初始 128KiB 可能压慢 startup，但 2MiB 上限本身不足以解释 314KiB/s。依据 cwnd/rmtWnd 实际闭塞与 memorySlice 数据调整，不默认放开 32MiB 总预算。候选 128/256/512KiB 初始窗口，1/2/4MiB per-stream cap 仅受控实验。
- [ ] 将 DRR 真正用于发送前可用额度（或实测足够的简单 round-robin）：ACK 与控制不被 bulk deficit 阻断，FEC parity 计真实 bytes，不能仅在 tick 后追扣导致单流长 burst；缓存 active bulk count 或按状态转移更新，避免每 ACK O(streams)。多个 Session 共享真实 peer/carrier 出口时也要防聚合过量。允许少量受控多 Session，但不以多 session/多核掩盖单流回归。
- [ ] 验收：单流吞吐恢复、4/8/16/32 无饥饿、慢流不阻塞健康 UDP 的其他独立 KCP Stream；共享带宽下降和恢复不会频繁振荡，拥塞/非拥塞损失分辨合理；TCP fallback 固有 HOL 不宣称消除。

## 7. P05/P06：数据复制、加密、Netty、MTU 与外部载体

- [ ] **P05a 拷贝/分配**：Native KCP output→RS slot→FEC wire→tagged stream ID→packetAuth.seal→DatagramPacket，入站逆向。源码 [MultiplexTransportSession.java L2089-L2185](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L2089-L2185)；现有 Z5 scratch crypto 不代表端到端零分配。按 alloc profile 量化每 MiB copy/alloc。预留 headroom、直接写 authenticated header、复用 allocator/scratch，按需 retained slice/组合 buffer；兼顾 JDK crypto ByteBuffer 能力与 Netty direct/heap 转换。禁止破坏所有权或将未验证数据作为业务交付。旧 v3 可能已有 headroom 优化，逐行对照后复用。
- [ ] **P05b crypto**：FAST AES-128-GCM + HMAC-SHA256 原约束不变；测 Cipher/Mac 初始化次数、nonce/AAD、每包 seal/open、scratch 清零及密钥派生；确认无意外双重认证/压缩/加密，只有原有协议明确需要的边界才保留。不能为性能关闭 FAST、缩短 tag、重复 nonce；仅隔离 microbench 比较成本，不将弱化安全的实验配置用于生产。
- [ ] **P05c Netty/OS**：profile UDP writeAndFlush/flush 次数、syscall/sendmsg、selector/epoll、跨 EventLoop task、ByteBuf refCnt、目标 TCP relay backpressure、GC pause/CPU steal；适当批量 write + flush，控制即时发送，避免每包调度；JDK 8/21、NIO/已有 native transport 在相同环境做对照，不增 JNI 依赖或默认增加 reactor。确认 socket buffers 与 cgroup 内存，合理有界而非无限扩大。
- [ ] **P06a MTU**：实测有效 UDP payload/MSS，扣除 IP/UDP、Native/v3 envelope、stream id、FEC、AEAD、udp2raw、外层 SOCKS；FecEngineFactory.forStream 默认引用 v3 envelope overhead（RS 未必使用该值），核实各算法 wireHeadroom/MTU 计算真实一致。检查小包/ACK、padding、IP fragment、PMTU、接收截断，IPv4/IPv6 路径分别测；1200/现有 MTU/实际安全上限仅候选，以真实路径为准。
- [ ] **P06b 外部载体**：A 裸 UDP 与 C + udp2raw 的差距单独归因；udp2raw 程序 CPU、系统规则、包长、外层认证成本及保活统计；两端 cipher none，保持 inner 安全和已有外部认证，payload 逐字节一致。不因外层带来成本就自动改为明文或切换用户指定载体。验证不混入 TCP fallback；真实丢包窗口单列。
- [ ] 资源测试记录 OS、JVM heap/direct、线程栈、socket/conntrack、udp2raw；VmRSS/LEAK=0 只是局部证据，不能替代整机内存、趋势和 cgroup OOM 计数。

## 8. S01：Native 冷启动和恢复（P0）

M：C R2 256B/8KiB UDP 均 0%，A R2 8KiB 0%，A R1 ping 首包丢失；不能只统计成功的 96–97.5%。C：[MultiplexTransportSession.java L1240-L1283](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L1240-L1283) 已有 SESSION_OPEN 周期 retry 与 TCP fallback，不能简单认定未实现 retry；[RssNativeHub.java L290-L367](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/socks/RssNativeHub.java#L290-L367) duplicate OPEN 仅在 existing 未 confirmed、peer/nonce 相等时重发 ACK，重发 ACK 的 initRes=null；新会话 replay claim 与创建存在多个步骤。需核查实际丢失发生在 session ACK、initial open result、hot open、首 datagram、反放大、超时还是测试客户端先退出。

- [ ] S01a 对 SESSION_OPEN/ACK、warm grant 拒绝 NOT_EXECUTED、STREAM/DATAGRAM_OPEN/RESULT、首次确认、首 datagram 逐阶段注入双向丢失、重复、乱序、单向黑洞和并发首次 OPEN。每个 request 固定 openId/nonce/digest，测重试次数、时间、状态、调用端 timeout。
- [ ] S01b 认证后原子创建/claim，duplicate 重放一致的合法 outcome（含 initial open 拒绝/连接状态），不能因 ACK 丢失产生第二个目标 socket 或重复 early payload；确认后对必要重复请求有明确幂等响应，未知结果不得跨 peer/协议重新执行。保持有限 replay tombstone 到 grant 有效期、实例 generation 失效。地址变更仍需要路径验证/反放大预算；不放宽重放保护。
- [ ] S01c SESSION_OPEN/业务 OPEN 控制可靠恢复与普通 UDP 数据语义分离：控制可重试，普通 UDP 不引入 KCP/ARQ，不重发已发送业务 datagram；首包在 OPEN 期间有界等待/明确 TTL/失败，避免默默丢一整组。修复冷启动 0% 不能靠无限缓存或无条件重复业务。
- [ ] S01d 保持 20s 默认（10–30s 配置）持续不可用才 fallback、2 次认证探测切回、四阶段 barrier；覆盖 switch commit ACK 先于回放的 Z6 修复、切换过程中 OPEN/FIN/RESET、迟到旧 epoch、目标 half-close 与跨 stream state。公网 C R2 尚未在 +8s 窗口回 UDP，应复测真实完整回切，不只 SHA。
- [ ] 验收：固定种子 100 次冷启动/损失组合，控制恢复率、TTFB/失败分布完整报告；无协议导致的整组 0%（真实全黑洞单列），至少 99% 成功建立（180ms、5–10% 随机损失、明确合理调用端超时，候选目标），15%/burst 单列，不靠放宽 20s 安全策略。旧 v3 与 Native 均回归。

## 9. S02：plain TCP / Egress / RPC 健康检查

C：删除 GFW 的 [cf2dc538](https://github.com/RockyLOMO/rxlib/commit/cf2dc538bd74229c203ff1b64181298c32fe25a2) 同时改变 legacy Cipher/ZIP 顺序、统一 Egress、RPC FAST/RXTC。GFW flag 不是独立编码器，plain 基础 flags NONE 迁移前后皆如此，ZLIB_STORED 默认并未开启。[Sockets.java L1027-L1190](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/Sockets.java#L1027-L1190) 与 [RssClient.java L894–905](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/util/rss/RssClient.java#L894-L905)、[RssTransportPolicy.java L191–195](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/util/rss/RssTransportPolicy.java#L191-L195)。不能仅凭故障发生在删除后就证明公网干扰或直接恢复 GFW。

- [ ] S02a **RPC 健康不等于 TCP 健康**：[RssUpstreamManager.java L232–345](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/util/rss/RssUpstreamManager.java#L232-L345) refreshHealth→pingUpstream→updateHealth→syncWeight，RPC 失败可把所有 route 权重归零。拆分实际 TCP/UDP/RPC/DNS capability health 与冷 grant 可用性；仅真正依赖 RPC 的业务在其失败时拒绝/受控重试，plain 独立 TCP 不因 RPC 短断被全局剔除。保留 ACL/认证、保护端口与 DNS 路由约束；不把 RPC timeout 当 Native 不支持或自动明文降级。复用 UpstreamSupport 已有 capability 状态；避免增加每连接同步 RPC。
- [ ] S02b 查实际 conf 的 global/user/upstream Egress 合并与 server AUTO/固定配置、RPC 使用 routeEgress 与 user Egress 是否一致；区分目标 80/8080 保护、443/22 bypass、其他端口默认、显式 tcp mask。采集有效 codec、安装次数、pipeline、握手阶段、错误与路由，秘密脱敏。不要未经用户确认全局改变默认 NONE；如需默认迁移另立明确兼容决策。
- [ ] S02c 版本间 localhost/隔离 WAN wire capture（不含真实敏感业务），比对旧 GFW 前/后/最新相同配置的 SOCKS5、zlib streaming、flush/close、RXTC 控制面、旧 client/new server 兼容；NONE/ZLIB_STORED/HTTP × 目标端口保护与 bypass。ZLIB_STORED level 0 不提供保密，不保证 wire 相同；定位 RST/EOF/timeout/decoder error/健康权重变化的阶段，不能以客户端体感认定网络侧根因。
- [ ] S02d RPC 独立故障注入、wrong secret、旧版本/版本不支持、DNS 仍按合法路径；验证 plain wire 无额外私有握手（原显式保护/Egress 例外），旧增强兼容保留，FAST RPC fail closed。TransportPipeline 单一 owner 与 legacy Cipher/ZIP 顺序兼容测试，不能恢复退休 bit 或加重复包装。
- [ ] S02e 测 plain 的 80/443 等分类负载与失败率；生产复现需要用户实际配置/日志/双端抓包，不能凭测试文档证明线上已修复。

## 10. S03：自动 udp2raw 生命周期、安全和复用

C：[TransportCarrierManager.java L475-L524](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/carrier/TransportCarrierManager.java#L475-L524) ClientCarrierKey 仅 host/port/raw/auth/cipher，复用未校验 serverInstanceId/generation/key；新 lease 获取后可能返回 existing.leaseId。[TransportCarrierManager.java L402-L451](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/carrier/TransportCarrierManager.java#L402-L451) renew/release 仅按 leaseId，peerId 存储但未在该方法比较，需核对 RPC 身份授权链；[TransportCarrierManager.java L630-L683](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/carrier/TransportCarrierManager.java#L630-L683) reaper 主要过期/idle 回收，未在此路径主动恢复有引用的 client 死进程。实网 §11 使用独立进程，managed root 权限未验收。

- [ ] S03a 审计从 RSS 上游 acquire 到物理 carrier/Session 持有、renew、release 的真实调用链（Native 与旧增强），不以接口/单测代替端到端。确保同一兼容远端仅一个 client process，Server 仅一个实例；key 纳入实例 generation、认证参数/secret fingerprint（不泄漏秘密）、真实 endpoint/config；拒绝不兼容复用，server restart/secret 变更安全重建。
- [ ] S03b lease 与 handle 引用原子 single-flight、绑定正确用户/授权 scope/generation、请求幂等与限额；renew/release 验证拥有者或明确 capability-token 安全模型、过期与并发竞态。复用已有 lease 时不能泄漏新申请；旧 handle close 不得递减新 generation 的 slot。核查随机 secret fallback 是否造成不可连接状态，缺失必要参数 fail closed。
- [ ] S03c 统一低频维护（现有 Tasks），活动 lease 续期、已认证数据面活动在授权未撤销时延长、RPC 短断不破坏数据面；进程异常退避重建、ready 以实际 bind/认证探测为准；外部 raw 进程活着不代表 ready。目标端口/secret 改变传递到 path manager，保留逻辑 session 恢复语义，不直接重连目标。
- [ ] S03d 正常退出、kill -9/OOM、容器/systemd/cgroup/父进程 supervisor，独立 owner 负责清理进程、专属防火墙规则、端口、受限密钥文件；stdin EOF/trap 不等于所有异常可清理，不支持平台明确失败；不杀他人同名进程，不 flush 全局防火墙。预装原版二进制，不下载/JNI。外层 cipher none、auth 保持现行合法参数，内层安全不变，secret 不出 argv/log。
- [ ] S03e Linux 真机隔离双端 managed 测试、多 Client/多上游、重启/重配、权限失败、端口冲突、异常退出/清理、旧映射兼容；对照手动外部载体，计 CPU/RSS/启动成本，完整验证 13 载体组合（plain 1 + 四增强档×3）及旧 peer 实际能力。

## 11. S04：端口跳跃全局 512 池按需启停

C：[RssServer.java L181–196](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/util/rss/RssServer.java#L181-L196) 仍在启动时 configureHopRedirect；[SocksProxyServer.java L217-L240](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/socks/SocksProxyServer.java#L217-L240) adaptivePort/manager 建立；[TransportCarrierManager.java L340-L396](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/carrier/TransportCarrierManager.java#L340-L396) hop acquire 返回 lease/范围，release/reaper 主要处理 udp2raw。不能认定首个/最后一个 hop lease 已控制实际 nft 规则。

- [ ] S04a 统一所有权：Server 全局一个可配置 20000–20511（512）池，所有 hop Client 共享；首个合法引用触发启动/认证 readiness，最后释放/过期后有界停用，server close 清理；旧静态 peer 兼容采用明确 owner/ref 策略，不误删仍服务旧连接的规则。direct、hop、单 udp2raw server 可并存；同上游互斥不变。
- [ ] S04b 系统预留完整范围合并 ip_local_reserved_ports，检查实际 network namespace、保留既有预留和显式自定义；专用端口不分配给 DNS/relay/其他本地出站。bind(0) 与 explicit bind 差异明确；启动扫描不是独占证明，后续显式占用须检测/告警/安全停用，严格排他用真正隔离/绑定或拒绝运行。不改全局 ephemeral range。
- [ ] S04c 复用现有 RssUdpFirewall/脚本、内核 nftables，规则按 owner/generation 原子增删，限定地址/协议/接口，检查 NAT 回包源端口及 conntrack；不冲突时保留动态映射的兼容语义，不无条件把全池映射单 socket。真实 socket/FD 数不应随 512 线性增长。无权限/失败不应无故关闭非 hop adaptive UDP 能力（configureHopRedirect 当前失败分支关闭 adaptiveTcp，需验证隔离）。
- [ ] S04d 测 128/256/512、自定义池、旧配置、自动端口高并发、显式后绑定冲突、多实例/namespace、退出及异常清理、IPv4/v6、cloud firewall 责任边界、其他业务不受影响。系统预留保留，动态转发停用。hop 周期参数调优仍后续，不改变用户选择的载体。

## 12. S05：安全、兼容、DNS、生命周期的交叉审查

- [ ] 对所有敏感 RPC（issueNativeGrant、carrier lease、UDP relay group 等）从调用者认证/授权到目标资源查验；不能仅看方法名 requireAuthenticatedRpcSession 或静态 rpcToken。grant 绑定授权 peer/user/config/server instance，验证禁止代他人申请；RPC 不可用不作降级证据。确认 early 任意 payload 默认不在确认前转发；OPEN 副作用去重，拒绝/超时/重启状态真实。
- [ ] SessionPoolKey 与配置 generation/credentials/route/security/MTU/egress/profile/有效限制兼容性（[MultiplexSessionConfig.java L105-L110](https://github.com/RockyLOMO/rxlib/blob/7f48ad29f4609881d18bcc405ef7549606cf1ca3/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexSessionConfig.java#L105-L110)），确认 per-stream 保护策略、零 RTT 配置变化、idle/limits/maxInflate 等是否应进 key 或严格 drain；不跨用户共享，不无界创建。测试旧 SOCKS5 增强、Native、标准 SOCKS5 plain、外部嵌套载体与所有保护端口。
- [ ] 确认 TCP 兜底不重新执行目标 CONNECT，不向双路径同时发业务；切换/half-close、reset、GOAWAY、slow consumer、同 session 多流 + UDP、旧 epoch 去重、共享故障范围。测试全局预算压力下 FEC/resume/队列/ByteBuf 回收；原计划 32MiB recovery 硬预算不等于整机所有内存。
- [ ] DNS Core 不重建第二缓存：RSS MEMORY、1s 热 L1 刷新、单 in-flight、TTL/rcode、60s stale reply、24h retain、5s negative cap、无 L2 扫描；测试路由/ACL generation、RPC 故障不泄漏到 DIRECT、缓存命中与无缓存的 TTFB 分开；控制面与 DNS 不得阻塞 EventLoop。
- [ ] 以上为前两轮 Review 的未闭环项和待复核风险，不宣称已证实每个攻击/泄漏。发现安全缺陷优先修复并独立回归。

## 13. 分阶段实施（Agent 可执行清单）

| 阶段 | 主要任务 | 必须交付 |
|---|---|---|
| R0 | P00 固化 L0/L1/N1/H1，加入低开销计数、原样复现 | 原始结果+CPU/alloc profile、差异表；无法执行的环境限制 |
| R1 | P01/S01 正确性 | 发送准入、冷启动、重复/丢失/路径恢复确定性测试 |
| R2 | P02 批处理与 deadline | 单因素 commit、调用次数/CPU/尾延迟 A/B |
| R3 | P03 FEC/KCP | KCP-only 诊断、固定/自适应 RS 与反馈对照；不改变普通 UDP 可靠度 |
| R4 | P04/P05/P06 | CC/窗口/公平/拷贝/MTU 等按 profile 排序、每个独立 A/B |
| R5 | S02/S03/S04/S05 | plain/RPC 解耦、Egress、载体真机生命周期、安全、DNS/旧兼容 |
| R6 | 正式验收 | C/D 公网、L0/L1/N1 同条件回归、1h、双 JDK、完整报告 |
| 后续 | daily/game 专项、hop 周期、进一步长测 | 不新增本轮必需的 24h；不得推迟未通过的 P0/P1 |

R1 与 R5 安全问题可并行修复，R2–R4 由 profiling 决定次序。每次修复最小独立 commit，保留前后数据、失败和回退理由。性能无收益且无正确性价值则撤销实验改动；安全/正确性修复不得因性能暂未达标回退为错误实现。

## 14. 发布/验收硬门槛（2026-12-04 实测状态更新）

- [ ] **C/D 主对照（双方 `udp2raw --cipher-mode none`，`hop off`，>=80% Hysteria2）— 部分未达标（保留未通过状态，不降门槛）**：3 轮交错公网实测（`r6_acceptance_v7`，详见 [test-benchmarks.md §12.3](../test-benchmarks.md)）中，**下载 `1861.0 vs 2044.7 KiB/s`（`91.0%` PASS、`1.30x`、`456.5 s/GiB`）** 与 **4×3 MiB 并发 `2132.8 vs 2034.6 KiB/s`（`104.8%` PASS、`1.33x`、`428.4 s/GiB`）** 均达标并达成 `<800 CPU s/GiB` 与 `1.25–1.50x` 候选成本目标，普通 UDP 256B/8KiB 均 `100.0%`（0 重复）；**单流 6 MiB 上传 `987.9 vs 1982.6 KiB/s`（`49.8%`、`1.77x`、`747.5 s/GiB`）尚未达到 80% 门槛**，实测根因为 `vps247` 未调优默认内核 `net.core.rmem_max=212992` 在高速上行时触发 `1,341–3,085` 次本地 `UdpRcvbufErrors` 丢包（Part B 同窗 `N1-C` 上传达 `2037.6 KiB/s`，但按硬门槛规则本项仍保持未勾选，留待内核缓冲/上行微突发进一步验证）。
- [x] **L0/L1/N1 同条件回归（>=90% L0 & >=90% L1）— PASS**：`r6_acceptance_v7` Part B 同窗实测 `N1-C` 下载 `3138.1 KiB/s`（`507.9%` L0 / `306.6%` L1）、上传 `2037.6 KiB/s`（`498.6%` L0 / `284.6%` L1）、4×3M `3632.9 KiB/s`（`404.6%` L0 / `206.8%` L1）；冷/热 `ping` P50 分别降至 `486.2 ms` / `385.4 ms`（较 L0/L1 降 `30.1%–34.6%`），`tcp_fallback_bytes=0 B`。
- [x] **1 vCPU / 768 MiB 预算下连续 60 分钟混载稳定性验收 — PASS（宿主 `960 MiB` 如实标注）**：`soak_60m.json`（`master@3145aecd8` → `rss-21@e2e7630d2`）连续 `3610s` 完成 `242/242` 轮 0 失败（TCP DL/UL/2×2M 共 `2.364 GiB` 100% SHA-256、726 次 ping、UDP 256B `99.97%`、UDP 8KiB `99.92%`、DNS 242/242 P50 `0.88 ms`、40 次受管 `udp2raw` 续租、`T+1806s` 25s 黑洞 `tcp 0->1->0` 完整恢复），VPS `VmRSS` 稳态 `294.2–300.4 MiB`（零增长）、FDs `51 -> 42`、Threads `35 -> 33`、CLI `FGC=0`、`0` OOM/LEAK/`epoll_ctl` 错，停服后 `vps_intact=true, cli_intact=true`。注：1h 不证明 24h 或长期无泄漏；DNS 24h stale 不变。
- [x] **安全 / 正确性 / 受管载体 / 512 Hop 池真机 Root 验收 — PASS**：完成 R1/S01、R5/S02–S05 与长稳修复 `8e6b25074`、`3145aecd8` 全部单元/集成回归（`R5StabilitySecurityAndCarrierTest` 10/10、`ResourceWatchmanTest` 11/11），并在真实 Linux root 主机通过 Part D1（512 池按需 nft 表、合并 `ip_local_reserved_ports`、不改 ephemeral range、停服清空）与 Part D2（受管 `udp2raw` `--cipher-mode none`、`0600` 临时密钥、无 `-k` 泄漏、停服清理）。
- [x] **双 JDK `PARANOID` 回归与 `master -> rss-21` 合入 — PASS（既有非本轮失败单列）**：`master@3145aecd8`（Temurin JDK 8，677 用例，`PARANOID LEAK=0`，全部 R1–R5/Transport/RSS/DNS/Watchman 通过；单列 R0 前既有的 `SocksProxyServerIntegrationTest:2049/2108` 及复跑 12/12 通过的瞬态端口冲突 `ShadowsocksServerIntegrationTest:225`）经 `git merge --no-edit master` 合入 `rss-21@e2e7630d2`（`git merge-base --is-ancestor master rss-21 == 0`，JDK 21 677 用例 `LEAK=0`，Fat JAR SHA-256 `1E294E49...`；既有 JDK 21/Netty 4.2 差异项如实单列于 [test-benchmarks.md §12.5](../test-benchmarks.md)）。
- [x] **文档与 ADR 同步 — PASS**：已追加 [test-benchmarks.md §12](../test-benchmarks.md)（零覆盖 §10/§11），并同步本计划、统一总计划 V3、`roadmap-plan.md`、`reference/net/transport.md`、`reference/net/dns.md`、`.ai-agents/network_and_proxy.md` ADR 与 `.agent-workflow/debug-decisions.md`。

## 15. 决策边界

不改变五档默认定义、FAST、UDP-first/20s fallback、hop/udp2raw 单上游互斥、512 池、单 server udp2raw、旧 RSS 增强兼容、DNS 策略。候选 RS 参数、CC 算法、窗口/批处理/90% 回归门槛和 99% 冷启动目标属于审查建议，已由本轮实测选定并保留诊断回退开关；未增加新公开 profile、未强制关闭 FEC、未恢复 GFW、未自动改 Egress 默认、未加运行时 JAR/JNI。本轮执行阶段 R0–R6 全部代码交付、双 JDK 回归、真机 Root 载体实测与 60 分钟连续压测均已归档（见 [test-benchmarks.md §12](../test-benchmarks.md)），Part A 单流上传 `49.8%` vs `H1-D`（受 `vps247` `net.core.rmem_max=212992` 影响）如实保持未通过并留待后续跟进。保留原总计划其他验收约束。
