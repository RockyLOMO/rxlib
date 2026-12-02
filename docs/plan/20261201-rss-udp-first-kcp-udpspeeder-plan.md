# RSS UDP-first：KCP + UDPspeeder 源码内置重构计划

> 日期：2026-12-01；审查基线：master `5915a538528aaa05ce7686435f710621169045dc`。状态：待实施，本文不是现行协议说明。仅针对 RSS 私有增强跳，后续由 Transport Core 复用；不改变外部 SS、普通 SOCKS5 或直连目的地的协议。
>
> 决策：不引入 KCP/FEC 外部 JAR、JNI、kcptun 或 UDPspeeder 进程。允许将成熟上游源码纳入 rxlib 并修改，保留版权及许可证。固定五个独立 profile：plain/daily/weak/game-fec/game-replication。四个增强档均可选配 UDP 端口跳跃或 udp2raw，两者互斥；plain 保持不变。

## 1. 问题与目标

真实高丢包 VPS：用户报告 Hysteria2 约 1–2 MB/s，当前 weak 约 100 KB/s；测试参数、拥塞控制模式及双方实际 IP 字节尚未核实。目标不是仅提高 FEC 冗余，而是修正可靠传输架构。

- [AdaptiveTcpStream.java](../../rxlib/src/main/java/org/rx/net/rss/tcp/AdaptiveTcpStream.java) L245–305：窗口或 bulk 预算耗尽就 drainPendingToTcp；L405–415：weak 初始/高修复率只有 64 分片，首次 bulk 回退后可能降至 32；L382–402、L687–729：SACK 修复和 ACK/GAP/SACK 走 TCP；L795–844：回退后 UDP 探测退避至 30s。
- [RssProfile.java](../../rxlib/src/main/java/org/rx/net/rss/profile/RssProfile.java)：daily 64、weak 256 分片上限；仅加大窗口不解决 TCP 依赖。
- [AdaptiveTcpStreamTest.java](../../rxlib/src/test/java/org/rx/net/rss/tcp/AdaptiveTcpStreamTest.java) L764：旧测试明确要求 512 KiB bulk 提前回退 TCP，需改写为等待额度、持续 UDP。
- [test-benchmarks.md](../test-benchmarks.md) L162：此前 bulk 回退与 directTcpBytes ~918 KiB 被作为节流优化，短交互改善不能证明持续弱网吞吐。
- KCP 提供可靠、有序、双向字节流；UDPspeeder 提供 FEC，不保证可靠交付。两者是上下层，不是二选一。

优先级：plain 保持原行为；daily 省流量、低 CPU，在可用性约束下减少额外延迟；weak 先保证稳定延迟及持续吞吐，再最小化总 IP 字节与 CPU；game-fec / game-replication 首要最小化端到端延迟及长尾，CPU/流量不是首要约束，但相同延迟下选择成本更低的方案，仍须防止拥塞和资源耗尽。

## 2. 固定 Profile 契约

| profile | TCP 业务 | 原生 UDP 业务 | FEC/复制 | UDP 端口跳跃 | udp2raw | TCP 兜底 |
| --- | --- | --- | --- | --- | --- | --- |
| plain | 原生 TCP | 原生 UDP | 不变 | 不支持 | 不支持 | 不新增 |
| daily | KCP 可靠 UDP | 不可靠 Datagram over UDP | 现有自适应 XOR | 可选 | 可选 | 路径确实不可用 |
| weak | KCP 可靠 UDP | 不可靠 Datagram over UDP | UDPspeeder 日常 RS | 可选 | 可选 | 同上 |
| game-fec | KCP 低延迟可靠 UDP | 不可靠 Datagram over UDP | UDPspeeder 游戏 RS 2:4 / 1ms | 可选 | 可选 | 同上 |
| game-replication | KCP 低延迟可靠 UDP | 不可靠 Datagram over UDP | 现有自适应多倍发包 | 可选 | 可选 | 同上 |

- `game-fec` 与 `game-replication` 是独立的 profile 值、wire ID、缓存键和诊断标签，不使用 `gameMode`，不在两档间自动切换，便于同时部署、独立配置 SS 用户和严格 A/B 对比。两档共享同一套 KCP 低延迟参数与路径策略，只改变 FEC/复制算法；不叠加 RS、XOR、复制。所选增强算法用于 KCP 数据报及普通 UDP；控制帧单独处理，不强制等 FEC 组。旧 `game` 配置迁移至 `game-replication`（建议显式迁移，报错提示，不作为第六档保留）。
- daily 维持 XOR 的现有反馈策略与字节预算，不换 RS；取消旧 TCP repair。weak 不混入 XOR/复制。plain 保留现有按端口的压缩、保护及绕过行为，不创建新 UDP/KCP 会话或新探测资源。
- `udpHop` 与 udp2raw 是独立于 profile 的外层载体选项；所有增强档（含两种 game）均可开启其中之一，也可全部关闭。建议未显式配置时两者均关闭，以便对比原生 UDP；已有 daily/weak 的默认跳跃行为需要迁移说明，不能静默改变。plain 不支持任一选项。
- 业务压缩、AES 端口保护、SS 用户限速、DNS 路由等无关策略以基线为准；不借本轮重构更改 LZ4/zlib 算法、已有加密绕过或 DNS 职责。控制面必须认证保护。
- 不兼容的新 wire version 显式协商，禁止悄悄使用旧 TCP repair。现有 2-bit profile 及 lightweight/Core 握手的 profile 编码须逐项审计并扩展到能唯一表示五档（或使用单独版本化 ID 字段），不得复用旧 ID 造成误判；plain 原 wire 不变。升级初期两端同步部署；增强旧版需要明确失败/运维回滚。

### 2.1 UDP 载体选项与互斥校验

| 载体组合 | udpHop | udp2raw | plain | 四个增强 profile |
| --- | --- | --- | --- | --- |
| 原生 UDP（不跳跃） | false | false | 支持（原行为） | 支持 |
| 原生 UDP + 端口跳跃 | true | false | 拒绝 | 支持 |
| UDP over udp2raw | false | true | 拒绝 | 支持 |
| 同时开启 | true | true | 拒绝 | 拒绝 |

- 示例（建议配置名，最终按现有 RssTransport/RssClientConf 配置风格落地）：`transport: {profile: game-fec, udpHop: false, udp2raw: true}`；`transport: {profile: game-replication, udpHop: true, udp2raw: false}`。`udp2raw: true` 仅表达载体选择，必须另有可用的显式外部映射配置；不能凭布尔值自行启动进程。
- 复用现有 `udpclient` 固定映射及 `RssFixedUdpEntry` 的可用能力，按新 UDP-first 统一入口重新核对。udp2raw 是可选的外部载体（自行部署的 UDP-to-raw 映射），不是新的 FEC/ARQ 算法，不纳入 Java 移植范围，不打包或自动启动外部进程，也不新增运行时 JAR/JNI。其 UDP 入口应承载增强握手、KCP 数据与 ACK、原生 UDP、FEC/复制和探测；TCP fallback 必须有独立可达的原生 TCP 地址，不使用 udp2raw 当作可靠 TCP 兜底。
- 互斥规则在客户端配置加载/热更新、上游解析、服务端认证协商和会话创建时均校验；校验有效配置（包括继承、默认值及服务端能力），冲突直接拒绝，热更新失败保留旧有效配置，不自动静默关闭任何选项。外部映射的端点、MTU 和认证会话必须完整，能力不匹配不得悄悄绕过 udp2raw 或降级为旧混合传输。
- `udpHop`/udp2raw 模式、映射地址、MTU 与 profile 均进入 route、warm pool（如仍适用）、会话与能力缓存的隔离键。更改载体/配置按新会话或显式认证迁移处理，不允许同一会话同时经跳跃端口及 udp2raw 发业务。TCP 兜底期间只在所选 UDP 载体上重新探测，恢复后切回同一配置的 UDP 载体。

## 3. 上游来源、许可证与源码内置方式

以本次核对的 commit 作为候选固定版本，不追随 master 自动更新：

| 上游 | commit | 许可证 | 复用 |
| --- | --- | --- | --- |
| [skywind3000/kcp](https://github.com/skywind3000/kcp/tree/b1a7a2101dcbb96017681a500d6b82bbe5a88766) | b1a7a2101dcbb96017681a500d6b82bbe5a88766 | MIT | ikcp.c/h 作为 ARQ 语义及差分测试基准 |
| [l42111996/java-Kcp](https://github.com/l42111996/java-Kcp/tree/de301ffb7068118e6fe386ed84a9a2b33ab37ef9) | de301ffb7068118e6fe386ed84a9a2b33ab37ef9 | Apache-2.0 | kcp-base 的 Kcp.java 和必要辅助类候选 |
| [wangyu-/UDPspeeder](https://github.com/wangyu-/UDPspeeder/tree/2e39fbc94ec1f54f899801e60d5196c41bc6fa98) | 2e39fbc94ec1f54f899801e60d5196c41bc6fa98 | MIT | fec_manager.cpp/h、delay_manager.cpp/h 中必要分组、超时、冗余与交错设计 |
| [Backblaze/JavaReedSolomon](https://github.com/Backblaze/JavaReedSolomon/tree/d3c481dc69471e0c47ff6f67f33d53bde941675e) | d3c481dc69471e0c47ff6f67f33d53bde941675e | MIT | RS/GF(256) 矩阵与编码循环 Java 源码 |

- [ ] 审查逐文件版权、NOTICE、传递来源；许可证以实际源码为准。仓库增加第三方来源清单及完整许可证/NOTICE，修改文件标识上游路径、commit、修改内容。Apache-2.0 的署名/NOTICE/修改说明不能遗漏；不把第三方源码直接重新标为 rxlib 自有许可。
- [ ] 先试用 java-Kcp 最小 ARQ 核心。它当前依赖 Netty ByteBuf/Recycler、内部 iterator 和 Snmp 等；仅复制实际需要的类，统计接入 DiagnosticMetrics，移除独立线程池、client/server、外置 FEC 和非必要扩展。用原版 C KCP 验证行为；若候选依赖/许可/JDK8 不适合，改为从 MIT ikcp.c/h 直接移植 Java，而非引入 JAR。
- [ ] JavaReedSolomon 只纳入 GF 运算、矩阵及实测最优编码循环；避免两份 RS 实现。UDPspeeder 只移植管理逻辑，不复制整个隧道、libev、加密、分片或重复的 RS C++ 实现；无需 wire 兼容外部 speederv2。
- [ ] 不恢复已注释的 KcpClient/KcpClientConfig 旧架构；可参考历史测试。维持现有 Netty 依赖及 JDK 8/21 支持，不添加 Maven 运行时依赖。

## 4. 传输结构及职责

```text
RSS/Transport Core logical session
  TCP stream -> KCP (ordered reliable) -> KCP datagram
  native UDP -> logical datagram (unreliable, bounded TTL)
                    |
            common UDP envelope
          XOR / RS / Replication (exclusive)
                    |
      authenticated / protected UDP carrier
                    |
          Netty UDP carrier selection
        direct / port hopping / udp2raw mapping
           (hopping and udp2raw exclusive)

  UDP unavailable -> exclusive native TCP carrier
    stream: offset/ACK-based resume on TCP
    datagram: length-framed, bounded TTL, no application retransmit
```

- KCP 不用于普通 UDP；否则会出现不必要的重传和队头阻塞。KCP 会话按可靠流隔离，避免一个下载阻塞其他交互流。可共享 UDP socket 与 timer 调度，但不共享可靠流的有序交付队列。
- TCP 业务的数据、ACK、SACK/UNA、窗口更新、重传、FIN 和正常控制都走 UDP；不再为每条增强 TCP 流预建 TCP socket；UDP 健康时不得借旧 RPC/TCP warm pool 发送该数据面的协商和控制。现存独立业务控制面（如 NodeRegistry）不属于本数据面；RSS relay 创建、能力协商、SOCKS CONNECT 等依赖入口需审计并迁入 UDP 认证会话。外层 SOCKS5 协议自身必须的 TCP 控制连接属于外部载体限制，不能宣称该载体实现了物理零 TCP。
- UDP/TCP 切换按逻辑会话（双方共享 epoch）执行；不做每包分流、双通道业务并发、TCP 补发 UDP 缺包。不同逻辑会话可处于不同健康状态；若要整条 peer 链路统一切换，另行验证共享健康判断，不在本轮隐式扩大故障域。
- udp2raw 的外层可能采用 faketcp 等 raw 封装，但不是内核 TCP 可靠字节流；对本计划而言它仍是 UDP 数据路径，不能因外层 IP 协议类型为 TCP 就判定触发了原生 TCP fallback。端口跳跃仅在普通 UDP 载体开启；选配 udp2raw 后所有 UDP 业务和路径探测经固定映射，禁止额外跳跃。
- 保持原生 UDP 数据报边界；TCP 兜底时可以承载数据报，但底层 TCP 本身会重传，可能产生 HOL；过期 UDP 不补发、不重放，不承诺 fallback 期间游戏低延迟。
- KCP 仅负责单 epoch 内可靠传输。上层增加可恢复的 stream offset、累计交付 ACK 与有界 resume buffer；KCP ACK 不是应用交付 ACK。路径切换不直接依赖 KCP 内部 SN 状态跨 TCP 映射。

## 5. 路径状态机（硬性要求）

```text
UDP_CONNECTING -> UDP_ACTIVE <-> UDP_SUSPECT
                                    |
                 持续无有效认证回包且主动探测失败 >= 20s
                                    v
                              TCP_PREPARE
                                    |
                          双方确认 epoch / offset
                                    v
                              TCP_ACTIVE
                                    |
                  定时认证 UDP 握手，确认双向恢复
                                    v
                              UDP_PREPARE
                                    |
                          双方确认 epoch / offset
                                    v
                               UDP_ACTIVE
```

下述状态机适用于 daily、weak、game-fec、game-replication 及三种合法 UDP 载体；路径健康基于所选载体的端到端认证回包，而非外层报文类型。

建议默认值（初版待验证）：`udpDeadTimeoutMillis=20000`（只允许 10000–30000），主动探测间隔 1000–2000ms，TCP_ACTIVE 中 UDP 重试 5s 起、指数退避至 30s，带随机抖动；连续两次独立挑战应答确认恢复。首连同样优先 UDP，不能因为首个 UDP 探测丢失直接启动 TCP。明确本地 UDP 不支持且无法恢复的确定性错误可以快速标记不可用，普通 send error/ICMP/丢包不能代替持续验证。

- 只有活跃会话主动探测且在整个判定窗口内无任何有效、非重放的认证 UDP 回包才可 TCP 兜底；业务空闲不计为故障。高 RTT、高丢包、KCP timeout、窗口满、CPU 压力、FEC 失败、MTU 调整、吞吐低均不得触发 TCP。只要仍有有效回包便留在 UDP；单向链路失效单独诊断并由双方协调，不允许仅凭未经认证的包延长健康时间。
- TCP_ACTIVE 中 UDP 只能发送探测/握手/切换控制，禁止业务；UDP_ACTIVE 不使用原生 TCP 业务/ACK/repair。TCP_PREPARE 仅进行认证及切换控制，不发新路径业务。
- 认证 SWITCH_PREPARE/READY/COMMIT/COMMIT_ACK（含 session、单调 epoch、目标 path、双方已交付 offset、随机 challenge）；幂等重试；并发切换由约定 coordinator 序列化。旧 epoch 停止出队并冻结写入，可靠流保留未确认字节；双方确认新 epoch 后恢复，按 offset 去重。旧路径在途包只可被丢弃或按明确定义的切换屏障处理，不能继续向旧路径发送新业务。
- 单方失败或切换 ACK 丢失时使用同 epoch 幂等状态查询/重试；不得双主。无法确认一致时停止业务并明确报错或重连，不能无限积压。TCP 失败时继续探测 UDP，不循环无界创建连接。
- FIN/half-close/RESET 纳入可靠 offset/状态；双向 FIN 分开。切换中不丢已接收业务字节，不重复交付；异常关闭释放所有 ByteBuf 与 timer。

## 6. KCP 可靠传输

保留 upstream ARQ 的滑动窗口、发送/接收队列、UNA/ACK、快速重传、RTO/RTT、探测窗口等语义；先建立差分测试再优化。不自行拼装一套不完整 ARQ。KCP 参数没有 UDPspeeder 那样的官方日常/游戏映射，以下是 rxlib 候选值而非实测结论。

| 参数 | daily | weak | game-fec / game-replication（相同） |
| --- | --- | --- | --- |
| nodelay | 0/1 A/B | 1 | 1 |
| interval (ms) | 20 | 10/20 A/B | 10（事件驱动即时唤醒；不靠固定 1ms 空转） |
| fastresend | 2–3 | 2 | 1/2 A/B |
| congestion control | 开 | 开/经验证替代控制器 | 低延迟控制器，禁止无约束发送 |
| ACK | 合并，最长约 10ms | 合并，最长约 5–10ms | 首个/缺口立即 ACK，适度合并 |
| 初始/最大在途预算 | 64KiB / 512KiB | 128KiB / 2MiB | 64KiB / 512KiB，按 BDP 增长 |

- 这些是上限候选，不是预分配内存。KCP window、peer advertised window、协议字段范围、实际 MTU 与 byte budget 必须一致。按 BDP = deliveryRate × SRTT 动态计算发送窗口（gain 1.5/2.0 为候选），受全局预算、接收窗口和 cwnd 限制；窗口满停止上游读取，ACK 后恢复。
- KCP 默认拥塞控制在随机高丢包时可能不够快；P0 先测原生 KCP，P1 如未达标，评估 delivery-rate/minRTT/queue-delay pacing 控制。只有受完整替代控制器约束时才允许关闭 KCP 内建 cwnd；不能直接使用 nc=1 无限发送。Parity、复制、重传与 ACK 均计入实际线路发送预算；优先控制/交互、限制 bulk，防止 ACK starvation。
- RTO 参考 SRTT/RTTVAR，按真实 ACK 采样，避免重复重传误估；FEC 恢复报告用于抑制不必要重传，但不能让缺失数据无限等待 parity。
- 使用 Netty EventLoop 单所有者、共享 deadline 调度（KCP check/update + ACK/FEC/probe），无连接级常驻线程、无固定周期扫描空闲 session。UDP receive 不受旧 TCP AutoRead 直接丢包控制；控制帧永远可处理，数据受有界流控。
- 异步 write promise 与上游背压必须反映真实有界接收队列，不将所有数据无限塞入 KCP。避免 ByteBuf 到 byte[] 全量重复复制，批量 write/flush；两个 game profile 对首包与截止时间立即 flush。

## 7. UDPspeeder FEC 移植

参数来源：[官方推荐设置](https://github.com/wangyu-/UDPspeeder/wiki/推荐设置)。其日常 20:10/8ms、低 CPU 10:5/8ms、游戏 2:4/1ms；低丢包游戏 2:2，极端日常 20:20。官方延迟/流量描述仅针对其实现，不作为 rxlib 已实现保证。本项目采用系统化 mode 1 思路：原包即时发出，收到即可交付，parity 随组大小或截止时间生成。保留 rxlib MTU/分片机制。

### 7.1 daily
保留现有 AdaptiveUdpFec XOR 的单 parity、反馈、按需开启和低流量策略；解耦旧 TCP repair，ARQ 自行恢复残余丢包。干净链路 NONE 可保留作为 XOR 策略内部状态。先验证现有反馈在纯 UDP 下可靠性。

### 7.2 weak（延迟稳定后尽可能省流量和 CPU）
- 首个正确性基线固定 RS 20:10 / timeout 8ms，完整等长组 1.5x；同时测官方低 CPU 10:5 / 8ms，优先选择在延迟、吞吐约束下 CPU/实际 IP 字节更优者。极端丢包才比较 20:20，不能把高冗余视为永久默认。
- P0 固定参数形成可重复基准；P1 才允许按方向、实际组大小、原始丢包、恢复率、突发长度和 ACK/重传成本调节冗余，例如 10:2/10:3/10:5、20:4/20:6/20:10，最高候选 20:20。稳定健康时允许减少 parity 或旁路，须经过 A/B 证明无延迟长尾回归。
- 小组采用 fine-grained 参数表或比例上限；不能把 1 个包按完整 20:10 生成 10 个 parity。单包退化为受预算的系统化编码或不保护，由 ARQ 对可靠流补偿；原生 UDP 的选择以实测延迟/交付率为依据。
- 按字节计费，包含 padding、头部、加密和 IP 层开销；不同长度数据包的分组要控制 padding。默认不交错增加延迟；仅在 burst 测试证明有收益时对照短交错。

### 7.3 game-fec / game-replication（独立 profile，低延迟第一）
- game-fec固定起步 RS 2:4 / timeout 1ms，完整等长组 3x。低丢包对照 2:2 / 1ms；timeout 0 仅作为专门实验，不能默认，因为官方指出带宽可能失控。绝不为了填满 2 包延迟发送首个系统化原包。
- game-replication 沿用 AdaptiveUdpReplication 的自适应 1–3 份、首次有效副本立即交付、去重。可测副本发包间距 0/1/2ms，避免同一 burst 同时丢掉所有副本；不叠加 RS。
- 两档分别用于 TCP(KCP) 与 UDP，保持相同 KCP、MTU、载体及网络条件做配对 A/B，测试短 Echo、游戏实际 UDP、混合下载时的 P95/P99/Max、抖动、截止时间内交付率、冷启动。允许多消耗 CPU 和流量换取显著延迟改善；若效果等价选低成本，清洁链路不盲目三发。
- 组超时和发送调度使用实际时钟；1ms 只是配置截止目标，不承诺 JVM/OS 的绝对实时调度。

### 7.4 通用 FEC 正确性与性能
- FEC header 含版本、groupId、k/m、index、原始长度信息；使用实际 k 编码未满组，接收端不依赖固定 profile k。校验 k/m、index、长度、MTU、组数、TTL 后再分配内存；重复、乱序、过期与 epoch 隔离。
- 系统化原包立即发送/交付；只在缺失且独立有效分片数 >= k 时做 RS 恢复。只恢复缺失 shard；缓存常用编码矩阵，缓存大小有界；避免全组复制和每包建矩阵。
- FEC 作用于已封装的数据报；每个外层分片（含 parity）认证后才进入 decoder；原始长度、session/epoch/group 绑定受认证保护。业务 AEAD 保留单层，不使用 FEC 恢复绕开认证/重放检查；若恢复的是加密原始帧，重新执行其完整认证再交付。
- ACK-only/探测/控制默认不等 FEC，必要时按对应 game profile 的低延迟策略少量冗余且幂等；不得形成 ACK-of-ACK。
- MTU 按最终 UDP/IP、外层 SOCKS/固定映射/udp2raw 封装、session、KCP、FEC、AEAD 头逐层预算；不得依赖 IP 分片。变化时用新组/新协商参数，保持旧组解码至期限。

## 8. 资源、安全与集成

- 单核 768MiB 整机为基线；沿用 32MiB recovery budget 作为初始全局恢复缓存上限候选（需覆盖 KCP pending/reorder、resume、FEC group、待发队列及 direct memory，避免重复计费）。额外 per-peer/per-session cap，超限背压、公平调度或拒绝新会话，不能用 TCP fallback 逃避资源约束。普通 UDP 超限按 TTL/队列策略丢弃并计数。
- 握手 HMAC-SHA256、FAST AES-128-GCM 保留；must-protect 场景空 secret、协商降级或认证失败 fail closed，不回退未认证 TCP。独立方向密钥、nonce/epoch 不复用；路径绑定及 NAT rebinding 需认证 challenge；控制报文重放检查、限速、反放大、认证前无大内存分配。
- 内部 TCP 兜底只使用同一安全策略；不叠加原有压缩/加密。保持 SS user 限速在入口（业务字节一次），内部另统计线路 FEC/ARQ 开销。
- 外层标准第三方 SOCKS5 不注入私有帧；nested SOCKS5 与 fixed udpclient/udp2raw 的端口配对、独立 TCP fallback、MTU、能力及互斥规则需逐一验证。若外部载体无法支持新 UDP-first 握手，明确拒绝增强模式或要求运维升级；不能自动走旧混合修复。
- DNS、RPC、UDP Relay、端口策略、热更新、warm pool、NAT/RRP：逐条梳理依赖 TCP 的假设；只迁移 RSS 本轮必要路径，公共模块后续按验证结果复用，不无条件影响非 RSS 调用。普通 UDP fallback 新增长度帧与 bounded TTL，旧 roadmap 的默认关闭规则仅针对其他公共用途，本轮 RSS 增强模式须显式更新文档。

## 9. 代码改造建议

```text
org.rx.net.transport.core
  path/TransportPathManager, PathHealthMonitor, UdpPath, TcpPath
  stream/ReliableUdpStream, KcpEngine, StreamResumeBuffer, SendBudget
  fec/FecEngine, XorFec, ReedSolomonFec, FecGroupEncoder/Decoder
      ReplicationFec
  internal/vendor/kcp/...
  internal/vendor/rs/...
```

类名为建议，按现有工程风格最小落地；不为了目录整齐机械搬迁。优先接入 RssLauncher -> RssClient/RssServer -> RssTransportPolicy -> TransportCoreCarrier / RssDatagramHandler。UDP-first 新入口需替代现有基于 TCP carrier 的协商，不仅修改 AdaptiveTcpStream.write。

| 现有模块 | 处理 |
| --- | --- |
| RssLauncher、RssClient、RssServer | 启动/协商入口、UDP listener、路径注册、fallback 生命周期 |
| RssProfile、RssTransport、RssTransportPolicy、SocksConfig | 五档独立契约、profile ID、udpHop/udp2raw 互斥、配置验证及缓存隔离 |
| TransportCoreCarrier、TransportProtocol、TransportSession | 新 wire capability（五档 ID 与 UDP 载体能力）、UDP auth、epoch/resume、TCP fallback |
| AdaptiveTcpStream、AdaptiveTcpHandler | 先隔离旧实现做 A/B，随后由 KCP/路径管理替代并删除旧 repair/bulk fallback |
| AdaptiveUdpPort | 复用鉴权、路由、MTU、hop；接入 udp2raw 固定映射，支持无 TCP anchor 与共享事件循环 |
| AdaptiveUdpFec、AdaptiveUdpReplication | daily 与 game-replication 现有策略抽取适配，weak/game-fec 使用 RS |
| RssClientConf、RssUpstreamManager、RssFixedUdpEntry | udp2raw/fixed udpclient 映射适配、独立 TCP fallback、载体能力与互斥校验 |
| RssDatagramHandler / Fragmenter / Cipher | 接入共享 FEC 与路径管理，保留数据报语义 |
| docs/rss-transport.md、roadmap-plan.md、test-benchmarks.md | 实现时更新现行契约、迁移说明、验收数据 |

## 10. 实施顺序（每阶段独立 commit）

- [x] P0-0（`06898b92`）：完成上游源码许可证审查并固化 `THIRD-PARTY-LICENSES.md`（MIT KCP + MIT Backblaze RS + MIT UDPspeeder 协议模型，排除含未授权 JDK 类的 `java-Kcp`）。*注：旧版真实公网 VPS A/B 基线抓包暂未在远端执行，留待公网验收窗口统一对照。*
- [x] P0-1（`15edb03d`）：源码内置 MIT KCP 核心（`internal/vendor/kcp`）及可靠流引擎（`KcpEngine`、`StreamResumeBuffer`、`StreamFrameCodec`、`RecoveryMemoryBudget`），24 B 线格式 Golden Vector 校验，双 JDK 测试通过（纯 UDP 长下载、背压、FIN、恢复缓存归零）。
- [x] P0-2（`15b8a9c9`）：实现 UDP-first v3 协议（`UdpFirstProtocol`）、互斥路径状态机（`TransportPathManager`、`PathHealthMonitor`）与 `daily` XOR FEC 适配（`XorFecEngine`）；验证黑洞切 TCP、双认证探针回 UDP、零双路径重叠、原生 UDP 边界与 TTL。
- [x] P1-1（`425b98e8`）：源码内置 Backblaze GF(2^8) RS（`internal/vendor/rs`）与 UDPspeeder Mode-1 分组编解码（`ReedSolomonFecEngine`、`FecGroupEncoder/Decoder`、`RsFecProfile`），覆盖 `weak`（20:10 / 10:5 / 8ms）、`game-fec`（2:4 / 1ms）与独立 `game-replication`（`ReplicationFecEngine`）。
- [x] P1-2（`51b2d65f`）：实现 `SendBudget`（含 `wireOverheadMultiplier` 防 FEC 冗余反馈螺旋）与 `BdpPacingCongestionControl`（经 `IKCPOPS` 注入 KCP），完成模拟网络多档吞吐/尾延迟调优验证。
- [x] P1-3（`7eb3e506`）：固化五档独立契约（拒绝旧 `"game"` 并给出迁移提示）、`udpHop`/`udp2raw` 互斥且默认 `false`、4-bit v3 wire（`RXTC` v3 / `0x8c` v3 / RPC v2）、`RssDatagramHandler` 接入 RS、预热/租约/中继缓存键隔离及 13 合法组合矩阵测试。
- [x] P2（`61066b408`）：`AdaptiveTcpStream`/`AdaptiveTcpHandler` 全量接入 UDP-first KCP+FEC，彻底移除旧 TCP repair / bulk overflow / 尾包 TCP 探测与 30s UDP 退避；保留 `plain` 兼容；修复 `UdpRelayGroupManager` v2 协商与 `FlushBarrier` 有界关闭排空；完成 JDK 21 + Temurin JDK 8 27 类 `287/287`（5 跳过）`PARANOID LEAK=0` 全量回归与 `docs/rss-transport.md` / `docs/test-benchmarks.md` / `docs/roadmap-plan.md` 同步。
- [x] 第二轮 Review 加固 R1–R5 与真实公网对标（`b46521a06`..`b4939c8c5`，详见 [20261202 加固计划](20261202-rss-udp-first-review-hardening.md) 与 [test-benchmarks.md §10](../test-benchmarks.md#10-2026-12-02--rss-udp-first-第二轮-review-加固r1r5双-jdk-paranoid-回归与-rssclient--vps247-真实公网对比实测)）：落地真正零 TCP 锚点的独立 UDP-first 会话、4 阶段切换屏障、原子 `RecoveryMemoryBudget` + KCP 接收背压、普通 UDP-first + UDP-over-TCP 兜底、统一 `FecEngineFactory`、`UdpPacingScheduler` + 动态 BDP 窗口（`512 -> 2048`）、删除 `TransportFlags.GFW` + 统一 `EgressConfig` + `FAST` fail-closed RPC 安全；完成 `rssClient ↔ vps247 (182.255.85.247)` 真实高丢包公网对比（`weak` 10 MiB 单流达 `1301.9–1445.0 KiB/s`、零 `:19900` TCP socket、普通 UDP 100 PPS 送达 `99.5%`、冷黑洞 TCP/UDP 双路兜底与恢复全通）。
- [ ] **长稳与外置 `udp2raw` 验收（尚未执行）**：外部独立 `udp2raw` 进程实机抓包对照、多随机种子 100 MiB 长流、以及 `1 vCPU / 768 MiB` 整机 24h 长稳压测（见 [test-benchmarks.md §10.4](../test-benchmarks.md#104-尚未执行的验收项)）。

## 11. 验收矩阵与上线门槛

同一主机、同一方向、相同 payload、同一 MTU 和合理可比的发送限额；Hysteria2 分别记录 Brutal/BBR 及 bandwidth 配置，不用不同链路或不同文件作比较。先模拟 netem，再真实高丢包 VPS；所有速率注明 MB/s 或 MiB/s，所有流量以双向 IP 层计数，goodput 只算有效业务字节。

| 维度 | 测试 |
| --- | --- |
| 网络 | RTT 50/150/250/400ms；独立双向 0/1/5/10/20/30% 丢包；Gilbert-Elliott burst；乱序、非对称丢包、MTU 黑洞、限带与真实拥塞 |
| 持续 TCP | 单流 100MiB/60–300s；并发 1/8/32；冷启动与热连接；上下行与 mixed traffic |
| 原生 UDP | 1/5/20/100/1000 PPS；小包及近 MTU；双向 Echo、游戏实际 trace；延迟分位数、交付率、过期率 |
| 故障 | UDP 双向/单向黑洞 5/10/20/30/60s；恢复、抖动、切换 ACK 丢失、重复、重放、epoch 竞争；TCP fallback 中断 |
| 安全/资源 | 恶意 FEC header、认证失败、nonce/epoch、半关闭、限速、低内存、慢消费者；JDK 8/21，Netty PARANOID LEAK=0，1vCPU/768MiB 下 24h soak |
| 对照 | old plain/daily/weak/game；new plain/daily/weak/game-fec/game-replication；KCP-only；weak 20:10/10:5；Hysteria2 |
| 载体 | plain 原生；四个增强档分别跑普通 UDP、UDP+端口跳跃、udp2raw，共 13 个合法组合；另测 plain 非法载体及双开冲突、热更新、错配和缺失映射 |
| 载体故障 | 跳跃端口切换/失效、udp2raw 映射故障/重启、外层 MTU、独立 TCP fallback 和同载体 UDP 恢复 |

硬性门槛：
- plain 行为与原协议兼容；同样测试下无新增探测/UDP socket/头部或显著 CPU、吞吐回归。
- UDP 有认证有效回包期间：增强业务原生 TCP payload 及 TCP repair 次数为零（外部载体强制控制连接、udp2raw raw/faketcp 外层单独列账，不能将后者误判为原生 TCP fallback）；高丢包/窗口满不能回退。持续双向黑洞按配置触发；恢复后自动切回 UDP；没有双路径业务发送。100% 流完整性 SHA-256、无重复交付、FIN 正常。
- 原生 UDP 不走 ARQ，不为历史丢包补发；不因一个流阻塞其他 datagram；game-fec / game-replication 两档不叠加、不自动互换。
- weak 真实 VPS 首轮目标为 Hysteria2 同条件有效吞吐 >=80%，不能仅靠增加线路流量达成；以 1–2MB/s 报告为参照而非承诺。先设定每个网络档位的吞吐和 P95/P99 延迟约束，再在通过者中比较 IP bytes/goodput、CPU seconds/GiB、峰值 RSS；不牺牲长尾换省流量。延迟约束初始建议：P99 不高于同条件固定 RS 20:10 基准的 110%，并满足绝对业务延迟目标（基线后锁定），无明显持续 stall。
- daily 保持或降低现有 XOR 的有效字节成本和 CPU，在相同业务完成率/延迟约束下比较，不要求通过回退 TCP 省流量。
- game-fec 与 game-replication 对比旧 game，分别按三种载体输出成绩，在同一载体内比较两档，优先 deadline delivery、P95/P99/Max 和冷启动延迟；同等交付率及延迟下选择 IP bytes/CPU 更低者。初始候选门槛 P99 不劣于旧 game，力争明显改善高丢包档；不得以丢掉慢包来虚增延迟成绩。资源仍有硬上限。
- 四个增强档三种载体均通过认证、传输、MTU、故障恢复与安全/资源测试；plain 不接受 udp2raw/跳跃，同时开启 udpHop 和 udp2raw 必须失败。udp2raw 开启时验证没有跳跃流量，并独立统计外层线路字节与外部进程 CPU（整机成本含外部进程）。端口跳跃打开时不经 udp2raw；两个 game profile 均独立测试。
- 测量至少 3–5 个固定随机种子、轮换测试顺序，报告中位及最差轮，不只选最佳；不同阶段不达门槛即定位或回滚，不把候选参数写成已通过结论。

## 12. 诊断与排查

在现有 DiagnosticMetrics 上加统一指标（方向/profile/path/carrier/原因有限标签，不以 session id 作常驻标签）：
- path state、epoch、last authenticated UDP rx age、probe RTT/timeout、fallback reason/duration、切换成功/失败、每路径业务字节、重叠发送违规计数、载体类型/互斥违规/映射故障；udp2raw 外层字节和 CPU 单独计数。
- KCP cwnd/snd_wnd/rmt_wnd、inflight/queued bytes、ACK delay、SRTT/minRTT/RTO、retransmit/fast retransmit、pacing rate、zero window/backpressure、resume bytes、HOL/stall。
- FEC raw/parity/recovered/unrecoverable/padding bytes、有效组 k/m、deadline flush、late/duplicate/evicted groups、编解码 CPU、复制命中率。
- 双向 IP bytes、goodput、CPU seconds/GiB、heap/direct/RSS、timer wakeup、socket drop、P50/P95/P99/Max；周期轻量上报，结束汇总，避免逐包日志。

## 13. 非目标与风险

不重写完整 QUIC/Hysteria2，不承诺 KCP+FEC 必然跑赢 Brutal；不加入强制外部依赖或由 rxlib 启动的服务进程（udp2raw 是独立部署的可选载体），不顺手修改 DNS、全局限速、业务压缩、公共 NAT 体系。KCP 本身不提供加密、跨路径会话迁移或适合游戏 datagram 的语义，必须由 Transport Core 补足；TCP fallback 带来的 HOL 无法完全消除。源码 copy 的许可和后续维护成本、RS 实测 CPU、拥塞控制、实际公网丢包分布、独立控制面迁移是实施前后的明确验证项。截至 2026-12-01，P0-0 至 P2 代码落地与双 JDK 27 类 `PARANOID LEAK=0` 回归及本地模拟验证已完成（零新增 POM 依赖），真实公网 VPS A/B 与 24h `768 MiB` 长稳压测待远端窗口执行。
