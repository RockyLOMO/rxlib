# RSS weak 上行性能差距归因、三载体对照、资源预算与运行时加固专项计划 V2（2026-12-04）

> 基线 master d19d2e495cc8604866db95f6ab043902d0d80a31。承接 20261202 统一 V3 总计划及 20261203 R0–R6 性能回归专项；只收口剩余问题，不重做 Native 架构。最新性能 JAR 为 a2a132b5f，60min 稳定性 JAR 为 master@3145aecd8 合入 rss-21@e2e7630d2；两者不是同一制品，最新 IPv6 与部署变更尚需回归。以最终候选同一制品完成验收。
>
> 用户最新决策（2026-12-04，覆盖旧总计划和 R0–R6 的 768 MiB 设计基线）：RSS Server 仍为 **1 vCPU / 896 MiB OS 整机内存**；RSS Client 不受 Server 单核/低配约束，按 **RSS Client 整体资源 <4 GiB** 设计，以吞吐、延迟、CPU、流量、稳定性和实际内存的边际收益选择预算，而不是默认占满 4 GiB。预算示例：2 GiB 已接近性能平台时，只增加约 128 MiB 安全余量（2176 MiB），不盲目扩大到 4 GiB。MB/GB 在本计划内统一按 MiB/GiB 表述；weak 优先稳定吞吐，再省流量、降 CPU，game 优先低延迟。保留 plain、daily、weak、game-fec、game-replication 五档及旧 RSS SOCKS5 增强；Native Scheme B 独立 KCP Stream、0-RTT 安全边界、UDP-first、FAST AES-128-GCM + HMAC-SHA256、普通 UDP 无 ARQ、DNS Core、外部 udp2raw cipher none、Server 单实例、hop 全局 512 端口（20000–20511）、单上游 hop/udp2raw 互斥、1h 验收（不恢复 24h soak）。DNS 24h stale 设计不因长稳时长改变。
>
> V2 新增强制 RSS 与 Hysteria2 双方均使用 128 个端口的 hop 对照（关闭 udp2raw），与裸 UDP 和原 udp2raw C/D 形成三载体矩阵，优先验证上传问题是否由 udp2raw 引起。128 仅为同条件实验范围，生产默认 512 端口不变。实施开始时同步 AGENTS.md、总计划的当前资源设计基线、部署 preset 和验收工具；保留历史测试的真实 768/960 MiB 记录，不把旧测试改写成 896 MiB 实测。本次仅更新本专项计划。
>
> 证据等级：M=仓库已有测量（非本次执行），C=直接阅读源码确认的行为，H=待证实假设。性能风险与已验证线上根因严格区分；不能由相关性宣布唯一根因。优先小修、单因素对照、保留现有性能收益。

## 0. 资料及基线

- [20261202-rss-native-0rtt-transport-dns-core-unified-plan.md](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/docs/plan/20261202-rss-native-0rtt-transport-dns-core-unified-plan.md)、[20261203-rss-native-weak-performance-regression-and-stability-plan.md](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/docs/plan/20261203-rss-native-weak-performance-regression-and-stability-plan.md)、[test-benchmarks.md L500-L629](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/docs/test-benchmarks.md#L500-L629)、[AGENTS.md](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/AGENTS.md)。
- 新增部署提交 31bb53ec（按需 hop map、fixedUdpPort）、1b339eb4（启动 managed udp2raw）、18003676（IPv6 host 括号），d19d2e49 README；以上没有重新证明性能达标。
- 现有 R1–R6 有效成果保留：可靠发送准入/预算预留，批量 drain/flush，重传旁路 FEC、轻量自适应 RS、Schur 解码，Shared CC app-limited、SACK flight、RTT seed、微突发 pacing、Native OPEN 幂等，plain/RPC 解耦，carrier/DNS、半关闭和 MemAvailable 修复。不要为单次波动推翻。
- 项目附件《UDP端口跳跃优化.txt》实际只有先前生成文档的提示与不可解析文件占位，没有可读取的具体优化条目；本计划 hop 约束基于上述已读源码、历史计划及用户已确认的决策，不声称吸收附件中不存在的内容。

## 1. 性能差距：量化与证据边界

### 1.1 正式 C/D（M）

§12.3 Part A，3 轮交错，双方外置 udp2raw cipher none，hop off，12MiB 下载 / 6MiB 上传 / 4×3MiB 下载。探测 RTT 176.8ms，15 个 ICMP 无丢包、200 个 UDP echo 全到，仅证明该探测窗未观察到损失，不能代表全程无损。

| 指标 | Native | Hy2 BBR | 比例/差距 |
|---|---:|---:|---:|
| DL KiB/s | 1861.0 [1745.7..1886.4] | 2044.7 [1701.6..2067.1] | 91.0%，PASS |
| 4DL KiB/s | 2132.8 [1564.6..2195.8] | 2034.6 [1988.5..2410.8] | 104.8%，PASS |
| UL KiB/s | 987.9 [645.5..1093.9] | 1982.6 [1789.3..2171.8] | 49.8%，FAIL |
| DL VPS CPU s/GiB | 456.5 | 428.4 | +6.6% |
| 4DL VPS CPU s/GiB | 428.4 | 434.3 | -1.4% |
| UL VPS CPU s/GiB | 747.5 | 308.9 | 2.42× |
| DL / 4DL / UL Native IP 放大 | 1.30 / 1.33 / 1.77x | 本表未列对应 Hy2 值 | 上传最高 2.59x |

上传达到 80% 至少需 1586.1 KiB/s（按本次 Hy2 中位），比目前提高 60.6%，不是简单增加 30%。达到同等吞吐需约 2.01×。CPU s/GiB 高不等于瞬时 CPU 满载：若统计边界一致，987.9 KiB/s × 747.5/1048576 ≈ 70.4% 单核；Hy2 1982.6 × 308.9/1048576 ≈ 58.4%。这是由中位数据推导的近似，不是配对实测利用率，不含未纳入的外部进程/内核成本。

### 1.2 不同场景交叉证据

- Part B（L0/L1/N1 同窗，但非 Part A 同一组三轮）：旧 R1–R5 / 当前 SOCKS5 增强 / Native 下载 617.9 / 1023.6 / 3138.1 KiB/s，上传 408.7 / 716.0 / 2037.6，4DL 897.9 / 1756.9 / 3632.9。Native 已领先旧增强，保留 Scheme B。Native Part B 上传 IP 2.14x，即高速也可能浪费流量。
- Part A v5→v6→v7 UL 相对 Hy2 75.0%→59.8%→49.8%，同时调整过 burst、probe gain、flush；测窗不同，不能由趋势证明 R4.16 回归。v5/v6/v7 需同条件复跑。
- R0 高损测窗 N1-C DL 299.3 KiB/s、3485 s/GiB、3.74x；R3 auto DL 1435.2 KiB/s、423.3 s/GiB、1.71x（另一个高损测窗）。证明优化方向有实测支持，但 R6 正式三轮为较干净线路，不能宣布 weak 高损目标全部通过。
- 60min 242/242 轮零业务失败，2.364GiB SHA 一致，DL 中位 2597.1、UL 1528.3、2DL 2575.3 KiB/s；短流与空闲混合，不能替代持续饱和上传。平均 VPS JVM+udp2raw 34.4% 单核，非峰值/持续满载能力；宿主 960MiB，JVM RSS 294–300MiB，不是原 768MiB 或新 896MiB 硬限通过。
- Part B 热 GET P50 385.4ms、冷 486.2ms；与历史 Hysteria2 约 187–193ms 不同测窗，提示额外约 1 RTT 级控制等待，非严格延迟比。DNS P50 0.88ms 但 P99 421.82ms，应追踪 RPC/cache miss 与调度，不把 DNS 尾延迟当成传输 RTT。

## 2. 优先级与假设排序

| ID | 优先级 | 原因/任务 | 证据 |
|---|---|---|---|
| U00 | P0 | 测量口径、线路、版本、资源与阶段耗时 | M/C |
| U00a | P0 | RSS/Hy2 裸 UDP、udp2raw、128-port hop 三载体对照 | M/H |
| U01 | P0 | Server socket 接收队列溢出、内核 rmem clamp | M/C，最强线索 |
| U02 | P0 | udp2raw loopback 二次聚集微突发、pacer/flush | C/H |
| U03 | P0 | 客户端发送超出单核 Server 接收服务率，CC 未识别接收压力 | H |
| U04 | P0 | 16KiB burst 与亚10ms tick、token 利用率及控制额外突发 | C/H |
| U05 | P0 | KCP ACK/fastack/RTO、FEC 与反向控制反馈 | C/H |
| U06 | P1 | 接收事件循环、64KiB allocator、crypto/RS、目标 TCP 写背压 | C/H |
| U07 | P1 | BDP/window/恢复缓存、短流与长期 CC 稳定性 | C/H |
| U08 | P1 | MTU/包长/外部封装和真正 CPU/线字节成本 | C/H |
| U09 | P1 | 冷/热 OPEN、连接 TTFB 与 DNS 尾延迟 | M/H |
| S06–S11 | P0/P1 | 上轮 Review 遗留、安全/资源/部署 | C/H |

先完成 U00/U00a 三载体归因，再验证 U01–U05，再由 profile 决定 U06–U09 是否需要改代码。不直接把 Hy2 QUIC/Go 与 Java/KCP 语言差异当归因；Hy2 版本/CC、UDP 收包实现及外部 raw 参数要用实际制品确认。

## 3. U00：测量冻结、方向拆分、对照矩阵

- [ ] 固化当前可发布 JAR SHA、代码 SHA、JDK、Netty NIO/epoll、CPU/cgroup/内存、生产 vs bench 参数、udp2raw 二进制及 raw/auth/cipher mode、Hy2 BBR 版本与 MTU。复测最后 3 个 pacing 版本（65372f84/5449223c/a2a132b5）及最新制品，不能将新旧测窗直接归因。记录临时目录/端口/清理，不触碰生产服务。
- [ ] 保留四组 L0/L1/N1/H1 旧增强/新增强/Native/Hy2；优先用 N1/H1 完成 U00a 三载体六组交错对照，L0/L1 保留回归；另做受管与外置 udp2raw 一致性。原 C/D 仍保留为外置 udp2raw 历史及正式对照，新 hop 对照为同等重要的独立验收项；不以 hop 的好结果掩盖 udp2raw 上传不达标。旧版本不支持的能力标 N/A，不能默默换 wire。
- [ ] 先同一隔离服务器测上/下行分别 6/12MiB（复现旧）、100MiB 或 60–300s 连续流，单流/4并发，再做同时双向满载与 UDP/DNS 混合。暖会话和冷会话分开，明确 throughput 分母是否含 OPEN/HTTP headers/EOF/重试；在客户端和服务端以 monotonic clock 标阶段，不能直接相减不同机器未同步时钟。
- [ ] 确定性 RTT 20/80/180/300ms，方向分别注入 0/1/3/5/10/15% 损失与 2–5 包突发、乱序；先180ms 的0/5/10% 三档筛选，最终 3–5 固定种子。实网 3–5 轮随机交错，每轮记录方向性探测与 CPU steal/softirq/生产背景流量。避免 100MiB 全排列，先筛再复测。
- [ ] 每组完整 SHA、实际成功率、P50/P95/P99、吞吐 min/median/max、配对比值与置信范围（样本少不作强统计推断）。不能只选快轮；0% 数据报与失败/超时单列。将环境变化和代码变化分开。
- [ ] 全路径观测：客户端 KCP→pacer→UDP write→客户端 udp2raw→公网 raw→Server udp2raw→loopback UDP→Netty→认证/FEC/KCP→目标 TCP。分别计包数、时间间隔、p99/最大 burst、实际 payload、排队时延、丢弃与 CPU；只在测试启用抽样抓包/trace，禁止生产逐包日志或记录真实业务明文/secret。
- [ ] CPU s/GiB 分 JVM、udp2raw、Hy2、kernel/softirq（可分时）、整机，双端分方向；统一有效业务 GiB、双向 IP bytes、排除 lo 重复记账。C/D 外部进程 CPU 不得漏算。保留原历史值并注明原口径。Pacer 只计 outer UDP bytes，不自动等价公网 IP bytes。

### 3.1 U00a：三载体六组对照（P0，优先执行）

| 分组 | RSS Native weak | Hysteria2 BBR | 目的 |
|---|---|---|---|
| A / B | 裸 UDP，hop off，udp2raw off | 同样裸 UDP | 协议/Core 基线 |
| C / D | udp2raw on，hop off | 同版本、同参数外置 udp2raw | 外部载体影响及原历史门槛 |
| E / F（新增） | hop on，128 UDP 端口，udp2raw off | hop on，128 UDP 端口，udp2raw off | 隔离 udp2raw 并验证原生端口跳跃路径 |

- [ ] E/F 采用同一无冲突临时范围（候选 24000–24127，含首尾共128，实际以隔离检查为准），同一 IP/网络接口/namespace/线路，顺序交错而非并发占用同一池。核对 RSS 配对主/别名映射与 Hysteria2 单监听入口差异，记录真实可达端口、实际使用端口数量、跳跃次数、间隔和真实 socket/FD/nft/conntrack；若 RSS 实际只在一对端口内切换，明确不是128端口全范围等价，不能声称公平同范围测试。先依据固定版本能力配置共同可支持的跳跃周期（30s 为候选；若 RSS 无法对齐则记录差异，另做受控对照）。Hy2 Linux 内置端口范围或合法等效 nft redirect 依据固定版本支持选择，参考 [官方端口跳跃文档](https://v2.hysteria.network/docs/advanced/Port-Hopping/)。128 是测试参数，不改生产 20000–20511 的512默认；保留128/256/512资源对照。
- [ ] 先用相同 rmem_max、实际 SO_RCVBUF、资源额度、有效 MTU、目标、数据量、安全策略和 JAR/Hy2 版本测试六组（不同协议必要封装差异单列）；先复现系统原始接收缓冲，再用 U01 选定的最小优化缓冲复测。不要在切换载体时同时升级 JAR、改 FEC/CC 或修改 OS 参数。确认 hop on 实际发生跳跃、udp2raw off 无外部进程、裸 UDP 无重定向、各组无意外 TCP fallback；不能把配置布尔值当实际运行证据。
- [ ] 每组短流复现（12MiB DL/6MiB UL/4×3MiB），另做至少60–300s或100MiB稳定流；hop 组持续时间应覆盖至少3次真实切换（不够则延长单项流量测窗，仍不恢复24h soak），记录切换前后1–5s吞吐、丢包、尾延迟、重传、是否有连接中断及实际目的端口。3–5轮随机交错、同窗高损与无损/低损分开，按 U00 完整统计 CPU、线流量、socket级 drop、burst、SHA/失败。
- [ ] 归因矩阵：RSS A/E 均正常、仅 C 明显下降，且 C 的本地 drops/burst/外部 CPU 更高 → udp2raw 路径高度可疑，仍需 U01/U02 复现定位；若 A/C/E 都慢而 Hy2 各组快 → 优先 RSS Core/CC/接收服务率；若 RSS 与 Hy2 的 C/D 均比各自 A/B/E/F 慢 → 共同载体或系统瓶颈；若仅 E/F 慢 → 检查跳跃切换/转发/NAT/有效 MTU；若只有 RSS E 慢 → RSS hop 实现差异。计算每协议 C/A、E/A 与 D/B、F/B，及每载体 A/B、C/D、E/F 的 UL/DL/并发比；不能仅以 E/F 高于 C/D 就宣布 udp2raw 是唯一根因。
- [ ] 优先判别上传未达标是否仅限 udp2raw，再按证据决定 Q1/Q2 调参；每种载体独立保留验收结果，若 hop 达标而 raw 未达标，明确是 raw 路径未闭环，不强行回退已通过的 Core。任何生产 sysctl/转发改动须授权与回滚；测试在隔离临时端口/目录，结束清理。

## 4. U01：接收缓冲区是首要验证项，不是唯一根因

### 4.1 已知行为与局限

M：§12.3 记录 net.core.rmem_max=212992 B、1341–3085 次 UdpRcvbufErrors；该计数是系统/namespace 范围，共享生产宿主可能包含其他 socket。C：[Sockets.java L229-L231](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/Sockets.java#L229-L231) UDP_SOCKET_BUF_BYTES=2MiB，[Sockets.java L1284-L1316](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/Sockets.java#L1284-L1316) 设置 SO_RCVBUF/SO_SNDBUF 与 64KiB×64 allocator；[MultiplexTransportSession.java L1460-L1490](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L1460-L1490) Native 专用 UDP bootstrap 亦请求 2MiB。应用请求大不等于 OS 实际允许；Linux SO_RCVBUF 返回值通常含内核加倍记账，不能直接将 sysctl 的 212992 B 等同有效 payload 容量。sk_buff truesize、队列内存和数据字节不同。

### 4.2 实验

- [ ] 测实际 getReceiveBufferSize / getsockopt、ss -u -a -m（skmem r/rb/d）、/proc/net/udp socket inode/drops、/proc/net/snmp、softnet_stat、NIC/loopback drop、udp2raw 内部统计。用隔离 netns 或 socket 级证据确认丢在 RSS fixed UDP socket、udp2raw socket、NIC 还是其他服务；确认双端发送 buffer 及 raw socket 的实际值。
- [ ] 双方保持相同环境与配置；server rmem_max 212992/512KiB/1MiB/2MiB/4MiB 候选，应用请求 256KiB/512KiB/1MiB/2MiB，以单因素或小规模两维组合。先只改变内核允许上限，再仅改变指定 carrier socket 请求；其他 relay socket 保持基线。记录实际 SO_RCVBUF、每 socket 内核占用、丢包/CPU/吞吐、回退后是否复现。不能假定越大越快。
- [ ] 判别：增缓冲使 RSS socket drops 接近零、重传下降且上传稳定提升→接收排队为主要瓶颈；drops 仍高→接收处理率/突发；drops 消失但吞吐低→CC/window/目标写入/外部载体。若 Hy2 同样缓冲下更快，进一步核对其实际 recvbuf、收包批次、内核接口和 pacing，不将差异归给协议名称。
- [ ] 优先选择满足验收的最小接收缓冲。候选 1–2MiB 仅用于少量共享 carrier，普通 relay/UDP socket 不一刀切增大。允许管理员通过部署参数明确选择；Java 默认只读取/检查/有限告警，不擅自修改系统 sysctl，不要求 CAP_NET_ADMIN 用于一般 I/O。系统默认 208KiB 条件也应通过稳健性测试，不能不断重传自激。任何永久系统调优需单独授权与回滚。

## 5. U02/U04：微突发、udp2raw 二次聚集、pacer ceiling

C：R4.16 [MultiplexTransportSession.java L842-L863](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L842-L863) weak SendBudget=2MiB/s 初始、6ms/16KiB bulk burst；[SendBudget.java L74-L134](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/stream/SendBudget.java#L74-L134) burst=max(8KiB,rate×ms)，受16KiB上限，control 独立 rate/4、50ms burst（至少8KiB），refill 毫秒粒度；[SharedSessionCongestionControl.java L442-L449](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/stream/SharedSessionCongestionControl.java#L442-L449) 等待最多8KiB token 且至少2ms；KcpCore pacedOut 可把 tsFlush 提前至子10ms。

- H1：客户端原始 UDP 发送平滑，udp2raw 进程受调度、raw 读批次与 loopback 转发后可能重新聚集；Server 1核同时承担 raw、JVM、内核，短时间服务停顿即可溢出。不能用公网平均 pps 代替 fixed UDP ingress 峰值。
- H2：16KiB cap 对高速流可能过度限 burst：若有效发送唤醒间隔为6ms，理论补满每次16KiB时上限约2.60MiB/s；若实际10ms则1.56MiB/s，2–4ms时4–8MiB/s。此为仅受 bucket 和唤醒限制的示意，不是当前吞吐实测上限；需看 submit/drain、直接发送和实际 deadline。
- H3：bulk burst 16KiB 不代表总 burst 16KiB。control 独立 allowance、弱网控制副本、多个 Session、多个 raw client、跨 loop 批量 flush 叠加可能破坏单 socket 微突发假设。
- H4：提高接收 buffer 只吸收暂态，不解决长时间 arrival rate > drain rate；过大队列反而提高尾延迟、RTT/RTO。

- [ ] 同时抓取客户端原生 UDP、外部 raw 与 Server loopback 接收时间戳；计算 1/2/5/10/20ms 窗口最大和 P99 bytes/packets、调度 gap、burst 与 socket drop 的时间相关。比较 bare UDP 与 udp2raw、单 session 与 4并发、server 同核进程竞争；统计控制/数据/FEC 各 lane。
- [ ] 在 U01 固定接收配置后对照 4/6/8/12ms、8/16/24/44KiB burst，R4.14–16 固化配置，2/4ms 等 paced wakeup 与当前机制；只保留吞吐/CPU/尾延迟全面改善的组合，不为追求平滑改成 per-packet timer 或 busy-spin。
- [ ] 验证 scheduler 的总 wire token 与 control allowance 不重复/超额，保持必要 ACK/OPEN/PATH 优先；若聚集由外部载体造成，优先调整实际发送节奏与 receiver capacity，不给 RSS 增设无界用户态二次缓冲/转发层。必要时在通用 carrier 出口做有限 microburst 约束，保留共享预算与 Netty batch flush。
- [ ] 低内存、低速、10% loss、热并发与极短交互分别验证；禁止通过延迟所有控制帧改善 bulk 指标。监控 timer lag、wakeup/packet、budget idle、token saturated time、dwell、socket rejection，防 R4.16 子10ms 重引入 CPU 空转。

## 6. U03/U07：单核接收服务率、CC/BDP 与流量控制

[SharedSessionCongestionControl.java L173-L307](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/stream/SharedSessionCongestionControl.java#L173-L307) 现有聚合 ACK delivery rate、近期 minRTT、app-limited/idle gap 防护、startup 速率地板、wire multiplier、fair cwnd。[KcpProfileParams.java L95-L119](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/stream/KcpProfileParams.java#L95-L119) weak 10ms tick、fastResend=3、256KiB 初始/4MiB 最大可靠流基准；Native 实际 per-stream params 可能另有 cap，必须打印有效配置，不把通用默认当成运行值。

- [ ] H：客户端可能用高估带宽/启动速率持续压单核 VPS，而 Server 本地丢包未明显抬高网络 RTT，CC 将其误判为随机损失；FEC/重传进一步占用接收 CPU。接收窗口反映应用缓存，不必然反映 kernel socket/CPU 接收压力。先测每方向真实 delivery、rx processing rate、rmtWnd、cwnd、sndWnd、inflight、ACK RTT、retransmit、token、目标 write watermarks。
- [ ] 固定同一 FEC/MTU/载体，startup rate 0.5/1/2MiB/s、probe gain 和 maxRateCap（内部诊断）单因素对照；若低速平滑后总体 goodput 更高且 drops 降低，说明当前速率超调。不能把低速限流作为永久解法；高带宽时仍需可恢复增长。
- [ ] 重新审计 ACK-based max delivery samples 的过期、长空闲保留峰值、ACK compression、app-limited、FEC recovered sample、wire multiplier 与 loss recovery 之间是否产生“越重传越加线速”反馈。保留 R4.8 对反向 DELIVERY_ACK trickle 的修复，验证混合业务时不会长期卡地板或复用旧峰值突发。
- [ ] 若接收服务率是关键，优先利用现有 authenticated health/flow-control feedback、窗口和本地统计，做有界、低频、方向独立的 capacity/pressure 反馈（确需 wire 变化才新增 capability/版本，旧 peer 保持合法兼容）；不按每包发控制、不直接信任未认证接收端数值。区别网络拥塞、接收端局部过载、外部限速与随机丢包；严禁把所有 loss 都当可忽略。
- [ ] BDP 数量级：180ms×2MiB/s≈369KiB，3MiB/s≈553KiB；若实际 flight/credit 长期显著低于该值且 CPU/tokens 空闲才优先扩窗。测 warm 6MiB、100MiB 和满载时的发送窗口闭塞；不要盲目增大所有流内存。32MiB RecoveryMemoryBudget、fair share 和独立 KCP Stream 保持，多个 Session 共享出口总约束。
- [ ] 测目标 TCP 读写慢、接收 ACK 及时但 delivery offset 滞后、Netty watermarks、resume buffer 释放、全局限速启用/关闭；辨别 KCP 传输瓶颈与应用层 backpressure。保留可靠准入事务，单核不靠增加线程解决。

## 7. U05：KCP ACK 冗余、RTO、FEC 成本与方向性

C：[MultiplexTransportSession.java L2494-L2520](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexTransportSession.java#L2494-L2520) weak 所有 <=512B 的纯 KCP control 发送第二份，并非仅高反向损失时的单纯 ACK；重传-only 走 FEC bypass，混合包仍保留保护。低损线路仍会增加 control bytes、AEAD/解析和 receive packet rate。独立随机损失下 p² 推导不适用于同一 burst 的相关损失。R3 FEC 已优化，不退回20:10 默认。

- [ ] 测 ACK-only/窗口探测等 control 类型、独立 ACK vs 累积 UNA、SACK、duplicate ACK 幂等、fastack 计数、每组 ACK 包含 segments、CPU/线字节、ACK queue dwell、sender RTO；区分首传/fast retx/timeout、本地 drops 与真实公网损失。检查 ACK 副本是否跨 batch 造成额外突发。
- [ ] 受控对照现状双发 vs 单发 vs 根据有效反向损失/ACK starvation 选择冗余的候选（仅内部实验，普通 UDP 不改）；0/5/10/20% 单向反向损失、突发相关损失。若低损单发收益显著且高损退化，则选择有滞后自适应策略；避免固定复制控制而不测。控制可靠性、路径切换、OPEN/FIN 不得弱化；auth/nonce/seq 保持独立。
- [ ] RTO 已有 RTT seed、25ms 等 headroom 和近期 minRTT；核对首流 seed 实际来源、Karn RTT、局部 pacing dwell、真实 RTO 事件分布，避免只调大 RTO 掩盖丢包或拖延高损恢复。验证 R4.10 SACK-aware flight 在大量缺口时的真实在途与发送窗口，避免过度发送。
- [ ] FEC stats 按方向分 actualK/M、首传/重传/mixed、padding、recovered、late/useless parity、shed、decode ns、分配。比较当前 adaptive、KCP-only（诊断）、低冗余候选；确认 feedback 不把本地 shed/CPU 压力等同链路损失。普通 UDP 无 ARQ 与 game 独立，不为了 bulk 改低保护档。
- [ ] 优先减少无效重传和冗余，而非永久关 FEC。验收上传 IP 放大尽量回到1.25–1.50x 候选范围，超出需记录真实 loss/可靠性交换；CPU<800 原候选已经满足但仍高于 Hy2，争取与 Hy2 接近（候选 <=1.25×同窗 CPU s/GiB，非用户硬门槛）。

## 8. U06/U08：接收热路径、内核和 MTU

- [ ] 用 async-profiler/perf/JFR（按 JDK 支持与权限选择）对 Server 上传接收端、客户端发送端、Hy2/u2r 同窗采样，拆 kernel/softirq、crypto、FEC、KCP input、ByteBuf allocation/copy、EventLoop/跨线程、target TCP relay；不把低 goodput 的归一化 CPU 直接当纯计算热点。先测试环境启用，采样开销 A/B，生产默认关闭。
- [ ] 64KiB fixed UDP recv allocator、每次最多64 messages（[Sockets.java L229-L231](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/Sockets.java#L229-L231)）：确认实际池化命中、direct memory、单次 event-loop 耗时、read batch 对 ACK deadline 与其他连接的影响。比较16/32/64/128 messages 候选，在不截断合法大 UDP 报文前提下，仅对已知 MTU 的共享 carrier 考虑较小 recv allocator；通用 UDP relay 仍须支持原 datagram 长度，不把全局 64KiB 改小。避免为共享 Socket 提升而让大量 relay 的内核内存线性上涨。
- [ ] 审计 Netty 当前 NIO/epoll native transport 的实际 recvmmsg/sendmmsg 使用、read-complete/flush 批次、channel affinity 与队列；只使用现有库能力，不新增 JNI 或重造 socket 层。epoll 不能因为名称就假定批量收包已启用；按实测选择。
- [ ] 内层 FAST 和 udp2raw 外层 auth 是不同边界，cipher none 不代表外部零成本；hmac_sha1、raw header、系统调用和进程切换均计入。仅对照相同合法参数，不擅自关闭外层认证、内层 AEAD 或缩短 tag。确认 RSS packet payload 在外部前后逐字节一致。
- [ ] MTU 路径审计 IPv4/IPv6、raw 外层、KCP/RS/AEAD、stream id、控制包、loopback、数据报分片；记录 MSS 与 actual packets/GiB、IP fragments、接收截断。用 1200/现值/已证实安全上限对照，MTU 增大并非必然更省 CPU（可能碎片化）。新 IPv6 括号提交需双端实际 IPv6/IPv4 互通与 MTU 测试。
- [ ] 比较无加密/仅算法的 microbench 只限隔离纯计算测试，不得把弱化安全配置用于实网性能结果；优先优化重复复制和不必要分配，保持 wire golden vectors、refCnt、epoch/nonce 安全。

## 9. U09：冷/热连接延迟、DNS、RPC

- [ ] 分解从本地 SS/SOCKS 入口到 Native SESSION_OPEN/ACK、STREAM_OPEN/RESULT、目标 DNS/CONNECT、首批业务/首响应的各阶段；活 session 无新 transport handshake 并不等于目标 TCP connect 0RTT。确认是否仍等待 OPEN_RESULT 后才发送首业务、早期数据是否仅缓冲；严格保持任意 payload 未确认不转发、目标副作用幂等，不为追平 Hy2 放松重放安全。
- [ ] warm grant、cold/no grant、live session、RPC unavailable、目标 IP 与域名、cache hit/miss、合法旧 SOCKS5 fallback 分开测试；请求路径与 Hysteria2 统一，量化多出的 RTT，优先消除重复本地等待/无必要 RPC，而非改公开协议。
- [ ] 1h DNS P99 421.82ms、max1058.22ms 的请求逐阶段追踪；Caffeine 异步维护 2 次 GLOBAL queue reject、ResourceWatchman 曾误降为 CRITICAL 令 RPC pool 缩容至0，需验证低内存时 DNS/lease/control 不饥饿。使用已有公共线程池/Tasks，必要时保留有界控制面最低容量，不建并行缓存/无限线程。

## 10. S06（P1，安全与恢复发布门槛）：managed udp2raw 重启、参数同步及租约

C：[TransportCarrierManager.java L749-L817](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/carrier/TransportCarrierManager.java#L749-L817) 异常启动可重新分配端口与随机密钥；renewLease 可能启动新进程并返回新参数；[RssUpstreamManager.java L324-L410](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/util/rss/RssUpstreamManager.java#L324-L410) renewed 非 null 只更新 lease window 后返回。旧 client 进程可能持有旧 endpoint/key，RPC 成功却数据面失败。最新 IPv6 修复不涉及该路径。

- [ ] 同一 RSS Server runtime、同一合法配置下优先保留实际 endpoint/key，子进程崩溃重建不改变参数；变化必须有新的 carrier generation（区分 server instance/generation 与 transport path epoch）。参数变更原子发布、旧 lease 失效或显式迁移，不继续宣告旧 generation ready。
- [ ] Client renew 比较 serverInstanceId、generation、实际 endpoint、raw/auth/cipher、key fingerprint；发现变化先建立并认证探测新映射，再安全替换 handle 与实际 Session path；失败保留原合法路径或受控 fallback。不能只更新 support 的本地 UDP endpoint 而活 Session 永远持有旧地址；不重开未知结果的目标 OPEN。
- [ ] 多 route 共享物理进程与租约归属分离：单个兼容 slot 可被多个 route 使用，但认证身份不同不能共享未授权 lease；共享 lease 应由单 owner 续租，route refCount 归零才 release；避免复制 local TTL、重复 renew、旧 handle adoptLeaseId 影响其他 generation。检查 close/renew/reaper 并发，server lease expiry 与 renew 原子；本地异常重试使用 monotonic deadline，远端 TTL 不能受墙钟跳变错误延长。
- [ ] 健康检查、租约维护与真实认证数据活动：RPC 短断不关闭健康业务，已授权的 data activity 续租需绑定真实 owner/lease；撤销仍立即生效。现有周期任务有界恢复，不每 slot 加线程。READY 必须是进程 bind + 双向认证探测成功，不仅 process alive。
- [ ] 测 kill 子进程（两端分别）、原端口被占、固定/动态 secret、server 重启、配置热更新、多 Client/多 route、RPC 连续断开、过期重取、IPv6/IPv4、同会话 UDP→TCP→UDP；比较主动 kill 与仅 SIGSTOP/SIGCONT 的区别。单 server 进程不变，client 每兼容入口共享。
- [ ] 正常关闭/kill -9/OOM/systemd/cgroup supervisor 真机验证：进程、专属规则、临时文件/端口全部回收。§12.4 历史诊断 SIGKILL 留下 /tmp/rx-udp2raw-*，不能以正常停服通过代替异常清理。使用 owner-only 0700 runtime dir、0600 key 文件、独立 supervisor 清理、可证 ownership 的启动清扫；不 glob 删除别的实例文件，不泄漏 argv/log，不 kill 同名他人进程。Linux 不支持可靠退出清理时明确拒绝 managed 模式；Windows 能力单列。

## 11. S07（P0 安全）：CarrierLease 身份校验、限额与幂等

C：[RssRpcApp.java L179-L204](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/util/rss/RssRpcApp.java#L179-L204) requireAuthenticatedRpcSession 只确认 authenticated/encrypted；[SocksProxyServer.java L500-L524](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/socks/SocksProxyServer.java#L500-L524) 实际 renew/release 两参 overload 把 peerId 传 null；[TransportCarrierManager.java L615-L621](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/carrier/TransportCarrierManager.java#L615-L621) matchesLeaseOwner 对空身份直接 true。[TransportCarrierManager.java L478-L546](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/transport/core/carrier/TransportCarrierManager.java#L478-L546) 每次 acquire 创建随机 lease，未见该路径全局/每身份数量上限。需先确认现有 RPC trust model 是共享管理凭据还是独立用户凭据，不能凭 caller 声明的 peerId 认定身份。

- [ ] 从真实认证 RPC session 获取授权 principal，校验 acquire/renew/release/issueNativeGrant 的资源归属、授权 scope、实例代数；远程路径缺身份 fail closed。若明确采用高熵 lease capability token 模型，则文档化权限、泄漏保护/撤销、绑定 scope，不能同时声称已按用户校验。保留受信任进程内调用的明确独立接口，禁止网络调用绕开。
- [ ] 全局/每 principal/每 carrier 上限、请求限频、幂等 requestId、原子 lease claim/renew/expiry/release；过载时拒绝而非无界增加；单 client 多 route 引用不重复申请，不需要每 Stream 创建 lease。候选限额待现有业务量校准，不新增不必要公共配置。
- [ ] 针对 owner A/B、空 principal、伪造 peer、过期/旧 generation、重复请求、并发 flood、释放竞态做实际 RPC 集成测试（不是只测 manager 非空 owner overload）。认证错误不降级为标准 SOCKS5；lease/grant secret 脱敏。

## 12. S08（P1）：Native Session 回收与并发安全

C：[RssNativeHub.java L400-L465](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/socks/RssNativeHub.java#L400-L465) Tasks 15s reaper 跨线程读取 EventLoop 内 IntObjectHashMap 的 size/lastActivity 并调用 close；新 OPEN 与空闲判断可能竞争。createServerSession 的关闭 callback 无条件 sessions.remove(sid)/sessionAuths.remove(sid)，putIfAbsent 失败实例 close 可能误删胜出实例。

- [ ] 后台任务仅扫描稳定候选/可见快照；所属 EventLoop 最终复核 map identity、生命周期、generation、pending OPEN/stream/flow、最近活动和路径切换后才回收，避免已活跃 session 误关。不每流定时任务，不并行遍历非线程安全 map。
- [ ] Session/认证状态绑定同一个 entry 或实例比较 remove；未成功登记的对象不得删除胜者；重复 create/close/OPEN、跨 UDP/TCP、迟到 callback、server close 后任务不得复活状态。保留 OpenClaimTable 目标副作用幂等与防重放。
- [ ] 池容量读取、pending OPEN 与 active stream/flow 数量、dead carrier eviction 统一线程语义；不在 poolLock 内阻塞 EventLoop/执行外部 RPC。测试热 OPEN 与 reaper 交错 1000 次、双入口同 sid、并发 close、slow reader 与 32流生命周期；检查 FD/ByteBuf/claim/认证状态回落。

## 13. S09（P1）：epoll 过滤、线程池和资源压力

C：[GlobalChannelHandler.java L96-L125](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/GlobalChannelHandler.java#L96-L125) 匹配任意 epoll_ctl 或 No such file or directory 即 expected；[Sockets.java L1838-L1861](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/rxlib/src/main/java/org/rx/net/Sockets.java#L1838-L1861) 即使活跃且 registered 也可能仅按错误文本吞异常。

- [ ] 收紧至明确 errno/异常类型 + 关闭/注销/半关闭上下文的合理竞态；活跃通道真正 epoll 错误应有诊断计数、处理/关闭或恢复，不能全部 debug 忽略。autoRead 更改 EventLoop 亲和性、pause reason mask 与 close race 同时检查；无永久 read disabled。
- [ ] 保留 MemAvailable 修复；真实 cgroup v1/v2 nested memory/limit、宿主 MemAvailable、swap 与 memory.current/working set 区别。验证 ResourceWatchman 对低内存的退化不会饿死必要的 RPC lease/DNS/控制任务；不得因物理页缓存误判让 pool 缩到0。测试 GLOBAL 满队、Caffeine maintenance reject 的实际行为与恢复，限制后台任务量，必要控制任务有界保底，不无界扩容。
- [ ] 复现 EOF、half-close、epoll ENOENT vs 真实活跃 I/O 错误、FD race、低内存、GC pressure；收集真实错误计数而非只查日志字符串。

## 14. S10（P1）：512 hop 池及部署兼容补验

- [ ] 保留 20000–20511 默认共享池、自定义范围、系统预留持久、动态转发按需启停、真实 socket 数不随池线性增长；最新部署已改按需 map，不要求启动时必须存在 nft 表。验证首/末引用、旧静态 peer、双实例并发 owner、热更新、后绑定冲突、回包端口/conntrack、IPv6、异常退出后自有规则与端口清理，非 RSS 服务不受影响。
- [ ] 检查完整端口预留、真实 namespace、bind(0) vs 显式 bind、动态/静态引用计数和异常重启；不将预留视为强排他，不修改全局 ephemeral range。复用 RssUdpFirewall/原脚本，admin 限定专用池，严格排他要求真实隔离/绑定。回归 128/256/512 有效配置，生产脚本与客户端协商保持一致。
- [ ] 检查最新部署 start/rollback 同步 managed udp2raw、fixedUdpPort 与按需 hop，老 JAR 回滚要核对参数兼容而非仅替换 JAR；云安全组、系统预留与运行规则不同生命周期。IPv6 bracket、自动 carrier 管理 root/capability 权限失败、裸 UDP 与 hop/udp2raw 并存，13 组合与旧增强能力回归。hop 周期调优不作为上传缺陷解决手段。
- [ ] 外部 udp2raw 保持原包透明 cipher none、不二次压缩/FEC/复制、现有合法外层认证，不引入 JNI。

## 15. S11（P1）：Server 896 MiB 整机、Client 边际收益预算、部署参数与完整测试

### 15.1 新发现的部署偏差（C）

[start.sh L65-L79](https://github.com/RockyLOMO/rxlib/blob/d19d2e495cc8604866db95f6ab043902d0d80a31/deploy/rss-svr/start.sh#L65-L79) 实际启动默认 Xms/Xmx=256MiB、MaxDirectMemorySize=640MiB、Metaspace/CodeCache各96MiB、reactorThreadAmount=2、ParallelGCThreads=2，可能远高于单核896MiB整机设计预算；上限不是实际占用，不能直接相加判定必然 OOM，但不能用低配 benchmark 结果证明生产默认满足。另有 DNS prefetch=false、stale retention=3600s、reply TTL=15s、timeout=300ms，与前面 DNS Core RSS 设计默认 true/86400/60/1800 不同。部署可能有意覆盖，先核对历史理由及环境变量；不擅自恢复/修改生产 DNS 行为。

- [ ] Server 896 MiB 是 OS 整机物理预算（含 OS、必要服务、JVM、线程栈、native/direct、udp2raw、内核 socket/conntrack），不是 Java heap 或 service cgroup 可独占896MiB。仍按1 vCPU，制定低配部署 preset（不是新 transport profile），以既有 bench Xms128m/Xmx160m/direct160m/1 reactor 作为候选起点，对照适度增加 heap/direct 的配置，按实际吞吐、GC 与整机峰值选择；预留实测 OS/内核及故障恢复余量。避免 JVM -XX:+AlwaysPreTouch 或过大池挤占整机。保留大机器可配置，不强制全局降线程/内存；Server 与 Client 独立配置、不能共享同一内存默认值。
- [ ] 以独立 1vCPU/896MiB VM 为整机首选；仅 cgroup 时记录 OS 保留量、memory.max/current/peak/events、swap、CPU quota/throttled，JVM+u2r 同 cgroup，服务限额扣除 OS/必要服务预算；区分 cgroup 服务额度与整机额度，不用 JVM RSS 代替总内存。隔离测试不得压垮生产 VPS。以此环境复跑最终三载体矩阵、100MiB 长流和60min混载。原 960MiB 结果仅为业务稳定证据。

### 15.2 Client：4 GiB 以下的边际收益选型（新增）

- [ ] Client 不按 Server 单核或896MiB低配限制；4GiB 是 RSS Client 整体设计上边界而非预分配、默认值或强制目标（不含用户其他应用的内存；包括 Client JVM heap/direct/native/线程栈、进程树内 udp2raw、可归属的 socket/内核缓存等，分别报告 RSS/PSS、实际占用和上限，避免重复计数）。高配 Client 可利用现有 CPU 及内存，但不得用无限队列、无限连接池或扩大缓存掩盖拥塞/泄漏。
- [ ] 先测当前默认，以512MiB、1GiB、1.5GiB、2GiB、2.5GiB、3GiB、3.5GiB 为粗粒度候选总预算（并非 Xmx 值；已达平台即停止扩大）；固定 Server 896MiB、线路、CPU 可用量和业务负载，分别测试 Native 多流、双向上传下载、短交互、DNS缓存、UDP、载体故障与高并发。记录吞吐、尾延迟、CPU s/GiB、流量、GC、heap/direct/queue/FD/内存峰值。再以128MiB或256MiB步长细化收益拐点；heap、direct、RecoveryMemoryBudget、窗口、cache 等按实际瓶颈独立增减，不默认把余量全部分给某一池。
- [ ] 平台判据候选：相邻内存档在3–5轮交错重复中吞吐改善低于3–5%且P99、CPU/GiB、失败率无超过波动的实质改善，即选较低档（以实测统计波动为准，不当作硬编码算法）。如2GiB已达到平台，候选2GiB+128MiB=2176MiB的总预算，额外余量用于实际波动/连接恢复，不意味着必须占用或预提交2176MiB；有明显收益可继续增加但总预算保持<4096MiB。若128MiB不足以容纳实测峰值则按128/256MiB步长增加，验证回落；若更低档已足够则无需到2GiB。
- [ ] 选择 Server/Client 组合的 Pareto 平衡：先保证业务成功、weak吞吐与稳定/尾延迟，再比较流量、CPU与内存，避免为极小吞吐增益付出大内存或CPU代价。只在证据显示 Client 的预算/并发是瓶颈时扩大；Server 资源硬限不因 Client 放宽而改变。输出推荐默认值、可配范围、实际峰值/余量、每档收益与不采用更高档理由；正常空闲不预分配预算，关闭后资源回落；最终 Client 选定配置参与896MiB Server正式对照和1h混载。

### 15.3 稳定性与回归
- [ ] 1h 负载同上轮 242轮基础 + 受控持续上传/并发阶段 + UDP/DNS/RPC、短连接、载体实际 kill/restart、黑洞恢复；记录有效吞吐和失败、内存/CPU 峰值与趋势、GC、FD、socket、threads、lease/claim/cache/queue、cgroup OOM 与 swap。结束按 60/120/180s 或已配置 idle/grace 后复核基线；不能把预热缓存/保活资源视为泄漏，也不能用 60s FD 回落不完全证明无泄漏。无持续增长、无 OOM、业务无未预期错误，区分注入故障窗。
- [ ] 现有双 JDK 677 项记录 LEAK=0，但 JDK8 SocksProxyServerIntegrationTest:2049/2108 既有失败、SS 随机 BindException 独立复跑通过；JDK21 另有 DNS/TLS/H2 lock 等。逐项隔离复现、基线对照、区分真正缺陷与环境测试失败，修复或明确批准延期理由；不能用“既有”当全部通过。优先 DNS A/AAAA 行为、dailyPortFirst=0、证书生成与 H2 工作目录隔离。保留 PARANOID、真实 release、无隐式 skip。
- [ ] DNS Core 仍一套缓存/刷新，复用 Tasks 与 MemoryCache；核实实际配置来源，明确部署覆盖 vs framework 默认；如修改须有兼容评审与用户确认，不随性能优化改变 DNS 24h stale 决策。

## 16. 实施顺序与 Agent 执行约束

| 阶段 | 内容 | 验收产出 |
|---|---|---|
| Q0 | U00/U00a 基线及三载体对照 | 六组 RSS/Hy2 裸UDP、udp2raw、128端口hop，优先定位上传差距 |
| Q1 | U01 接收缓冲单因素 | socket级 drop 证据、最小可行 buffer 与 A/B |
| Q2 | U02/U04 微突发与 U03 CC | 实际路径 burst、发送速率/接收压力因果对照 |
| Q3 | U05/U06/U07/U08/U09 | profile 驱动，仅落地证实收益或正确性修复 |
| Q4 | S06/S07/S08/S09 | 安全、异常重启、并发、错误可观测性 |
| Q5 | S10/S11 | 真实 carrier、部署兼容、Server896MiB preset、Client<4GiB边际收益选型与回归 |
| Q6 | 最终验收 | C/D+E/F、A/B诊断、L0/L1/N1、确定性高损、896MiB整机1h、Client选型、双 JDK 与报告 |

Q4 的真实认证/授权缺陷 P0 可与 Q0/Q1 并行处理，不能为等性能优化延迟安全修复。尽量每个因素独立 commit；记录基线/失败/回退原因，性能优化无收益则回退实验（正确性/安全修复不能回退到错误行为）。避免继续无休止调参：先证明瓶颈，再修；若 buffer 调优已满足吞吐且 CPU/流量合格，不强行重构 CC/RS。全部遵循 AGENTS：Java8 master、现有框架公共能力、禁止阻塞 EventLoop、有限内存、测试 -DskipTests=false、master 验证后 merge master 到 rss-21（不 cherry-pick），JDK21 回归与 fat JAR，检查祖先关系。生产发布须经正常流程，本文不授权直接改生产 sysctl/防火墙/部署。

## 17. 验收硬门槛与候选成本目标

- [ ] 正式 C/D + E/F：最终同一候选 JAR，C/D 双方相同外置 udp2raw cipher none/auth/raw/MTU、hop off；E/F 双方128端口 hop、udp2raw off、有效跳跃范围/周期尽可能对齐；A/B 裸 UDP 作为归因基线。每载体分别报告下载、上传、四并发相对 Hy2 结果，承接各方向>=80%目标（新 E/F 同样验收，不用通过组替代未通过组）。3–5轮交错，持续100MiB/60–300s且 hop 覆盖至少3次真实切换，高损180ms/5–10%双向及不对称场景重新确认；真实失败不得剔除。若实网未出现高损，隔离确定性测试补足并明确不能称高损公网已验证。
- [ ] 保持已修复的 L0/L1/N1 >=90% 同窗候选回归门槛；Native 不低于当前 R6 可重复基线 90%（候选，测窗和统计波动需说明）。P99 <= 冻结 weak baseline 110%（同条件原候选），普通 UDP 256B/8KiB 成功率与 P99 独立、无整组冷 init 失败、无 ARQ/重复；game/daily/plain 无性能和兼容明显回归。
- [ ] CPU/流量：原候选 <800 CPU s/GiB、1.25–1.50x IP；额外候选上行 CPU <= Hy2 1.25×且流量在合理范围（损失较高时按可靠性交换解释），不是擅自硬化用户门槛。双端 JVM/u2r/kernel 与真实线字节统一口径。通过指标不以关闭认证/FEC/加大无界内存为代价。
- [ ] 1h 严格低配、受管载体、同会话黑洞/回切、真实 kill/OOM/清理、lease/授权/重放/并发/半关闭；所有 P0/P1 真实缺陷闭环、未支持平台/环境限制明确。此前 960MiB 60min 是业务通过、新896MiB整机硬限尚未验证；Client<4GiB且边际收益选型完成，报告预算与实测峰值；不重新要求24h。
- [ ] 双 JDK 回归、PARANOID 无泄漏、已知失败与跳过逐项处理，最终代码/制品一致；文档同步 test-benchmarks §13、原计划验收记分卡、transport/DNS reference、roadmap、.memory ADR。旧数据原样保留；不使用“全部完成”覆盖未测/未达标项目。

## 18. 决策与限制

本轮不要求更换 KCP/FEC/QUIC、不增加 profile/运行时依赖、不修改 FAST/旧 RSS 兼容/标准 SOCKS5 plain、不改变 Egress 默认、DNS 设计或端口池默认、不恢复 GFW。上述 buffer、burst、ACK、CC、JVM preset、CPU 相对目标均为待测候选，而非已证实最优值。现有测试报告来自仓库，本次仅静态分析与计划整理；未独立运行 profiler、网络测试、编译或部署，也没有原始逐包采样与外部 benchmark 脚本完整内容。按 U00 先补证据，不把所有 UdpRcvbufErrors 归到 RSS，不将单核960MiB的历史测试标为896MiB整机硬验收通过。128端口 hop 对照及 Client 内存选型均为本次新增待执行测试，不代表已取得结果；3–5%平台判据和128MiB余量为建议候选。

---

## 19. 2026-12-06 实施进展与状态追踪（代码已落库，待长时与实网复测）

> 候选制品：`master@56f9e35c5` → 合并至 `rss-21@01945e876`（`git merge-base --is-ancestor master rss-21 == 0`），Fat JAR SHA-256 `E2002775D3654320CD37B86E88AD77C1D4EC80C329FC45717D1E5BFCA0399E80`。详细验证数据见 `docs/test-benchmarks.md §13`，后续长时/实网独立执行清单见 `docs/plan/20261206-rss-weak-post-opt-verification-checklist.md`。

| 模块 | 状态 | 对应提交 | 已验证结果 / 剩余动作 |
| --- | :---: | --- | --- |
| **前置三载体基线 & JFR 定位 (U00/U00a)** | **已完成** | 基线 `cf3a971f1` | 完成三载体短/长流（`T:\TEMP\ai\20261206\weak-pretest\`）+ Linux 6.8 Epoll 隔离 JFR 与源码差分；排除 R6 回归与 `udp2raw` 单一归因，确认 7 项核心缺陷 |
| **Factor 1：UDP 批量收包 & Epoll `recvmmsg` (U01/U06)** | **代码已完成** | `73339a1d6` | 修复全部 11 处 `maxMessagesPerRead=1` 覆盖（恢复 64 批 + Epoll `MAX_DATAGRAM_PAYLOAD_SIZE`）及 `channelReadComplete` 级事件批处理 |
| **Factor 2：KCP 顺序 RTT / 批 ACK fastack / O(1) 扫描 (U05/U06)** | **代码已完成** | `b42fd49dc` | 修复 `parseUna` 早于 `parseAck` 导致 `minRtt=0/srtt=0/cwnd` 萎缩 3.6×；修复 16-ACK 批下 `fastack` 延迟 16×；增加 ACK 驱动即时 `flushNow` 与 O(1) `sndBuf` 游标 |
| **Factor 3：BBR 线开销校准 / LAN BDP 地板 / 64 KiB Burst (U03/U04/U07)** | **代码已完成** | `b0c506de0` | `SendBudget` 改为按实际交付载荷分母与纯时间 500ms 轮转（根除 64 KiB 中途截断与高损速率塌陷）；`weak` burst 提升至 64 KiB / 15ms；修复 LAN BDP 20ms 地板 |
| **Factor 4：零分配热点 / 立即背压恢复 / 自适应弱网 ACK 双发 (U05/U06)** | **代码已完成** | `be3fec416` | `FlagsEnum` 单参重载消除 `95.6 MiB` `RunFlag[]`、`FecGroupDecoder` 零拷贝旁路+有界分片池消除 `37.9 MiB`、`AesGcmByteBufCrypto` 单趟 `doFinal` 消除 `18.3 MiB`、`TcpBackpressureHandler` 立即恢复解除 48ms 停顿、干净链路关闭冗余 ACK 双发 |
| **U00a：Native v4 全范围 UDP 端口跳跃** | **代码已完成** | `aa3815575` | `rss-udp-hops.sh` 改为多对一范围重定向；客户端 make-before-break 换新本地端口避免 Linux conntrack DNAT 冲突 + 服务端单调 `(epoch, seq)` 认证迁移；单测验证 6 次活切换零丢包 |
| **S06–S08：受管载体重启/租约身份绑定/限额/Hub 并发安全** | **代码已完成** | `8f9c94e7a` | `0700` 运行目录 + `SIGKILL` 清理 trap；`generation` 代际重建与客户端自动对齐；`RssRpcApp` 强绑 FAST 认证 `remotePeerId`（fail-closed）+ 全局/单载体/单主体限额与限频；Hub 会话竞争与 EventLoop 亲和回收 |
| **S09–S11：epoll 收紧 / 嵌套 cgroup / JDK21 线程生命周期 / 896 MiB preset / 回滚脚本** | **代码已完成** | `56f9e35c5` | 收紧 `epoll_ctl` 忽略至 `ENOENT/EBADF` + 诊断计数；`/proc/self/cgroup` 嵌套限额解析；修复 JDK 21 `ThreadContainer.start()` 绕过 `PoolWorkerThread.start()` 导致自适应扩容回滚缺陷；更新 `start.sh`/`rss-svr.service`/`rollback.sh`/`rss-remote.sh` |
| **双 JDK 回归 + Linux Epoll 隔离 JFR 验证** | **已完成** | `56f9e35c5` / `01945e876` | JDK 8 (`1.8.0_504`) `133/133` PASS `LEAK=0`；JDK 21 (`21.0.12.1`) `133/133` PASS `LEAK=0`；Linux Epoll 180ms/10% 隔离复测 UL `+65.7%` (`1457 -> 2414.8 KiB/s`)、SVR epoll CPU `-28.0%` (`85.3 -> 61.4 s/GiB`)、三项热分配归零 |
| **Q0–Q6 实网三载体复测 / `rmem_max` A/B/A / `netem` / L0-L1-N1 / 896MiB & Client<4GiB / 1h Soak** | **待执行（已交接清单）** | — | 见 `docs/plan/20261206-rss-weak-post-opt-verification-checklist.md`（并已修复 `bench-rss-vps247.py:1380` socket 本地列解析 bug） |
