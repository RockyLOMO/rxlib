# RSS UDP-first 第二轮 Review：架构收口、可靠性与 GFW 清理计划

> 2026-12-02；审查基线：[master 1742055](https://github.com/RockyLOMO/rxlib/commit/17420555967437f59106f4a18d8ea595ac9661a9)；实施提交：`b46521a06`（R1）→ `d4fab500b`（R2）→ `730da5505`（R3）→ `ebceb558a`（R4）→ `cf2dc538b`（R5）→ `b4939c8c5`（真实 WAN 冷黑洞超时与 `authSecret` 日志脱敏补丁）。
> 本文承接 [20261201 UDP-first 重构计划](20261201-rss-udp-first-kcp-udpspeeder-plan.md)。16 项代码与架构审查缺口（01–16）已全部完成落地，并通过双 JDK（Temurin JDK 8 / OpenJDK 21）Netty `PARANOID LEAK=0` 回归及 `rssClient ↔ vps247 (182.255.85.247)` 真实高丢包公网对比实测（详数据见 [test-benchmarks.md §10](../test-benchmarks.md#10-2026-12-02--rss-udp-first-第二轮-review-加固r1r5双-jdk-paranoid-回归与-rssclient--vps247-真实公网对比实测)）；**尚未执行的长期项**（`1 vCPU / 768 MiB` 24h 长稳、外置 `udp2raw` 真实进程抓包、多随机种子 100 MiB 长流）仍显式保持未勾选。

## 1. 目标与最终契约

只保留五个独立 profile，plain 不增强、不增加 UDP over TCP 兜底。KCP 是 TCP 字节流的可靠传输层，FEC 是其下方的独立 UDP 抗丢包层，不是用 KCP 替换 FEC。

| Profile | TCP 业务在健康路径 | 普通 UDP 业务在健康路径 | UDP hop | udp2raw | TCP 兜底 | 优先级 |
| --- | --- | --- | --- | --- | --- | --- |
| plain | 原生 TCP | 原生 UDP | 不支持 | 不支持 | 不新增 | 保持现状 |
| daily | KCP + 自适应 XOR | 自适应 XOR | 可选 | 可选 | 支持 | 省流量、低 CPU |
| weak | KCP + 自适应 RS + BDP | 自适应 RS（本轮收口目标） | 可选 | 可选 | 支持 | 延迟稳定、持续吞吐达标后降低流量和 CPU |
| game-fec | KCP + RS 2:4 / 1ms | RS 2:4 / 1ms | 可选 | 可选 | 支持 | 低延迟第一 |
| game-replication | KCP + 自适应多倍发包 | 自适应多倍发包 | 可选 | 可选 | 支持 | 低延迟第一 |

- 现状：weak TCP 用 weakAdaptive()，普通 UDP 用 weak20x10()；表中的统一自适应是目标，不是当前状态。
- daily 继续复用原 AdaptiveUdpFec XOR 逻辑；weak 换 RS，不叠加 XOR；两个 game 独立，不互换、不叠加算法，使用相同 KCP 参数和载体做 A/B。
- 端口跳跃与 udp2raw 互斥，默认均关闭。增强档每档三种合法载体，加 plain 共 13 种。udp2raw 为已部署的可选外部载体，不增加 Java 依赖或由 rxlib 启动进程。
- 四个增强档 UDP 正常时，业务、ACK、重传、握手及该数据面的控制均优先走 UDP；不得为增强会话预建原生 TCP 锚点。UDP 活跃期间不得通过 TCP 补包。仅明确 UDP 不可用才按需建立 TCP；恢复后切回 UDP，旧原生 TCP 释放。TCP/UDP 业务路径互斥，认证探测和切换控制除外。
- 普通 UDP 不经 KCP，不自动可靠重传；TCP fallback 时仅 RSS 私有跳内封装为 UDP over TCP，RSS Server 到实际目的地仍是原生 UDP；不改变 plain、外部 SS、标准 SOCKS5 协议。底层 TCP 的 HOL 不能消除。
- 删除 TransportFlags.GFW，统一出口编码到 EgressCodec/EgressConfig；保留业务压缩、端口保护、FAST 安全、DNS 路由和 SS 用户限速的独立语义。

## 2. Review 问题总表

| ID | 优先级 | 问题 | 验收关键词 |
| --- | --- | --- | --- |
| 01 | P0 | TCP anchor 尚未移除 | TCP 被阻断且 UDP 可用时正常建连 |
| 02 | P0 | 切换 COMMIT 未确认即发送、重试耗尽无明确收敛 | epoch 一致、零双主、无重复交付 |
| 03 | P0 | pausedInbound 无界积压 | 接收背压、全局预算 |
| 04 | P0 | 普通 UDP 未接入真实路径管理 | 四增强档 UDP over TCP 及恢复 |
| 05 | P1（与 03 同批完成） | 内存预算检查后分配、forceReserve | 分配前原子预留 |
| 06 | P1 | weak TCP/UDP FEC 策略不一致 | 统一策略框架，独立采样 |
| 07 | P1 | FEC/复制仅事后计费、出口 pacing 不完整 | 实际线速约束 |
| 08 | P1 | 固定 sndWnd/rcvWnd 限制 BDP | 字节/分片窗口协同 |
| 09 | P1 | 健康检测偏客户端本地 KCP 活跃 | 下载、普通 UDP、单向故障 |
| 10 | P1 | FIN/RESET/fatal 回调未完整接入 RSS | Socket 级生命周期 |
| 11 | P1 | UDP bind/解析失败后无法重建 | 自动恢复载体 |
| 12 | P1 | 探测 RTT 先清状态后匹配 | 正确 RTT 样本 |
| 13 | P1 | GFW 遗留 enum 与 pipeline 分支 | 全仓引用清理 |
| 14 | P1 | 出口编码未完全统一 | EgressConfig 唯一入口 |
| 15 | P1 | FecEngine 与 RSS 普通 UDP 双套适配 | 同一算法实现、独立状态 |
| 16 | P1（安全门槛，发布前必过） | RPC 安全迁移需核对 | FAST 显式启用、fail closed |

## 3. P0：架构与可靠性

### 3.1 独立 UDP 会话（01）

证据：[AdaptiveTcpHandler.java L178–261](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/rss/tcp/AdaptiveTcpHandler.java#L178-L261) 依赖 ctx.channel() 安装 stream/port；[AdaptiveTcpStream.java L167–200](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/rss/tcp/AdaptiveTcpStream.java#L167-L200) 的 TcpPath.connect 仅回调已有 tcpOut，disconnect 为 no-op。当前是 TCP 锚定会话 + UDP 优先数据传输，不是真正独立 UDP-first。

- [x] RSS 私有增强入口引入独立逻辑 Session 生命周期与 UDP listener/认证握手；复用 UdpFirstProtocol 的现有能力，核查其真实入口调用，不重复新造协议。Session 注册、目标 CONNECT/relay 创建、profile/MTU/载体协商应可由认证 UDP 完成。
- [x] 将可靠流/数据报、路径管理、会话密钥、offset、定时器从原生 TCP Channel 解耦。可使用逻辑 Channel 适配现有 Netty pipeline；不要为代码目录整齐而整体重写 RSS。
- [x] TcpPath.connect 真正按需异步 dial，带 deadline、失败退避与取消；TCP fallback 通过独立入口认证绑定已有 session/epoch；切回 UDP 确认后关闭备用 TCP。旧 TCP Channel inactive 不应关闭正常 UDP 会话。
- [x] 移除增强流健康路径上的 TCP warm pool 与依赖 TCP anchor 的协商；保留 plain 现有预热池。控制面独立 RPC（NodeRegistry 等）与增强数据面的必要协商明确区分，不擅自删除所有全局 RPC。嵌套标准 SOCKS5 UDP ASSOCIATE 必须的外部 TCP 控制连接属于载体约束，应独立记账，不宣称物理零 TCP。
- [x] 新版本显式协商，保持 plain wire 行为；两端同步升级，不兼容增强端明确失败，不能静默退回旧 hybrid TCP repair。
- 验收：直连 RSS/固定映射场景，双端在未建立任何增强业务 TCP socket 时完成认证和 TCP/UDP 业务；TCP 端口完全阻断而 UDP 正常，仍可建连、下载、游戏；已有 TCP anchor 关闭不影响 UDP；UDP 首连黑洞按 10–30 秒门槛后才 dial TCP。

### 3.2 路径切换屏障（02）

证据：[TransportPathManager.java L1115–1219](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/transport/core/path/TransportPathManager.java#L1115-L1219) 客户端 READY 后 sendSwitchCommit 随即 commitSwitch；L1458–1467 重试耗尽只清 waitingCommitAck。UDP COMMIT 丢失/乱序可能使双方 epoch/状态不一致。

- [x] 保留单一协调者；明确 PREPARE/READY/COMMIT/COMMIT_ACK 的发送方/接收方状态，验证 session、单调 epoch、target、challenge、offset 及认证。重复控制帧幂等；不得接受未授权路径/旧 epoch 的提交。
- [x] 进入切换阶段冻结旧路径的新业务出队、FEC deadline 和 KCP 重传出口；可靠未确认字节保留在有界 resume buffer，普通 UDP 按 TTL 丢弃过期报文。
- [x] 客户端等待有效 COMMIT_ACK 再开放新路径业务；对端可通过新 epoch 确认状态进入接收准备，避免 ACK 与业务乱序导致不可恢复的丢失。明确 ACK 之前双方何时允许发送/接收、缓存的上限以及可靠重传行为。不能仅换一行代码就认为双边提交问题已解决。
- [x] COMMIT/ACK 丢失时同 epoch 幂等重试/状态查询；重试耗尽明确失败并重新同步或关闭会话。不得直接清标志留在不一致状态，也不得在未确认情况下退回旧 epoch 恢复双主。
- [x] TCP 失败/切换连接超时、双方同时检测故障、close/FIN 与切换竞态有确定处理。必要时显式关闭逻辑连接，不能假称无损切换成功。
- 验收：逐项丢弃 PREPARE/READY/COMMIT/ACK、连续丢失到重试上限、乱序/重复、旧 epoch 延迟包、TCP 中途断开；双向 SHA-256 完整、无重复交付、无跨路径新业务重叠；无法达成一致时有界失败。

### 3.3 接收背压（03，与 05 同批）

证据：[AdaptiveTcpHandler.java L349–374](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/rss/tcp/AdaptiveTcpHandler.java#L349-L374) autoRead=false 时 pausedInbound.addLast；KcpEngine drain/StreamResumeBuffer.acceptInbound 仍可推进 offset。当前未见 pausedInbound 的字节硬上限。

- [x] 接收队列、pausedInbound、decoder、上层待交付数据建立明确 per-session/global byte cap；不能把 KCP ACK 当成业务已消费。区分协议接收 ACK、可靠保管/可恢复 offset、实际交付上层的 offset；只有已可靠保管且不会因切换丢失的数据可推进对端释放 resume buffer 的累计 ACK。
- [x] 上层不可写/暂停消费时停止从 KCP 无限 drain，借接收窗口通告零窗口/有限额度实现远端背压；缓冲释放后立即恢复窗口通知。UDP 读循环、ACK、探测、切换控制继续处理，不因旧 TCP AutoRead 直接丢 UDP。
- [x] TCP fallback 同样受有界缓冲与 Netty writability 控制；不因无法写入就丢可靠字节。所有 ByteBuf 的所有权、release、失败取消与 close 走同一契约。
- 验收：慢消费者、停止读 60s、并发 8/32/更多连接、恢复消费，内存不无限上涨、发送端可观察背压、控制包正常、恢复后完整性一致。

### 3.4 普通 UDP 接入路径管理（04）

证据：[RssDatagramHandler.java](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/rss/udp/RssDatagramHandler.java) 仍直接处理 FEC/复制与 UDP socket；TransportPathManager 已有 sendNativeDatagram/sendTcpDatagramFrame，但核心层单测不能证明 RSS 实际入口已接入。

- [x] 四增强档普通 UDP 会话接入共享路径管理与双向健康检测；不经 KCP。共享实现不等于 TCP 流和 UDP 数据报共享有序队列或必须共享故障域。
- [x] 兜底用带长度、会话/目标、TTL 的认证 TCP 数据报帧；维持现有目标路由、UDP association、压缩/分片/加密及入口用户限速；仅在 RSS 私有跳内转换载体，出口到最终目标仍用 UDP。
- [x] 保留数据报边界、去重与有限 TTL；禁止 ARQ/历史包重发，限制排队与 TCP HOL。切换时过期包丢弃，不与可靠字节流混队；fallback 中不承诺游戏低延迟。
- [x] plain 不增加健康检测、额外头、KCP、FEC、TCP fallback；UDP 不通仍保持原行为。不要把此缺口误判为 plain 的 bug。
- 验收：使用真正 RSS Client/Server + SS UDP 入口做 Echo，四增强档 UDP 黑洞后走 TCP 且出口仍为 UDP，恢复切回原载体；plain 黑洞不建 TCP；普通 UDP 不产生 KCP 重传，切换不重复交付，TTL 有效。

## 4. P1：资源、性能与生命周期

### 4.1 原子内存预算（05）

证据：[KcpEngine.java L222–263](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/transport/core/stream/KcpEngine.java#L222-L263) canReserve 后分配，循环末 sync；[RecoveryMemoryBudget.java L129–175](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/transport/core/stream/RecoveryMemoryBudget.java#L129-L175) syncTo 可 forceReserve，不能保证 32MiB 硬限。

- [x] 每次新增实际占用前 tryReserve 原子预留，失败背压或拒绝新工作，异常回滚，所有权移交避免双记账或漏记账。不能依赖事后 forceReserve 突破硬限。
- [x] 统一覆盖 KCP send/recv/reorder、resume、FEC 编码/解码/矩阵缓存、pausedInbound、pendingWrites、待发队列及持有的 ByteBuf 实际容量；预留必要控制面小额度，避免全局数据预算耗尽时 ACK/窗口更新无法发出。
- [x] 32MiB 为候选全局 recovery budget，不等于整机 RSS 上限；同时限制会话数、单会话及 peer 占用。预算释放时能唤醒被背压会话，防止永久饥饿。过载不触发 TCP fallback。
- 验收：多 EventLoop 并行抢占预算、单次大 write、异常/切换/关闭、慢消费者；硬限不突破、计数归零、无泄漏（24h 单核 768MiB 整机长稳见 §6 R6-b 待执行）。

### 4.2 weak 自适应 FEC（06）与统一 FecEngine（15）

证据：[AdaptiveTcpStream.java L254–264](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/rss/tcp/AdaptiveTcpStream.java#L254-L264) daily 用 XorFecEngine，weak 用 weakAdaptive；[RssDatagramHandler.java L223–229](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/rss/udp/RssDatagramHandler.java#L223-L229) 普通 UDP weak 固定 weak20x10，daily 直接 AdaptiveUdpFec。[XorFecEngine.java](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/transport/core/fec/XorFecEngine.java) 内部复用旧 XOR 算法。

- [x] 建立统一 FecEngine/factory、profile 参数来源及 per-direction 会话状态。TCP KCP 数据包和原生 UDP 数据报共同使用 XOR/RS/Replication 的单一算法实现；无需共享 FEC 分组、序号、反馈、缓存或有序队列。控制 ACK 默认不等 FEC；必要的控制冗余单独计费。
- [x] RssDatagramHandler 保留协议适配、数据报边界与业务 codec，FEC 编解码/反馈/flush/deadline/去重/统计收口至统一接口；daily 继续复用 AdaptiveUdpFec，不机械删除核心；game-replication 保留现有自适应复制语义并收口实现。
- [x] weak 保留 20:10/8ms、低 CPU 10:5/8ms 对照基准；普通 UDP 引入按方向丢包、burst、恢复收益、实际 padding、字节/CPU 预算的 RS 自适应。允许分别调阈值：TCP 有 KCP 补偿，原生 UDP 无可靠重传，不能盲目共用降档阈值或直接在少样本时关 FEC。干净链路减少冗余；严重丢包评估 20:20，不能永久高冗余。
- [x] game-fec 与 game-replication 共享 KCP、路径和 MTU 参数，分别统计。首包立即发送；不为凑组阻塞原始包；同等 deadline delivery/P99 下选择更低成本，不能在测试中自动互换 profile。
- 验收：同样输入、profile、反馈条件的编解码正确性；clean/burst/随机高丢包/非对称/小组超时；普通 UDP 恢复率和 P99 不因降冗余明显退化。TCP/UDP 不串组、不串会话、不叠 FEC；旧实现被替换后仅删除无调用的适配层。

### 4.3 线路统一 pacing（07）

证据：[TransportPathManager.java L788–829](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/transport/core/path/TransportPathManager.java#L788-L829) chargeParityOrCopy 后仍直接 udpPath.sendUdp，记账不等于发送调度。

- [x] 在最终 UDP carrier 出口实施有界 pacing scheduler，将 KCP 新数据/重传、FEC parity、复制、ACK、probe、实际封装开销纳入预算，避免重复收费；按实际外层 wire bytes 调度，不能只统计业务字节。
- [x] 优先短交互/控制及截止时间，bulk 公平调度；game 首包即时、冗余短期限，过期可丢弃冗余/不可靠包；不得丢可靠数据而不通知 ARQ。控制额度受独立限速，不能被 bulk 饿死或无限绕过。
- [x] KCP send timestamp/RTO 与真实发包时间协调，避免将长时间待发误判为网络 RTT/丢包；限制 queue dwell、burst 和全局出口排队；保留现有 BDP 控制，不盲目重写成 BBR/Brutal。共享 socket/多会话不能独占无限带宽。
- 验收：限制带宽 + burst FEC/复制 + mixed traffic，抓包核对实际线路速率、P99、排队时间和重传；真实拥塞下退让，不以增加全部冗余换取虚假吞吐。

### 4.4 BDP 与 KCP 窗口（08）

证据：[KcpProfileParams.java L49–107](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/transport/core/stream/KcpProfileParams.java#L49-L107)：daily sndWnd/rcvWnd 256/512，weak 512/1024，game 256/512；weak maxInflightBytes 2MiB 不等于实际 2MiB 在途，受 sndWnd、rmtWnd、cwnd、MSS 约束。假设 MSS=1100B、RTT=300ms，512 分片理想上限约 1.88 MB/s，尚未计协议/丢包开销。

- [x] BDP = deliveredRate × SRTT，字节窗口转换成 segment 数，再按会话/全局预算、对端 advertised window、KCP wire 字段、cwnd 与 pacing 上限收口；区分 queued bytes 和 inflight bytes。
- [x] 先通过实测确定 512 是否瓶颈；比较 512/1024/2048 候选，惰性扩容、有界缩容及滞回，不预分配大窗口，不通过关闭拥塞控制无限发包。
- 验收：模拟 400ms/10% 丢包与公网 `rssClient ↔ vps247` 10 MiB 下载验证通过；多随机种子 100 MiB 长流归档见 §6 R6-b。

### 4.5 双向路径健康（09）、UDP 重建（11）、Probe RTT（12）

证据：[TransportPathManager.java L1392–1416](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/transport/core/path/TransportPathManager.java#L1392-L1416) 客户端本地 KCP pending 驱动探测/切换；[AdaptiveTcpHandler.java L202–261](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/rss/tcp/AdaptiveTcpHandler.java#L202-L261) DNS/bind/attach 失败标为 deterministic；[PathHealthMonitor.java L124–159](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/transport/core/path/PathHealthMonitor.java#L124-L159) onAuthenticatedProbeAck 先清 pending 时间再匹配，正常探测 RTT 样本不可达。

- [x] 两端均监控上下行活跃度：可靠未确认、预期响应/下行下载、普通 UDP 最近业务与可观测会话活动；客户端协调切换，服务端可发认证探测及健康通知。不能把纯本地无 pending 误认为下载会话空闲；真正 idle 不持续探测或触发兜底。
- [x] 默认 20s，允许 10–30s；仅活跃且主动探测失败、持续无有效认证回包才尝试 TCP；任何有效当前路径回包重置故障窗口。高丢包、慢速、窗口满、FEC 失败、CPU/内存压力不触发。单向黑洞需双边诊断与协调，仍有有效回包的一侧不得单方强制 fallback。
- [x] DNS 超时/临时 bind/attach/接口变化与确定性 UDP 不支持区分；有界重试并重建 socket/注册/外部映射连接，清理旧 timer、路由及失效的 deterministic 标志。TCP fallback 中按 5s 起退避至 30s、抖动探测所选 UDP 载体，连续 2 次独立认证挑战成功再进入切换；不自动更换为未配置载体。
- [x] 修复 RTT 顺序：先校验 outstanding challenge 和时间戳，计算 RTT，再清除 pending 状态；无匹配/重放不得污染 RTT；健康更新与挑战匹配分开。真实数据回包与探测 ACK 乱序时保持正确统计。
- 验收：纯下行下载、单向普通 UDP、空闲会话、双向/单向黑洞、随机高丢包、临时 DNS/bind 失败后恢复、hop 失效/恢复；RTT 单测精确覆盖匹配、超时、重复、乱序（外置 `udp2raw` 真实进程重启验收见 §6 R6-b）。

### 4.6 FIN / RESET / fatal 生命周期（10）

证据：[AdaptiveTcpStream.java L203–222](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/rss/tcp/AdaptiveTcpStream.java#L203-L222) Listener 只实现 data/state/writability，未见完整 remote FIN、RESET、fatal 回调接入。

- [x] 将 onStreamRemoteFin/onStreamReset/onFatalError 传播至 RSS 逻辑 Channel；remote FIN 只关闭相应读取方向，保留另一方向；不依靠物理 TCP anchor 的 EOF 表示 UDP stream FIN。
- [x] FIN 按 offset 有序交付、重复幂等、切换中续传；RESET 明确终止，不误当成功 FIN。close/half-close/flush barrier 的 deadline 与 UDP 兜底阈值协调，不能在正常慢链路上静默丢未确认数据；异常时 promise 明确失败。
- 验收：真实 Socket 双向 half-close、先 FIN 后回响应、FIN/ACK 丢失、切换中 FIN、reset/fatal、慢 consumer、超时关闭；无挂起、无重复 EOF、无 ByteBuf/timer 泄漏。

## 5. P1：删除 GFW、统一出口编码及 RPC 安全（13/14/16）

### 5.1 现状与删除范围

用户确认 org.rx.net.TransportFlags#GFW 不再需要：原本用于最外层 zlib 格式包装，现在统一 EgressCodec。源码上 GFW 还控制压缩 Handler 与 Cipher Handler 的顺序，不能只删除 enum 或把所有 GFW 直接替换成 ZLIB_STORED。

| 位置（1742055） | 当前用途/处理 |
| --- | --- |
| TransportFlags.java L23 | GFW(1 << 14)，已删除；其他 flag 数值保持，保留 `RETIRED_GFW_BIT` 拒绝旧 bit |
| Sockets.java L1052–1100、L1158–1190 | `g` 分支已移除，非 core 顺序统一先压缩后加密 |
| RssServer.java L127、L242 | 已拆分出口 `EgressConfig`/业务压缩/`FAST` 安全 |
| RssUpstreamManager.java L962、L968 | 已迁移至纯 TCP `RXTC` + `SecurityMode.FAST` AEAD + `EgressConfig` |
| RssTest、TransportCoreTest、SocksProxyServerIntegrationTest、RssLightweightAndRpcOptimizationTest | 已全部清理 GFW 并保留原测试意图 |
| 全仓配置、文档、序列化/数值 flag 解析、其他公共调用 | 全仓搜索清零，解析 `"GFW"` 或 `0x4000` 显式抛 `IllegalArgumentException` |

源码：[Sockets.java](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/net/Sockets.java#L1052)、[RssServer.java](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/util/rss/RssServer.java#L127)、[RssUpstreamManager.java](https://github.com/RockyLOMO/rxlib/blob/1742055/rxlib/src/main/java/org/rx/util/rss/RssUpstreamManager.java#L962)。

- [x] 先盘点所有客户端/服务端 pipeline，明确 outbound 从 tail 到 head、inbound 从 head 到 tail 的实际顺序；保留业务真实压缩与独立安全语义。旧 GFW+CIPHER_BOTH 未必实际装 zlib，不为原本无包装的入口凭空添加包装。
- [x] 出口编码只通过 EgressConfig/EgressCodec，NONE / ZLIB_STORED（RFC1950 level 0）/ HTTP，AUTO 仅服务端；不借 COMPRESS flag 实现外层包装，不恢复旧 RSZ preface，不重复压缩/重复加密。保留现有 HTTP 模板与内外层配置继承规则。
- [x] 业务 COMPRESS_READ/WRITE/BOTH、CIPHER_READ/WRITE/BOTH、TLS、RSS_PSK_AES 本轮不要求整体删除；若后续有明确无用引用再单独审查，不能牵连普通 TCP/RPC 公共调用。
- [x] EgressCodec 当前主要是 TCP stream 出口，不能把连续 zlib 或 HTTP stream handler 机械安装在 UDP datagram 上。健康 UDP path 保持数据报 codec/MTU 语义；未来 UDP egress 需单独设计，不在本轮擅自扩展。
- [x] 保留 plain 协议行为：对原先受 GFW 影响的合法 plain/RPC/非 RSS 配置建立前后对照。必要 wire 变更明确版本和两端升级说明；旧数值 bit/旧字段的迁移或拒绝规则显式定义，不允许静默变为错误 codec。完成迁移与回归后删除 GFW 枚举、分支、引用及旧文档。

### 5.2 RPC 控制面安全门槛

当前 RssServer 与 RssUpstreamManager 已完成 R5 迁移（移除 `GFW + CIPHER_BOTH`，显式启用 `FAST` AEAD）。

- [x] 逐项核对 pooled/stateful RPC Client、Server、nested SOCKS5、relay 创建/密钥返回、敏感方法、NodeRegistry/其他公共入口，列出实际 authSecret/enableEncryption/securityMode、业务 token、旧 cipher、出口编码与 wire 协商。
- [x] 必须保护的私有控制面显式使用 FAST（AES-128-GCM + HMAC-SHA256），设置非空 authSecret、enableEncryption=true；空密钥、错误密钥、协议/套件降级、认证失败 fail closed，启动或建立 facade 前校验；minPoolSize=0 与热更新同样适用。
- [x] 区分传输密钥、业务 token、UDP data-plane secret；不使用公开默认密钥、不记敏感值（`TransportConfig.authSecret` / `RssClientConf.rpcAuthSecret` / `nodeService.authToken` 均已 JSON 脱敏）。确认实际加密/认证已经接管后，才清理冗余 legacy cipher 配置；不影响用户明确配置的合法 RSS 数据面保护/绕过规则。
- [x] 端到端验证正确密钥、错密钥、空密钥、重放、协商失败、UDP Relay 敏感操作、pool 与 stateful、实际 pipeline 与抓包；不能以 enum FAST 或 sensitiveMethods 名称作为加密已启用的证据。

### 5.3 分层职责

| 层 | 职责 |
| --- | --- |
| Compression | 业务压缩 zlib/LZ4，按现有端口/收益策略 |
| Reliability | TCP 业务 KCP、resume offset/FIN；普通 UDP 不经过 |
| FEC | XOR / RS / Replication，独立于 KCP |
| Security | FAST、认证、端口保护与 anti-replay |
| Path | UDP 主载体、TCP fallback、健康检查及 epoch |
| Egress | 外层 TCP NONE / ZLIB_STORED / HTTP / Server AUTO |

上表为职责划分，不意味着所有层在两种载体上强制存在或有完全相同的编码顺序。实际 pipeline 顺序以认证边界、现有 wire 契约及端到端测试为准；UDP parity/恢复不能绕过认证。出口包装不等于安全，也不等于业务压缩。

## 6. 推荐实施次序（独立 commit）与落地状态

- [x] **R1（`b46521a06`）**：03+05 `RecoveryMemoryBudget` 分配前原子 `tryReserve`（移除无界 `forceReserve` 突破硬限）与 KCP 接收背压、12 `PathHealthMonitor.onAuthenticatedProbeAck` RTT 采样顺序修复；JDK 8 `PARANOID` `29/29` 通过，`LEAK=0`。
- [x] **R2（`d4fab500b` + `b4939c8c5`）**：01+02 独立 UDP-first 会话（`RssUdpFirstSession`/`RssUdpFirstHub`/`RssUdpFirstChannel`，健康路径零预建业务 TCP socket）、四阶段 `PREPARE/READY/COMMIT/COMMIT_ACK` 切换屏障与重试耗尽确定收敛、09 双向活跃探测、10 half-close/FIN/RESET/fatal 生命周期传播、11 瞬态 UDP bind/DNS 失败自动重建；并在真实 WAN 冷黑洞测试后补齐 `RssRuntime.createShadowToInConfig` 本地跳超时预算（覆盖 `udpDeadTimeoutMillis`）；JDK 8 `PARANOID` `54/54` 通过，`LEAK=0`。
- [x] **R3（`730da5505`）**：04 增强普通 UDP 接入真实路径管理与 UDP-over-TCP 兜底（`RssUdpFirstDatagramRelay` / `SocksUdpUpstream.UdpFirstDatagramBridge`，`plain` 不受影响）、06+15 统一 `FecEngineFactory`（XOR/RS/Replication 单一算法实现、独立方向状态，`weak` 普通 UDP 自适应 RS）；JDK 8 `PARANOID` `45 passed, 1 skipped`，`LEAK=0`。
- [x] **R4（`ebceb558a`）**：07 统一 carrier 出口 `UdpPacingScheduler` + `SendBudget` 双桶实际线字节计费、KCP SACK/Karn RTT bootstrap 与 busy-spin 修复、08 动态 BDP `sndWnd`/`rcvWnd`（`512 -> 2048` 惰性扩容与滞回）；JDK 8 `PARANOID` `34/34` 通过，`LEAK=0`。
- [x] **R5（`cf2dc538b` + `b4939c8c5`）**：13 删除 `TransportFlags.GFW`（保留 `RETIRED_GFW_BIT = 1 << 14` 显式拒绝并清理 `Sockets.java` `g` 分支与全部测试）、14 统一 `EgressConfig` 单一出口入口并修复非 SOCKS `flags == null` 漏装缺陷、16 `FAST` fail-closed RPC 安全（`verifyHelloAuth`/`verifyHelloAckAuth` 拒绝空 secret、启动/创建 facade 前置校验含 `minPoolSize=0`、`RssSupport.resolveRpcAuthSecret` HMAC-SHA256 派生、`RssServer`/`RssUpstreamManager` 移除旧 `GFW+CIPHER_BOTH`、修复 `AdaptiveTcpHandler.isPhysicalTcpWritable()` 写水位自锁死锁、`TransportConfig.authSecret` JSON 脱敏）；JDK 8 `PARANOID` 14 类全通，`LEAK=0`。
- [x] **R6-a（双 JDK 打包 + 真实公网对比 + 文档更新）**：`master` 合并至 `rss-21`（`git merge-base --is-ancestor master rss-21 == 0`），OpenJDK 21 `PARANOID` 回归全通（`85/85`, `1 skipped`, `LEAK=0`）并打包可运行 Fat JAR；完成 `rssClient ↔ vps247 (182.255.85.247)` 真实高丢包公网对比实测（Direct WAN / Hysteria2 / 旧版 Dec 1 RSS / 新版 R1–R5 RSS、零 TCP socket 实证、正常 UDP 100 PPS、`nft` 冷黑洞 TCP+UDP 兜底与恢复、双机清理核验），同步更新 `docs/rss-transport.md`、`docs/test-benchmarks.md`、`docs/roadmap-plan.md`、`docs/reference/net/core.md` 与 `.ai-agents/network_and_proxy.md`。
- [ ] **R6-b（尚未执行的长期/外置载体项）**：Linux `1 vCPU / 768 MiB` 整机 **24h 长稳压测**、外置独立进程 **`udp2raw` 实机抓包对照**、公网 3–5 固定随机种子 **100 MiB 长流**多轮交错压测（留待专项窗口执行，不标完成）。

## 7. 测试与上线门槛

当前仓库 [test-benchmarks.md §9](https://github.com/RockyLOMO/rxlib/blob/1742055/docs/test-benchmarks.md#L311) 记录 JDK8/21 共 27 类、287 项通过（另 5 项跳过），PARANOID LEAK=0；这是仓库历史记录，本次没有独立重跑。公网 Hysteria2 A/B、udp2raw 实机及单核 768MiB 24h 尚未验收。

| 类别 | 必测内容 |
| --- | --- |
| 真实 RSS 路径 | plain、四增强档 TCP/UDP；UDP 可用但 TCP 封锁；UDP 黑洞按门槛兜底；恢复释放 TCP；外部 SS/SOCKS5 不注入私有帧 |
| 切换故障 | 四阶段控制逐项丢失/重排/重放、连续失败、单向黑洞、TCP 中断、切换中 FIN/RESET；SHA-256、epoch 一致、零双路径业务发送 |
| 载体 | 13 个合法组合实际传输及非法组合拒绝；udp2raw 外层开销与 CPU 单计，不将 faketcp 当原生 TCP fallback；hop 端口切换、MTU、热更新、缓存隔离 |
| 网络模型 | RTT 50/150/250/400ms，独立双向 0/1/5/10/20/30% 丢包，burst、乱序、非对称、限带/拥塞；3–5 固定随机种子 |
| TCP 性能 | 单流 100MiB / 60–300s，并发 1/8/32，冷/热、上下行、混合交互；旧版、新版、KCP-only、Hysteria2 BBR/Brutal |
| UDP/game 性能 | 1–1000 PPS、短包/近 MTU、冷启动、真实业务 trace；deadline delivery、P50/P95/P99/Max、jitter、loss |
| 安全/兼容 | GFW 全仓清理、NONE/ZLIB_STORED/HTTP/AUTO 双端匹配、外层只包装一次、业务压缩独立、FAST fail closed、旧 plain 行为 |
| 资源 | JDK8/21、Netty PARANOID、慢消费者、多 EventLoop 预算竞争、heap/direct/RSS、1vCPU/768MiB 24h soak |

- 硬性：plain 不新增增强资源或 wire 开销；UDP 健康时增强会话原生 TCP 数据/repair 为零，非必要 TCP socket 为零；无跨路径业务发送；可靠流不重复、不丢失；原生 UDP 不经 KCP；内存预算不突破；控制面不降级。
- weak：原用户实测旧 weak 约 100KB/s、Hysteria2 约 1–2MB/s；目标同条件有效吞吐 >=80% Hysteria2，延迟稳定后尽量降低双向实际 IP bytes/goodput 和 CPU seconds/GiB。先锁定真实网络档位的 P99 与完成率约束，不能以丢慢包或大量额外线路字节达标；不保证必然达到。
- daily：保持省流量及低 CPU 目标，在相同完成率/延迟约束下与旧 XOR 对照；不以 TCP fallback 降成本。
- game：game-fec/game-replication 在同一 KCP 参数、载体、网络条件下分别出报告；延迟优先、兼顾 deadline delivery，不能只报告成功包的 P99；同等效果选更低流量/CPU，不自动合并两个档。
- 指标补齐：会话/载体/path/epoch、有效 UDP rx age、probe RTT、真实 TCP dial/close、fallback/recovery、switch retry/fatal、offset/FIN、paused/pending/recovery bytes、预算拒绝、KCP sndWnd/rmtWnd/cwnd/inflight/RTO、pacing queue dwell、raw/parity/copy/padding/recovered bytes、实际 IP bytes、CPU/内存。标签有界，不逐包记录或使用 session ID 作永久标签。
- 发布前所有 P0 及安全/资源硬门槛必须关闭；P1 性能优化以数据决定。不新增依赖、不大范围重写其他模块。本轮文档仅规划，未修改 Java/POM、未运行测试、未执行远程压测。

