# RSS 第三轮计划：weak 性能专项与 Transport Core 传输职责收口

> 日期：2026-12-02。审查基线：[master d6f26c5](https://github.com/RockyLOMO/rxlib/commit/d6f26c500d07b0b3e977c8c03fbc613ce98d0e4b)。
> 承接 [UDP-first 重构计划](20261201-rss-udp-first-kcp-udpspeeder-plan.md) 和 [第二轮 Review 加固计划](20261202-rss-udp-first-review-hardening.md)。本轮仅计划，尚未实施。
> 用户明确决策：优先 weak；daily、game 性能调优后置；weak/Hysteria2 正式对照统一关闭端口跳跃、开启 udp2raw；传输逻辑统一收口到 Transport Core。保留 KCP、UDPspeeder RS、现有五档 profile，不引入新运行时 JAR/JNI，不恢复 kcptun。

## 1. 目标、范围与优先级

| 优先级 | 内容 |
| --- | --- |
| P0 | 握手/绑定安全、初始握手半成功恢复、传输配置与 codec 单一所有者、补齐普通 UDP 压缩/分片、发送队列内存硬限 |
| P1 | weak 单流/上传/多并发性能、动态 deadline、共享出口预算、流量/CPU 优化、固定载体公网对照、同一活会话切换及长稳验收 |
| P2 | daily 专项性能、game-fec/game-replication 专项性能、端口跳跃专项调优 |

P0/P1 是本轮交付范围。daily/game 后置的是性能专项，不是安全、正确性或共享组件回归；plain 必须原样透明。禁止为了提升 weak 而破坏其他 profile、RPC、公共 TCP/UDP 或现有端口安全契约。

weak 优化优先级：可靠交付与资源安全为硬约束；先达到稳定延迟和持续吞吐门槛，再按实际双向 IP bytes/goodput、CPU seconds/GiB 降低成本。不能单纯用高冗余或无约束发送换跑分。game 仍以延迟第一，daily 仍以省流量优先，本轮不改其专有算法参数。

### 1.1 五档契约不变

| Profile | TCP 业务（UDP 健康时） | 原生 UDP 业务 | UDP hop | udp2raw |
| --- | --- | --- | --- | --- |
| plain | 原生 TCP | 原生 UDP | 不支持 | 不支持 |
| daily | KCP + 自适应 XOR | 自适应 XOR | 可选 | 可选 |
| weak | KCP + 自适应 RS + BDP | 自适应 RS | 可选 | 可选 |
| game-fec | KCP + RS 2:4 / 1ms | RS 2:4 / 1ms | 可选 | 可选 |
| game-replication | KCP + 自适应复制 | 自适应复制 | 可选 | 可选 |

- 四个增强档支持 UDP-first、TCP fallback（默认无有效认证回包并主动探测失败 20 秒，可配置 10–30 秒）、恢复后切回 UDP；业务数据不得跨两条物理路径混发。原生 UDP 不经过 KCP，TCP fallback 仅在 RSS 私有跳内承载 UDP 数据报。
- udpHop 与 udp2raw 互斥；两者默认关闭的既有契约保留。此次测试强制关闭 hop，不代表删除 hop 功能。plain 不增加新握手、私有帧、探测、加密、压缩或 TCP fallback；原有显式合法保护/出口包装配置保留。
- 所有外部标准 SS/SOCKS5、TLS、目的地 TCP/UDP 保持协议独立；外部载体必要的 TCP 控制连接单独统计，不误判为私有增强 TCP fallback。

## 2. 已有公网基线与待证实结论

依据 [test-benchmarks.md §10](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/docs/test-benchmarks.md#L343)，1 vCPU / 960 MiB VPS，RTT 181.3ms，原始 UDP 200×256B/100 PPS 回显缺失率 10.5%（回显往返缺失，不直接等同单向独立丢包概率）；公网测窗有波动。

| 指标 | 新 weak | Hysteria2 | 当前差距 |
| --- | ---: | ---: | --- |
| 单流 10 MiB 下载 | 1301.9–1445.0 KiB/s | 902.4 KiB/s | 本次 weak 更快 |
| 4×4 MiB 并发下载 | 759.4 KiB/s | 1948.5 KiB/s | weak 39% |
| 单流 4 MiB 上传 | 614.3 KiB/s | 3607.3 KiB/s | weak 17% |
| weak-hop 单流 10 MiB | 740.7 KiB/s | — | 与 weak 非严格配对，不能归因于跳跃 |
| 普通 UDP weak | 199/200，P99 192.6ms | 未记录同类对照 | 短样本，不代表长稳 |

旧 weak 10 MiB 截断测得 29.4 KiB/s；已有显著单流提升，但未证明所有方向、并发和成本全面优于 Hysteria2。既有公网文档未明确 Hysteria2 实际是否启用端口跳跃、完整拥塞控制配置和精确双向线字节，不能推断差距由 hop 导致。旧恢复实测是解除黑洞后新建连接，不是同一存活 TCP fallback 会话恢复。960 MiB 短测也不等于 768 MiB 24h 通过。

## 3. 正式测试：weak / Hysteria2 公平对照（P1，基线先做）

### 3.1 载体组合

| 组别 | 实现 | 端口跳跃 | udp2raw | 用途 |
| --- | --- | --- | --- | --- |
| A | weak | 关 | 关 | 裸 UDP 协议成本对照 |
| B | Hysteria2 | 关 | 关 | 裸 UDP 协议成本对照 |
| C | weak | 关 | 开 | **正式部署验收主组** |
| D | Hysteria2 | 关 | 开 | **正式部署验收主组** |

- C/D 是用户指定的正式主对照，不以 A/B 替代。A/B 为可选诊断基线，用于分离外部载体开销；所有组均关闭跳跃。旧 weak-hop 成绩只作历史参考。
- Hysteria2 固定单端口，核对客户端实际生效配置及抓包；不能仅凭服务端开放端口范围判断是否启用跳跃。weak 显式 udpHop=false，C 使用已有固定 udpclient 映射。udp2raw 为独立部署的可选外部载体，不由 rxlib 启动。两者使用同一版本、同类外层载体配置、同等有效 MTU 和网络环境，分别记录原生 UDP 及外部封装成本。
- 记录 Hysteria2 版本、BBR/Brutal 模式、Brutal bandwidth 参数、QUIC datagram/stream 设置；不得把不同模式的成绩合并成一个最优数字。真实可用带宽先校准；测试负载、限速、CPU/内存资源、上游应用、目标服务器与测量区间一致。两协议不同时抢占链路。
- 检查双方实际走预定载体，无端口跳跃、无隐式原生 UDP 旁路或 TCP fallback 混入性能样本。若触发 fallback，记录原因并作为单独故障样本，不混入 healthy UDP 性能统计。
- 只在授权的隔离环境执行；保护生产配置、进程及流量，测试完成清理临时规则、文件和进程。不得在计划/日志输出认证密钥。

### 3.2 测试矩阵

| 类别 | 测试内容 |
| --- | --- |
| 单流 | 10 MiB 基线、100 MiB 持续下载/上传、60–300s 稳态；冷/热连接 |
| 并发 | 1/4/8/16 路，必要时 32 路；上下行分别测试，记录聚合和单流吞吐/公平性 |
| 混合 | bulk 下载/上传同时运行短 TCP echo、普通 UDP echo；P50/P95/P99/Max、TTFB、抖动、完成率 |
| 原生 UDP | 64/256/512B、近 MTU、超 MTU、8/32/60 KiB 合法数据报；可压缩/不可压缩负载，1/20/100/1000 PPS，期限内送达率、重复与过期 |
| 模拟链路 | RTT 50/150/250/400ms，独立双向 0/1/5/10/20/30% 丢包，非对称丢包、burst、乱序、限带/真实拥塞 |
| 真实公网 | 至少 3–5 轮交错/随机化测试，记录每轮 RTT/丢包基线和测窗时间；公网本身不可固定随机种子，netem 使用固定种子 |
| 故障 | 同一存活会话 UDP→TCP→UDP、单向黑洞、初始 ACK 丢失、载体短断、udp2raw 外部进程重启 |
| 资源 | 1 vCPU / 768 MiB，24h soak；RSS 与外部进程合计 CPU/内存、FD、direct memory、GC、预算拒绝 |

### 3.3 记录与验收

- 所有可靠流校验 SHA-256，失败/超时单列，不只报告成功者。goodput 仅有效业务字节，明确 KiB/s、MiB/s；双向 IP 层字节按同一边界计数（含 ACK、重传、FEC、头部及 udp2raw 外层封装，避免双重计算），CPU 秒计入两端各自协议进程和各自 udp2raw；单列客户端/服务端及合计。记录冷启动额外代价与稳态成本。
- 主目标沿用原计划：weak 在可比的高丢包条件下达到 Hysteria2 有效吞吐 80% 以上作为首轮目标，分别列单流上传/下载和并发，不能只用下载达标掩盖上传短板；若未达标明确瓶颈，不擅自下调目标。达到吞吐与延迟约束后再比较线路流量及 CPU。
- 建议同等负载、完成率下 P99 不高于冻结 weak 基线的 110%（沿用前案候选值；各档绝对延迟/时限在基线后确定），不能通过丢慢包降低统计延迟。无新增 TCP 健康路径业务、数据重复、安全降级、无界积压。
- 先冻结 d6f26c5 基线与测试脚本，再每阶段 A/B；固定实际载体与 MTU，单独比较每项改动的收益。报告中位数、最差轮及失败原因，不挑选最好的一次。
- 补充指标：每方向 KCP sndWnd/rmtWnd/cwnd、inflight、delivery rate、SRTT/minRTT/RTO、重传/FEC 恢复、队列深度/dwell、token deficit、socket writability/drop、每会话 goodput、CPU profile、idle tick 次数、实际线路发送字节及预算峰值。不要以 sessionId 作为常驻高基数指标标签。

## 4. P0：握手、绑定与路径正确性

### 4.1 TCP_BIND 防重放与原子替换（T01）

证据：[RssUdpFirstHub.java L552–571](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/socks/RssUdpFirstHub.java#L552-L571)、[RssUdpFirstSession.java L713–740](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L713-L740)。现有 attach 在拒绝过旧 epoch 后立即换掉 fallback socket；未见同 epoch 一次性绑定确认。属于静态审查风险，需测试复现。

- [ ] 新绑定与已认证逻辑 session、用户、session 密钥、方向、目标 epoch、独立挑战/nonce 绑定；使用一次性 challenge 和有界防重放状态，旧/重复/不匹配绑定不能替换现有 TCP。不要仅凭长期共享 PSK 或原始 clientNonce 判断新的物理连接已认证。
- [ ] 新连接先处于候选状态，通过双向认证和切换状态校验再在 session EventLoop 原子发布；失败/超时只关闭候选，保留当前可用连接。并发 bind、关闭旧 channel 的异步回调不得误关新 channel。
- [ ] 明确合法重试与同一物理连接的幂等行为，验证跨连接、跨用户、同/旧 epoch 重放、并发合法绑定及错误 challenge。禁止因无效绑定影响现有业务。

### 4.2 初始 UDP HELLO 半成功时的 TCP 恢复（T02）

证据：[RssUdpFirstHub.java L574–612](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/socks/RssUdpFirstHub.java#L574-L612) 初始 TCP HELLO 在已有同 sessionId 时拒绝；[RssUdpFirstSession.java L977–1039](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L977-L1039) 首连无 ACK 到门槛后复用 HELLO 走 TCP。

- [ ] 区分 server 已收 HELLO、client 未确认与双方已建立业务状态；允许同一认证的未完成会话安全恢复到 TCP，不重新创建重复逻辑 session，不绕过 anti-replay，不把已活动 UDP 会话被任意新 HELLO 强制切到 TCP。
- [ ] 将 HELLO_ACK、迟到 UDP ACK 与 TCP dial/ACK 的竞态收口；获胜路径确定后取消候选并释放资源；恢复机制保留原有安全/配置协商，必要时明确版本升级。
- [ ] 测试 C→S 通、S→C HELLO_ACK 全丢、两边都黑洞、ACK 延迟至 TCP dial 后、重复 HELLO、已活动会话被重放；默认等待 20s 后才尝试 TCP（确定性本地不可用按原契约例外），合法场景成功恢复且无双业务路径。

### 4.3 UDP 握手协商与安全约束（T03）

证据：[RssUdpFirstSession.java L378–460、L1041–1105](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L1041-L1105)、[RssUdpFirstHub.java L260–310](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/socks/RssUdpFirstHub.java#L260-L310)。HELLO/ACK 已有 HMAC，不能把缺少字段约束等同于已证实认证绕过。

- [ ] 服务端按实际允许的 profile、载体、AEAD、保护端口、压缩策略、MTU 与 wire 版本校验，而非直接信任客户端 securityFlags。客户端 ACK 校验所请求的 profile、carrier、必需安全 flags、datagram/stream 类型、压缩范围、MTU 上限、session/epoch；未知保留位拒绝或显式版本处理。
- [ ] 校验应在分配高成本会话、KCP/RS 缓存和业务激活前完成；错误配置、缺密钥、错误认证、强制保护场景降级 fail closed。维持 FAST AES-128-GCM + HMAC-SHA256；已有合法端口保护/绕过不被统一配置意外改变。
- [ ] 测试合法签名但不允许的协商字段、客户端/服务端配置不一致、错密钥、重放、明示降级、MTU 边界、TCP/UDP 两种首连、固定映射及非 RSS 公共传输。不要只测篡改后 HMAC 不通过。
- [ ] 同一存活会话双向切换的真实集成/公网故障验收保留为 P0 正确性门槛，不以新连接恢复代替。验证连续 COMMIT/ACK 丢失、重放、单向黑洞、FIN/RESET、队列清理、原生 UDP 过期与不重传。

## 5. P0：Transport Core 成为唯一通用传输实现（T04）

### 5.1 现状证据

| 位置 | 当前重叠/问题 |
| --- | --- |
| [Sockets.java L1027–1186](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/Sockets.java#L1027-L1186) | legacy cipher、zlib、TLS、Egress、CoreCarrier 握手入口、外部载体、诊断均在这里组装；部分 zlib 已由 useCoreCarrier/deferBusinessZlib 防重，但 cipher 不完全受此约束 |
| [TransportClient.java L252–263、L531–544](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/transport/core/TransportClient.java#L252-L263) | 安装 Egress 后调用 Sockets.addTcpClientHandler，握手完成又安装 coreAead/coreZip |
| [TransportServer.java L202–206、L466–479](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/transport/core/TransportServer.java#L202-L206) | 对称的组装重叠 |
| [TransportCoreCarrier.java](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/transport/core/TransportCoreCarrier.java) | RSS Core/Lightweight 自行协商与创建 AEAD、zlib、AdaptiveTcpHandler |
| [RssUdpFirstSession.java L448–460、L1088–1095](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L1088-L1095) | 自己安装逻辑流 zlib、派生 PacketAuth；仍引用 AdaptiveTcpStream 工厂 |
| RssDatagramHandler / AdaptiveUdpPort / TransportAeadCodec / UdpFirstProtocol.PacketAuth | 不同层次的加密、认证、分片和封装职责，需判定必要边界与重复层 |
| SocketConfig / SocksConfig / TransportConfig / RssTransport / RssTransportPolicy | 多个可独立开启 codec 的配置来源；TransportConfig.validateSecurity 当前未统一排斥 legacy + core 双开 |

以上已确认实现与配置职责重叠；不代表默认 weak 或所有连接已重复编码。EgressCodec 已有 ATTR_SELECTED/AUTO 防重机制，应保留并统一所有者。先复现实际组合，再删除冗余，不能凭 Handler 数量判断所有层都无用。

### 5.2 目标分层

```text
RSS / SOCKS5 / RPC / 其他 TCP 与 UDP
    -> 业务适配：路由、用户认证/权限、端口策略、限速、应用帧
    -> TransportConfig（唯一有效传输配置快照）
    -> Transport Core（唯一协议/codec 组装所有者）
        compression : stream zlib / datagram codec / NONE
        reliability : KCP / native TCP / 无可靠重传的 datagram
        datagram    : MTU / fragmentation / reassembly
        fec         : NONE / XOR / RS / Replication
        security    : AEAD / HMAC / key derivation / replay
        path        : UDP-first / pacing / TCP fallback / session
        egress      : TCP NONE / ZLIB_STORED / HTTP / server AUTO
    -> Sockets / Netty : connect, bind, bootstrap, resolver,
                         event loop, channel, socket options
```

这是职责图，不是强制每种路径串联所有层。流压缩与数据报压缩的生命周期不同；协议级数据加密与外部 SS/TLS/udp2raw 是不同信任边界；Egress ZLIB_STORED 是格式包装而非业务压缩。不能因为算法名相同就删除必要层。

- [ ] Sockets 仅保留 socket 创建/连接/绑定、Bootstrap、DNS、EventLoop、通用 Channel 操作、Socket options 与基础 IO 诊断；TLS 证书构造等通用基础工具可保留，但是否安装/何时安装由 Core 传输配置决定。
- [ ] addTcpClientHandler/addTcpServerHandler 暂作薄委托入口（不再自行做 profile/压缩/加密/egress 决策）；清点调用方迁移后，删除无引用入口。旧公共 API 如需暂保，仅做配置适配，不保留第二套运行时协议逻辑。不要为整理目录大范围机械搬迁。
- [ ] 引入单一传输 pipeline/codec 组装器（建议名 TransportPipeline），明确 physical carrier 安装和 logical session 安装的不同阶段，避免在物理 fallback TCP 上重复安装逻辑业务 zlib 或私有 AEAD。握手前/后、重连、切换、AUTO 识别分别验证。
- [ ] TransportClient/TransportServer 不再反向调用包含协议增强的 Sockets 逻辑；RSS TransportCoreCarrier/Lightweight、RssUdpFirstSession、AdaptiveTcpStream、普通 UDP adapter 使用同一 Core factory/codec 生命周期。
- [ ] 通用 Session/逻辑 Channel、认证握手、路径健康、FEC、pacing 从 RSS 特定实现逐步抽取或委托到 Core；RSS 保留 SOCKS CONNECT/UDP association、目标路由、DNS 业务、用户策略与限速。公共 Core 的 adaptive UDP 入口尚使用旧 AdaptiveTcpHandler/TCP anchor 的地方必须盘点；本轮优先统一组件与配置，不强迫所有公共 RPC/非 RSS 协议迁移成 UDP-first。明确纯 TCP RPC 继续纯 TCP。
- [ ] 无增强透明路径不新增私有 handshake/header、FEC、压缩或加密；普通 TCP/UDP/标准 SOCKS5 不强制经过私有协议。保留 plain 及显式合法 legacy wire 兼容，必要迁移单独记录，不静默改变。

### 5.3 TransportConfig 为唯一有效配置（不是删除业务配置）

- [ ] 将 SocketConfig 的 transportFlags/cipherKey/tcpCompressionLevel/egressConfig、SocksConfig 的 adaptiveProfile/security/UDP feature/端口策略与 TransportConfig 做完整字段、默认值、继承、热更新、缓存键清单。RSS 用户与端口策略生成 Core 有效配置，不再直接决定安装哪个 Handler。
- [ ] 先规范化为单一不可变或防御性复制的有效配置快照：profile、carrier、stream/datagram codec、compression level/threshold、inflate limit、MTU、security policy、auth secret reference、egress 与 handshake 策略；明确默认值与优先级、角色及信任边界。
- [ ] legacy SocketConfig/TransportFlags 仅在边界转换一次，配置冲突显式拒绝。例：COMPRESS_BOTH 与 enableCompression 同时开启，不允许装两套 zlib；CIPHER_BOTH 与 Core AEAD 同层双开必须拒绝或在明确迁移规则下归一。真正的多层外部协议安全有独立配置与边界，不混为重复。
- [ ] 不修改其余枚举数值；GFW 退役 bit 0x4000 继续拒绝，不恢复。保留用户所需端口保护、绕过、SS 用户限速、FAST RPC fail closed、密钥脱敏、缓存隔离；禁止把 authSecret 序列化到日志/JSON。热更新只影响新会话或显式认证迁移，不让存活 session codec 突然改变。
- [ ] 迁移后删除确认无调用的旧传输字段、转换分支、重复安装器；对仍有外部使用的公开入口写明适配/退役策略。不新增隐式兼容路径。兼容性范围以现有文档及测试为准，无法兼容的私有 wire 需显式版本协商、双端升级。

### 5.4 统一 codec 实现而非一刀切（compression / security / egress）

- [ ] 压缩：统一 zlib stream encoder/decoder 工厂、最大解压预算、异常和关闭处理、安装命名与幂等检查，替换 Sockets、TransportClient/Server、TransportCoreCarrier、RssUdpFirstSession 各自创建逻辑；保留 lazy encoder 避免未连接关闭时无效 trailer 的语义。TCP 普通不压缩的策略不因默认值迁移而改变；保护端口仅在显式允许时压缩，避免压缩与秘密混合产生风险。
- [ ] UDP：复用已有 RssDatagramCompression 实现及压缩收益/跳过策略（源码名 LZ4，实际 wire 算法需核对），不在本轮未经核实擅自更换算法。先恢复新路径功能，再按 weak 实测优化；流 zlib 不能直接装到 UDP datagram 上。
- [ ] 加密认证：盘点 CipherEncoder/Decoder、TransportAeadCodec、UdpFirstProtocol.PacketAuth、RssDatagramCipher/Mac、AdaptiveUdpPort。统一密钥派生、方向/epoch/nonce、replay 策略和公共密码学实现；流 AEAD 与包 AEAD 保留各自正确 framing。不能将同一逻辑层重复加密/认证当成安全提升，也不能删除可靠流跨路径、FEC 分片及控制面需要的独立认证。对 legacy adaptive 路径逐个验证真实编码次数后再合并或退役。
- [ ] Egress：保留 EgressConfig 唯一出口配置，NONE、ZLIB_STORED、HTTP、服务端 AUTO；仅 TCP stream 适用现有包装器，确认仅安装一次。不要为健康 UDP 机械增加 HTTP/zlib stream 包装；udp2raw 是独立载体，不算业务压缩或 Core Egress。GFW 不恢复。
- [ ] 建议目录 compression/security/datagram/egress/stream/fec/path；类名仅参考。优先小步重构与最少修改现有实现，不重复 copy 已有 codec，不新增运行时依赖。

### 5.5 防重复处理验收

| 路径 | 验证 |
| --- | --- |
| 公共 TCP / RPC | SocketConfig 单开、Core 单开、冲突双开、双方不一致、无 flags、NONE/ZLIB_STORED/HTTP/AUTO、TLS 外层；明确实际 pipeline 和 wire |
| RSS plain / 旧 Lightweight/Core | 原生无增强保持原 wire，保护/绕过端口和合法包装仍正确；不增加 UDP listener/探测 |
| RSS weak TCP over UDP | KCP 数据正常只使用预定 FEC/认证；业务压缩按策略一次，不安装 legacy cipher/额外 stream 包装；ACK/control 不因业务 codec 重复处理 |
| RSS weak 普通 UDP | 压缩按需、分片/FEC/认证边界正确，源数据报完整恢复；大包与不可压缩负载 |
| TCP fallback / 恢复 | logical codec 状态持续，物理 Egress 安装一次，未确认数据不会重复压缩或重复交付；切回 UDP 不保留无用 TCP |
| 安全 | RPC FAST、错/空密钥、降级、敏感控制操作、AEAD nonce、replay、解压炸弹、异常关闭、JDK8/21 PARANOID |

- [ ] 加入实际 encode/decode 计数、pipeline snapshot 和 golden wire / 端到端测试；区分业务 zlib、Egress ZLIB_STORED、外部 SS/TLS 必要加密。不得仅凭 Handler 名称或层数判定重复。基线抓包/trace 不记录敏感内容。
- [ ] 全仓静态清单：搜索压缩/加密/Egress 安装与 flags/config 读取，所有新增安装位置由 Core 单一工厂所有；没有重复执行和不受控的配置分支。

## 6. P0：补齐 UDP-first 普通 UDP 压缩、分片与 MTU（T05）

证据：[SocksUdpUpstream.java L1770–1786](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/socks/upstream/SocksUdpUpstream.java#L1770-L1786) -> RssUdpFirstSession.sendNativeDatagram -> [TransportPathManager.java L805–853](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/transport/core/path/TransportPathManager.java#L805-L853)，直接 datagramFec.encode；[RssUdpFirstSession.java L1403–1411](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L1403-L1411) 超 negotiatedMtu 拒绝。旧 [RssDatagramHandler.java L362–424](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/udp/RssDatagramHandler.java#L362-L424) 有压缩与分片。新路径未见完整接入，存在大包丢失/压缩回归风险；未实测复现，不宣称全部包已丢。

- [ ] 用可压缩和不可压缩的大数据报先复现，确认原有压缩收益、最大支持业务长度、SOCKS5 header 与端口策略。不能以 256B Echo 通过代替大包测试。
- [ ] 通用 DatagramCodec/Fragmenter/Reassembler 迁入 Core 或成为其唯一实现；复用已有 RssDatagramCompression、RssDatagramFragmenter 的可用算法与安全约束，而不是让新路径再通过整套旧 RSS handler。
- [ ] 推荐逻辑：完整业务数据报按策略压缩 -> 按协商最终 MTU 分片 -> 每个可恢复单元进入 FEC -> 每个外层 shard 认证/保护 -> pacing/carrier；接收逆序，认证后才能分配重组状态，恢复的分片必须符合认证/长度/会话契约。具体 wire 格式、安全边界、恢复 shard 校验以协议设计和测试为准。
- [ ] MTU 预算扣除 IP/UDP、外部 SOCKS/udp2raw、PacketAuth、FEC、分片 header 等实际开销，禁止依赖 IP 分片；限制原始报文长度、压缩膨胀、分片数、重组字节数/组数/TTL；乱序、重复、缺片、旧 epoch、恶意长度均安全处理。统一内存预算，分配前原子预留，失败丢弃不可靠报文并记录。
- [ ] 保留源目标地址与完整数据报边界；不经 KCP、不自动重发普通 UDP。TCP fallback 使用有界 length frame/TTL，明确压缩与重组处于逻辑还是物理层，切换时不重复编码、不跨 epoch 拼组、不重放过期包。
- [ ] 端口保护与 bypass 保留：需要加密的 UDP 端口拒绝未经授权数据；不因统一 AEAD/压缩而默默改写原有配置语义。plain 不新增功能。
- [ ] 测试近 MTU/超 MTU/最大合法报文、空/异常/不可压缩/高压缩比、双向 0–30% 丢包、burst/乱序、不同载体 MTU、fallback 前后、内存耗尽；验证无重复数据报、无 IP fragmentation、可解释的过期/超限丢弃、压缩实际收益。

## 7. P0：发送 Pacing 内存硬限（T06）

证据：[UdpPacingScheduler.java L142–167](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/transport/core/path/UdpPacingScheduler.java#L142-L167) MAX_BULK_HARD_PACKETS=1024 只对可选 parity/TTL 报文丢弃，可靠数据仍 addLast；未见 scheduler 直接使用 RecoveryMemoryBudget。KCP 核心原子预算已改善，不等于总发送队列硬限已达成。

- [ ] 全局恢复/传输预算（现 32MiB 候选）、peer、session 与单队列字节/包硬限，覆盖 KCP/ARQ/replay、FEC、sealed ByteBuf、pending cross-loop task、pacing queue、Netty 待发送缓冲；按实际持有容量和所有权预留/转移/释放，避免同一 buffer 重复计费。控制面保留有界额度，避免预算耗尽导致 ACK 死锁。
- [ ] enqueue 前 tryReserve，拒绝后立即背压或向 ARQ 返回明确未发送；KCP 不得持续产生无法入队的新数据/重传；未发送不应推进真实发送时间、误触发 RTO 或丢掉可靠数据。控制报文饱和也必须有可解释的限速、合并或可靠状态机重试，不能默默丢切换控制后假称成功。
- [ ] UDP send 成功/失败与 Netty writability/实际 socket 队列协调；预算释放唤醒受阻 session。所有正常、异常、切换、TTL 过期、close 路径都释放；不以 TCP fallback 逃避内存压力。
- [ ] 回归：低带宽、慢消费者、长时间不可写、并发预算争用、重复重传、FEC burst、跨 EventLoop 排队、控制流量；内存硬限不突破、无无限积压、可靠数据最终完整或明确失败，PARANOID LEAK=0。

## 8. P1：weak 性能专项

### 8.1 动态 deadline 调度（T07）

证据：[RssUdpFirstSession.java L97、L1221–1243](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L1221-L1243) 每 session 10ms scheduleAtFixedRate；TransportPathManager 已有 nextDelayMillis。1000 idle session 理论每秒 100000 tick 调用，不等同实际 CPU 或 OS 唤醒数。固定 tick 对 1ms FEC deadline 也有潜在影响，game 专有参数不在本轮调优。

- [ ] 使用 nextDelayMillis 合并 KCP update/check、FEC deadline、pacing、健康探测、切换重试、close/flush barrier、重建等时间点。按最早 deadline 进行一次性调度；新增数据/ACK/预算释放/状态变化可提前唤醒，避免 missed wakeup。
- [ ] 空闲无任务不高频扫描；每个 EventLoop 可用共享 deadline scheduler，先评估现有 timer 能力，避免引入额外线程或复杂全局锁。限制零延时 busy-spin，单次处理有界，取消陈旧任务，使用单调时钟。
- [ ] 验证 weak 吞吐/P99 无回归，空闲 10/100/500/1000 session 的实际 tick/CPU、活跃与空闲切换、FEC 8ms、控制/close deadline；共享修复也验证 game 1ms 超时，不承诺 JVM 硬实时。

### 8.2 多 Session 共享出口预算和公平调度（T08）

证据：TransportPathManager 每 session 独立 SendBudget / BdpPacingCongestionControl / UdpPacingScheduler；当前 4 并发吞吐明显不足。是否由竞争导致仍需观测，不能仅凭独立 controller 断言根因。

- [ ] 先采集各 session goodput、delivery rate、cwnd、snd/rmtWnd、RTT、retransmit、FEC encode/decode CPU、发送排队、socket drop、EventLoop CPU/profile、线程调度。区分 CPU/RS、实际公网、窗口/ACK、pacing budget 等瓶颈。
- [ ] 按可观测瓶颈选择轻量级共享 peer/carrier egress budget（保留 per-session KCP/CC、独立安全状态），DRR/等价有界公平调度候选；总体额度不是简单累加每条流的 BDP。服务端共享 socket 与客户端多个 socket 按实际出口/peer 组织，避免跨无关路径误限速；不能把端口跳跃当成独立额外带宽。
- [ ] 控制/短交互保留有界优先级和带宽额度，bulk 公平；所有 parity、copy、retransmit、ACK、实际线路字节计费，不能只在发送后统计。无单一 session 永久独占，不因共享控制器引入 HOL 或频繁跨线程同步。暂不设计新 multiplex wire 协议。
- [ ] 验收 1/4/8/16/32 并发聚合、单流公平性、冷/热及混合交互；若共享预算收益不足或成本过高，保留简单架构并记录证据，不强行引入复杂控制器。

### 8.3 weak 上传、单流及并发吞吐（T09）

- [ ] 下载与上传分别定位：客户端/server 发送节奏、接收 ACK 延迟、SACK/UNA、窗口限制、RTO/Karn、FEC 反馈、RS 开销、UDP socket 写水位、TTL/MTU 及实际丢包。现有上传 614.3 vs 3607.3 KiB/s 不足以认定 CPU 或拥塞控制单一根因。
- [ ] 保留现有内置 KCP 与 BDP 方向；先比较 KCP-only（实验开关，不新增公开 profile）、固定 RS 20:10、低 CPU 10:5、自适应 RS，固定载体与负载。检查动态 512→2048 的真实窗口/内存预算/对端通告是否有效，只有观测到窗口限制才调整。
- [ ] 对照 pacing 队列等待与真实发包时间，防止本地等待被错误计入 RTT/RTO。针对多流和方向性瓶颈分别改动、分别 A/B，禁止为了吞吐关闭全部拥塞保护或用 TCP repair 回退。
- [ ] 先达到 §3.3 吞吐/完成率与延迟门槛，再优化 adaptive RS 冗余、矩阵缓存、减少 ByteBuf 复制/分配、批量 flush、控制报文合并、业务压缩收益与 CPU。仅在测得收益时启用；普通 UDP 无 ARQ，保留更保守的降档策略。
- [ ] 记录总线字节/有效业务字节、FEC data/parity/padding、重传、CPU s/GiB、堆/direct/RSS、JVM GC；同等效果下优先省流量再省 CPU。避免只看某一方向的发送字节或 CPU 瞬时百分比。

## 9. P2：延期专项（保留，不遗漏）

- [ ] daily：docs/test-benchmarks.md §10.3 写 daily 关闭 FEC，但 FecEngineFactory DAILY 明确使用 XorFecEngine，内部复用 AdaptiveUdpFec。纠正文档为“自适应 XOR；实测是否激活待指标核实”，不未经证据将 19–20 KiB/s 认定为合理上限。后续专项验证 REPORT、parity、AIMD、cwnd、低丢包成本及相对旧版回归；本轮不调参。
- [ ] game：TransportPathManager.sendSealedKcpPacket 当前将可靠流数据与 parity 全置 BULK，短可靠交互的低延迟调度候选后置；以后在同载体、同 KCP 参数下对比两个 game，使用有界交互优先级且不破坏可靠语义。原生 UDP game 已有 INTERACTIVE；不自动合并两个 profile。
- [ ] 端口跳跃：RssUdpFirstSession.HOP_INTERVAL_NANOS 为 60s，核对旧文档/配置 30s 的设计差异，后续决定周期；此次主对照一律关闭 hop，只保留功能与互斥回归。不预设 hop 导致先前性能差距。
- [ ] 共享安全、资源、codec 修复仍需覆盖以上 profile 的正确性与基本性能无严重回归；P2 不阻塞 weak 专项发布，前提是公共硬门槛通过。

## 10. 实施顺序与 Commit 计划

| 阶段 | 内容 | 交付 |
| --- | --- | --- |
| W0 | 冻结 d6f26c5，隔离环境，C/D 固定载体测试及必要 A/B | 可复现脚本、有效配置脱敏记录、完整基线；若发现安全问题先修复 |
| W1 | T01/T02/T03 安全绑定、初始握手恢复、协商约束 | 失败复现/回归，真实同会话切换 |
| W2 | T06 Pacing 硬预算与控制/背压 | 并发与内存压力回归 |
| W3a | T04 有效 TransportConfig、TransportPipeline、Sockets 薄委托、冲突配置拒绝 | RPC/公共 TCP/RSS pipeline 及 wire 对照 |
| W3b | T04 统一 compression/security/egress factory，清理重复入口；逐步抽取通用 Session | 编码计数、认证边界、plain 兼容 |
| W4 | T05 普通 UDP 压缩/分片/重组/MTU | 大数据报、压缩收益与异常回归 |
| W5 | T07 动态 deadline，T08/T09 weak 方向性/并发瓶颈优化 | 单项 A/B、指标、每项独立 commit |
| W6 | §3 C/D 正式主对照、多轮长流、1vCPU/768MiB 24h、双 JDK 完整回归 | 最终报告、剩余问题与回滚说明 |

- [ ] 每阶段单独 commit，可定位、可回滚；测试先写失败用例再修，不能只改测试断言。W3/W4 可按依赖细分小 commit，先消除重复安装再机械删除无引用实现。安全/大包/内存风险不得为性能延期。
- [ ] 更新 docs/rss-transport.md、docs/test-benchmarks.md、docs/reference/net/core.md、docs/roadmap-plan.md，记录 W0–W6 实际 commit、通过/失败/跳过项、实测数据和未完成事项。原两份计划保留历史，不把新计划写成已执行。
- [ ] 最终硬门槛：五档契约和外部标准协议不变；GFW 不恢复；配置/安装单一所有者；安全认证不降级；可靠流正确、普通 UDP 保留边界与非可靠语义；Pacing 与全局预算硬限；UDP 健康时无业务 TCP fallback；同一存活会话切换通过；udp2raw/hop 互斥。
- [ ] weak 正式成绩以 C/D 为主，实际线路流量和 CPU 必须记录。若吞吐、尾延迟、24h 或外置载体验收未通过，明确留项，不能标完成或宣称全面超过 Hysteria2。

## 11. 非目标与风险

不更换现有 KCP/RS/XOR/复制算法基础，不新增公开 profile、JAR/JNI 或自动启动 udp2raw，不大规模重写 QUIC/Hysteria2，不将所有 RPC 强制改成 UDP-first，不顺手修改 DNS/NodeRegistry/用户限速业务逻辑。Transport Core 单一所有者不等于所有 wire 协议合并为一个格式。重复实现、握手缺口及 MTU 风险已由静态调用链定位，但实际重复编码、资源耗尽及安全场景需复现。共享出口公平算法、具体类名、80% 吞吐和 110% P99 是候选方案/前案门槛，按实测调整需记录原因。本文未执行 Java 修改、Maven、公网或 udp2raw 压测。
