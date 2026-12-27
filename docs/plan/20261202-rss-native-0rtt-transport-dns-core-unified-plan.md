# RSS 统一实施总计划 V3：Native 0-RTT、多路复用、自动载体管理、Transport Core、DNS Core 与 weak 性能

> 2026-12-02；合并基线 [master 405f6d71](https://github.com/RockyLOMO/rxlib/commit/405f6d71da3a78653e39c4272daf72a81853dbf7)。
> 用户决策：合并前述两份计划及对话中的原生协议设计，直接从支持 0-RTT 的最终协议开始，不先交付过渡 1-RTT 协议；优先复用 rxlib 自身公共能力；weak 性能与 DNS Core 同轮实施。V2 用户确认方案 B：共享 Transport Session、每可靠 Stream 独立 KCP；本轮正式实现多路复用，24 小时长稳测试原暂缓；2026-12-03 用户改为 1h 稳定性验收，替代本计划的 24h soak。V3 用户确认保留旧 RSS SOCKS5 增强协议；外部 udp2raw 由 RSS 自动创建/维护/释放，Server 单实例共享，端口跳跃 Server 全局共享端口池；udp2raw 不再加密，原 RSS 包作为透明 payload 发送，不重复压缩/冗余。
> 本文是新的唯一实施入口；两份原计划保留历史，不作为独立执行任务：[weak/Transport Core](20261202-rss-weak-performance-and-transport-core-consolidation.md)、[DNS Cache V2](20261202-rss-dns-cache-background-refresh.md)。继续承接 [UDP-first](20261201-rss-udp-first-kcp-udpspeeder-plan.md)、[Review 加固](20261202-rss-udp-first-review-hardening.md) 和 [DNS 路由](20261130-rss-dns-routing-refactor.md)。以下原计划证据均保留其源码基线，不宣称已经修复。本文件仅计划，不是实现报告。

## A. 总决策与冲突消解

- 架构一步到位，提交仍分可独立回归的小阶段；Native 的 0-RTT、冷连接 1-RTT、多路复用、早期数据拒绝/恢复、TCP 备用路径从第一版 wire 同时设计，不发布临时 HELLO+CONNECT 协议后再废弃。
- 按 AGENTS.md 使用框架线程池、对象池、Tasks/WheelTimer、MemoryCache/H2StoreCache；Netty EventLoop 保持亲和性，不把异步 IO 转成阻塞任务。Transport Core 是传输唯一所有者；DnsResolveCore 及其公共组件是 DNS Core，不另起重复 DNS cache、resolver 或刷新系统。
- 优先级：安全、正确性、资源硬限 P0；Native 0-RTT、方案 B 多路复用及 DNS Core 作为本轮交付；weak 先稳定延迟/完成率/吞吐，再省流量、CPU；daily/game 参数专项后置但共同代码必须回归。五档不增加；两种 game 独立。
- plain 现有透明协议与默认行为完全不变，不自动加入 Native 私有握手、KCP 或 FEC。Native 首轮针对四个增强档；将来若需要显式 native+plain，单独确认协议契约，不能借本轮改变 plain。外部 SS/标准 SOCKS5/目标 TCP/UDP 原样。
- 区分三个维度：业务协议（Native/现有 SOCKS5 兼容）、传输 profile（五档）、物理路径（增强档 UDP 优先、TCP 备用）。UDP 不可达只触发路径切换，不触发协议降级；RPC 暂时断开不代表旧版或标准 SOCKS5；错密钥/认证失败/保护端口不得降低安全级别。标准 SOCKS5 最终出口仅 plain；嵌套 SOCKS5 载体可承载 Native，不混淆外层 CONNECT/ASSOCIATE 与内层业务协议。
- 保留旧 RSS SOCKS5 增强协议及其合法增强档/载体能力，Native 优先但不强制淘汰；标准第三方 SOCKS5 降级为 plain 与旧 RSS 增强兼容是两种不同情况。共享传输算法与载体管理，不另造第二套 KCP/FEC/加密实现，不要求旧 peer 支持新 wire/自动载体 RPC。
- 四个增强档按上游配置可选 Direct / Hop / 外部 udp2raw；同一 Session/上游 hop 与 udp2raw 严格互斥，同一 Server 可同时服务三类。RSS 自动管理载体为本轮 P0，详见 C；不再要求用户为每个上游手动部署固定 UDP 映射。外部程序仍为预装原版可执行文件，无新增 JAR/JNI。
- DNS 只使用当前合法出口；Native 不替代 DNS Core，不让 RPC 能力选择绕过 DNS 路由/ACL。DNS 默认与 V2 一致，保留简洁单任务，不将 transport 动态调度/CPU 监测用于 DNS。
- 本计划原 24h soak 改为 1h（60 分钟）稳定性验收，列入下一轮 weak 修复后的验收，不再要求 24h 才能完成；仍执行单核 768 MiB、60–300s 流量对照、并发/内存/泄漏/生命周期及故障回归。1h 不证明 24h 或长期无泄漏。DNS stale 24h 保留期限不变。
- 下文 T/D 保留原计划具体证据和工作项，A/N/Z 具有新增决策和统一执行顺序的优先权；历史编号 W、D 阶段仅用于追溯，不再各自单独发版。

## N. P0：RSS Native 0-RTT 最终协议

### N1. 现状与职责边界

- [RssUdpFirstSession.java L1041–1105](https://github.com/RockyLOMO/rxlib/blob/405f6d71da3a78653e39c4272daf72a81853dbf7/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L1041-L1105) 先等 UDP HELLO_ACK，派生 PacketAuth，再在逻辑 Channel 发送 SOCKS5 CONNECT，省 greeting/auth 但仍需 2 个 RSS 协议 RTT，另有目标连接耗时。
- [UdpFirstProtocol.java](https://github.com/RockyLOMO/rxlib/blob/405f6d71da3a78653e39c4272daf72a81853dbf7/rxlib/src/main/java/org/rx/net/transport/core/path/UdpFirstProtocol.java) 当前 RXU3 HELLO 包含 profile、carrier、flags、MTU、sessionId、epoch、clientNonce、peerId，没有目的地址；正常包密钥依赖 client/server nonce，不能直接复用为 0-RTT 密钥。
- [SocksRpcCapabilities.java](https://github.com/RockyLOMO/rxlib/blob/405f6d71da3a78653e39c4272daf72a81853dbf7/rxlib/src/main/java/org/rx/net/socks/SocksRpcCapabilities.java)、[SocksRpcCapabilitiesCache.java](https://github.com/RockyLOMO/rxlib/blob/405f6d71da3a78653e39c4272daf72a81853dbf7/rxlib/src/main/java/org/rx/net/socks/SocksRpcCapabilitiesCache.java) 已有能力 flags、TTL、single-flight、失效机制；[RssUpstreamManager.java](https://github.com/RockyLOMO/rxlib/blob/405f6d71da3a78653e39c4272daf72a81853dbf7/rxlib/src/main/java/org/rx/util/rss/RssUpstreamManager.java) 已建 RPC facade。扩展已有能力而不是第二套 registry/cache。
- Transport Core 管理通用握手、票据/密钥、早期帧、会话、可靠流、数据报、路径、资源；RSS Native adapter 仅定义 OPEN 的目标、用户/端口策略、响应码、连接/数据报路由。Core 不依赖 RSS、SOCKS5 或业务 DNS；用受限的通用 open metadata/业务回调。DNS Core 统一 resolver/cache；RPC 是鉴权后的控制面/票据分发，不搬运业务流，不要求每条流先发 RPC。公共纯 TCP RPC 本轮仍纯 TCP FAST。

### N2. 协议选择与协商

- [ ] 建议配置 protocol=auto|native|socks5（仅内部跳；命名待实现审核），zeroRtt=true|false（增强档且已认证 Native 支持才生效）；plain 默认保持现状，非法组合显式拒绝。auto 优先 Native，明确不支持时才允许合法旧 SOCKS5 兼容；native 强制时拒绝无能力对端。不得因选择 socks5 隐式放弃增强/强制加密。
- [ ] 扩展已认证 capabilities，返回 Native wire version/range、0-RTT、多路复用能力与并发 stream/flow 上限、服务器实例/generation、支持 profile/carrier/security/MTU、ticket grant 支持。利用现有 RPC 连接建立/后台健康维护合并请求，缓存有界并按 peer/user/credential generation/route/security/profile/carrier/MTU/version 隔离。不要在每条业务流热路径调用 capabilities 或阻塞 EventLoop。RPC 暂断时已有有效票据与活会话继续；无票据但已知支持 Native 时冷 1-RTT；能力未知时按显式配置与安全策略处理，不把超时当成“不支持”。
- [ ] 新 Native wire 明确版本（建议新 RXU/RXTC 版本，最终编号先审查现有 demux 与位域），现有 v3/Lightweight 与外部 SOCKS5 的可兼容范围通过双端测试明确；保留旧 RSS SOCKS5 增强协议 adapter 和合法 wire 兼容，复用公共增强算法；不可将旧增强能力当作 plain 或删除其仍在使用的入口。未知/错误版本不得被误解析成明文 SOCKS5。需要双端升级时明确记录，支持滚动升级的组合须测试。
- [ ] 认证后的能力撤销/ACL/用户密钥/路由或配置 generation 变化立即失效票据及新 OPEN 权限；活会话按已有策略显式关闭或继续，禁止热更新时半途改变 codec。RPC 返回 grant 不等于授权任意出口，Server 每次 OPEN 重新检查当前策略及限速。

### N3. 首包格式与三种建连路径（同一协议）

候选逻辑帧（不锁死字段字节数，先写 wire spec/golden vectors）：

```text
SESSION_OPEN / SESSION_ACK: version | sessionId | peer/ticketId | epoch |
    nonce | profile/carrier/security/MTU | multiplex capabilities/limits | auth tag
    optional first STREAM_OPEN / DATAGRAM_OPEN (early envelope)
STREAM_OPEN / DATAGRAM_OPEN: sessionId | streamId/flowId | openId |
    authenticated open metadata (host/port for RSS) | optional early bytes
OPEN_RESULT: same sessionId + streamId/flowId + openId | status | early status
STREAM_DATA / ACK / FIN / RESET: sessionId + streamId + stream state
DATAGRAM / FLOW_CLOSE: sessionId + flowId + datagram state
PATH_* / SESSION_CLOSE / GOAWAY: session-level authenticated control
All frames authenticated; physical packet sequence/epoch is session-level,
reliable sequence/offset and reassembly are stream-level.
```

- [ ] 冷连接：无有效 grant、无可用 Session，发送认证 SESSION_OPEN + 首个 STREAM_OPEN/DATAGRAM_OPEN（同一新协议的 cold form）；服务端验证参数/目标、并行实际出站解析/连接，返回握手结果和目标连接结果（可分开通知避免目标慢阻塞密钥确认）。不再在 Native 逻辑 Channel 追加 SOCKS5 CONNECT/ASSOCIATE；目标连接结果仍需等待实际成功，不能提前向本地 SOCKS5 应用返回虚假成功。冷路径不接受任意早期业务。
- [ ] 热建 Session：无可用 Session 但控制面提前得到 grant，直接发送 0-RTT SESSION_OPEN + 首个业务 OPEN；可携带已可用的 bounded early data（按 N4/N5）；服务端无需再等待一次客户端握手才能处理 OPEN。SESSION_ACK 确认正常 epoch/key，独立 OPEN_RESULT 明确该流 early accepted/rejected/committed offset。第一版即实现三条路径并测试，不先做独立过渡版本。
- [ ] 已认证活 Session：直接发 STREAM_OPEN/DATAGRAM_OPEN，不重新认证、不申请 ticket、不重新建底层连接；无需等待新传输握手即可发 OPEN 与安全策略允许的首批业务数据。每流目标连接结果独立返回，不将 Session ready 当成目标 CONNECT 成功。此为 session reuse（零新增握手），不同于新 Session 的 ticket 0-RTT；分别统计。并发首次连接 single-flight 建 Session，其余 OPEN 有界排队或合并，禁止为每流创建父 Session。
- [ ] RPC 发放短期可复用授权（grant/ticket + early secret，仅认证加密通道传输），每个 OPEN 另有唯一随机 ID/nonce，服务端实例绑定；优先利用已有控制连接，不为每条业务连接预建 TCP 或要求 RPC 常在线。票据有效期/提前更新窗口初始候选 5min/最后 1min，按容量与实测调整；客户端仅内存缓存，不写日志/磁盘。控制面权限和密钥派生域与业务分离。实际 ticket 格式、签发密钥/回收和生命周期先评审再锁定。
- [ ] UDP 热路径首包限定于有效 MTU；超限 metadata 拒绝或走受限冷路径，绝不靠 IP 分片。早期可发送字节由真实 MTU、票据上限与预算共同决定；剩余数据由正常 KCP/stream 流处理。普通 UDP 首数据报可作为 early datagram，仍保留源/目标/边界/TTL；不自动重发普通 UDP payload。重复 OPEN 重试不得重复投递首数据报。
- [ ] 0-RTT 表示发送 OPEN/允许的 early data 无需预先等待本次 RSS 握手响应，不表示目标 TCP 建连、DNS、外层 SOCKS5 或 TCP 三次握手为零，也不保证本地应用会在 CONNECT 成功前提供 payload。单列 0-RTT OPEN 和 actual early data 命中率。

### N4. 安全、重放、幂等与密钥（硬门槛）

参考 [RFC 9001 §9.2](https://www.rfc-editor.org/rfc/rfc9001.html#section-9.2) 与 [RFC 9846 §8](https://www.rfc-editor.org/rfc/rfc9846.html#section-8) 的 early-data 重放风险；本项目不是 QUIC/TLS 实现，不据此宣称达到其安全证明。

- [ ] 保持 FAST AES-128-GCM + HMAC-SHA256 和强制保护端口；ticket、early traffic、normal traffic、方向、协议版本、profile/route、session/openId/epoch 与 streamId/flowId 上下文绑定并分离派生，规范 KDF/nonce 编码、AAD、密钥生命周期、密钥轮换；不直接使用现有依赖 serverNonce 的 PacketAuth 作为 early key，不复用 nonce 加密不同明文。使用已有密码学公共组件和标准 KDF，禁止自创 XOR 认证。PSK/early data 不宣称前向保密；明确泄露边界。
- [ ] 先做长度/版本/低成本认证/票据权限/源地址校验及 anti-amplification（未验证地址最多 3 倍已收字节作为候选硬限，不提前无限发送），再分配会话/KCP/RS/目标 socket。地址改变时做认证 challenge，必要时退回同一 Native 的冷握手；不能仅凭长期 PSK、IP 或收到 RPC 返回就信任任意 UDP 源地址。
- [ ] 原子 claim (server instance/generation, authenticated peer/user, grant/session identity, openId)，绑定 streamId/flowId，记录不可变请求摘要及状态（CLAIMED/CONNECTING/ACCEPTED/REJECTED/CLOSED）。重复相同请求返回既有状态/ACK，不二次 connect 或 forward；同 ID 不同内容拒绝；保留 tombstone 至票据/合法重试窗口结束，容量满拒绝新的 early request，不淘汰仍有效的防重放记录。不得用普通 LRU 命中作为唯一抗重放依据。
- [ ] 服务端重启/多实例：票据绑定实际服务实例和启动代数，旧代一律拒绝 early；无跨实例原子去重不得在另一个实例执行同一 early OPEN。认证失败、密钥轮换、配置撤销 fail closed；内存预算不足时拒绝 early，不清空 replay state 后继续接受。ACK 丢失不表示未执行，禁止用新 ID 自动重试不确定结果。
- [ ] 0-RTT OPEN 本身会创建出站连接，必须按上述原子 claim、授权、源地址和资源保护处理；先确认并记录一次 OPEN 执行再触发外部副作用。重试必须复用原身份/请求摘要；超时后若无法证明没有副作用，失败或恢复原会话，不自动转标准 SOCKS5 或换 peer 重放。
- [ ] 任意 TCP/UDP 业务数据默认不在未确认阶段向目标转发；支持首包加密携带与有界缓冲，确认安全后按 offset/ID 一次交付。显式允许 early forward 的业务仅限有明确可重放语义或可证明同实例有界去重的适配，并经安全测试批准；透明代理无法判断任意应用是否幂等，默认不允许盲目 early forward。不要声称在进程崩溃、外部目标副作用未知时提供端到端 exactly-once。实际 early forward 和仅提前缓存分别统计。
- [ ] 明确 early 拒绝语义：只有可信、绑定原 ID 的明确 NOT_EXECUTED 才允许进入冷握手重新提交；已接受/状态未知只恢复同会话、查状态或显式失败；旧 grant 失效时不得无条件重发已可能执行的 early data。KCP ACK、应用 offset ACK 与目标实际交付状态分开；保持 FIN/半关闭/RESET 正确。
- [ ] 测试抓包重放（同/跨地址、跨 TCP/UDP、跨用户/peer/instance/版本）、重启、票据过期/撤销、并发重复、首包篡改、合法签名非法配置、nonce 冲突、内存满、地址未验证放大、目标连接失败/半成功、丢 ACK 后重试、回退后迟到包。验证不重复建立目标连接、不重复转发，不因攻击驱逐正常 session；认证失败无降级。

### N5. 与路径、资源、会话复用和性能的集成

- [ ] 继续使用 T01/T02/T03 四阶段原子切换；初始 OPEN 半成功/ACK 丢失时共享 openId 和 replay 状态，TCP_BIND 新 challenge，禁止用另一协议重新开同一业务。增强档 20s 无有效 UDP 回包且探测失败（10–30s 配置；本地确定性不可用例外）才 TCP，恢复需两次独立认证探测。TCP 承载同 Native session，不再通过新的 SOCKS5 CONNECT；健康时无业务双发。
- [ ] 实现 N6 方案 B：共享认证 Transport Session、物理 UDP socket/路径、pacing/出口预算与 timer；每可靠 Stream 独立 KCP、有序状态、offset、压缩状态、流控及关闭；native UDP 独立 DatagramFlow，无 KCP。禁止多个业务共用一个 KCP 有序队列；兼容协议仍按合法旧路径处理。
- [ ] 初始建议单 OPEN early buffer 不超过 16KiB 且首包不超过有效 MTU、全局 32MiB 候选共享预算包含 pending OPEN、early buffers、replay metadata、候选连接、KCP/FEC/Netty；每 peer/user/session/stream 有界且保留控制面额度。具体上限按实际容量校准；已接收可靠数据不静默丢弃，预算失败走背压/明确拒绝。复用现有 timer/cache/pool，不每 OPEN 起线程。
- [ ] Native adapter 与 SOCKS5 adapter 复用同一目标路由、用户/ACL、remote unresolved host 解析、SS 入口限速、DNS Core 与 TransportConfig；禁止重复安装业务压缩/AEAD、重复解析 DNS 或双重计费。控制帧优先有界发送，不被 FEC group timeout 拖延；业务压缩保持策略，早期 metadata 不与秘密共压缩。
- [ ] 新增指标：protocol/version、capability cache hit/miss、ticket hit/expired/reject、cold/hot open RTT、time-to-target-connect、actual early bytes buffered/forwarded、early rejected/unknown、replay blocked、per-peer open budget、RPC per-open 次数（热路径应为零）、同 session path switch、session reuse hit/miss、streams/session、active/idle sessions、per-stream 排队和公平性；控制标签基数，不记录密钥/票据/目标敏感内容。
- [ ] 设计验收：模拟 RTT 50/150/250/400ms，旧 SOCKS5 扩展 vs cold Native vs warm Native；热 OPEN 在首个发送批次，cold 只需一个 Native 协议往返（不含目标连接），实测 TTFB/完成率/冷启动 CPU/流量。零 RTT 不是 0ms，不用丢请求降低 P99。TCP/UDP、直连 RSS/嵌套 SOCKS5/固定 udpclient、外部标准 SOCKS5、五档 profile 和 13 个载体组合回归；plain golden wire 不变。错密钥、无 RPC、旧 peer、能力更新及路径切换均覆盖。

### N6. P0：方案 B 多路复用（本轮必做，非预留接口）

#### N6.1 目标模型与隔离

```text
TransportPeer (authenticated peer + allowed route)
  └── TransportSession (compatible effective configuration)
        ├── ReliableStream A: KCP A / window / offsets / FIN
        ├── ReliableStream B: KCP B / window / offsets / FIN
        ├── DatagramFlow C: datagram / TTL / association
        └── DatagramFlow D: datagram / TTL / association
        shared: authenticated envelope, epoch, UDP carrier,
                path state, fallback TCP, scheduler, budget
```

- [ ] 优先重构现有 TransportSession、TransportPathManager、RssUdpFirstSession/Hub/Channel、KcpCore 与 FecEngineFactory，形成 Core 的 Peer/Session/Stream/Flow 边界；类名仅候选，不平行重写整套。RSS 每个 TCP 业务 Channel 对应独立 Stream，UDP association/合法路由 flow 对应独立 DatagramFlow。保持真实目标连接与业务连接对应，不复用无关目标 TCP。
- [ ] Session pool key 隔离 authenticated peer/用户及授权 scope、credential/config generation、route/outer carrier、profile、有效 MTU、security/保护端口、compression policy、egress、wire version；不跨用户/密钥/不同 profile/安全策略共享。目标地址是 stream metadata；每次 OPEN 仍执行 ACL/端口策略/限速，只有有效配置兼容才复用。plain、外部标准 SOCKS5 不强制 multiplex。
- [ ] 默认复用兼容活 Session；不为每流开底层 Session，也不强制全 peer 仅一个 Session。Session/Stream/Flow 上限、空闲回收、per-peer 数、内存/FD 均有界；满载背压或在预算内新建 Session。初始候选每 Session 64 个并发逻辑业务、每兼容 key 最多 2 个活 Session、空闲 60s 回收；按基线确定，禁止预分配所有窗口/缓存，容量满不触发协议或 TCP 降级。
- [ ] Stream ID/Flow ID 明确命名空间、分配方向/冲突、会话内唯一且不重用（耗尽 drain/新 Session）；认证 header/AAD 绑定 sessionId、stream/flow ID、类型、epoch 与 packet sequence；openId 幂等重试；未确认/已关闭 ID 有界丢弃或 RESET，未知 DATA 不自动分配 stream。防重放窗口覆盖合法并发乱序范围。
- [ ] Session CONNECTING/ACTIVE/DRAINING/CLOSED 与物理路径状态独立；Stream OPENING/ACTIVE/HALF_CLOSED/CLOSED/RESET；DatagramFlow 按 idle/TTL 回收。单流失败/FIN/RESET 只影响本流，最后一个流关闭后 Session 可留待复用；GOAWAY 停止接新流并有界 drain。父 Session 失效才影响全部子流，不盲目重连重放副作用。热更新隔离 generation。
- [ ] Session 拥有 EventLoop 或现有安全调度边界，跨 loop 操作保持有序与引用计数；复用 Tasks/对象池/Netty allocator，统一 deadline 仅活跃子流注册，不每流固定 tick；禁止阻塞 RPC/DNS/H2。

#### N6.2 独立可靠传输与共享出口

- [ ] 每可靠流独立 KCP conv/序号、send/receive window、ACK/UNA、重传、RTT/RTO、reassembly、业务压缩、offset/FIN/RESET，按需分配。共享 carrier 不在 KCP 外再增加全 Session UDP 有序重传层。普通 UDP 独立数据报边界、非可靠语义、TTL，不进任何 KCP。
- [ ] Session 共享密钥体系而非重复 nonce；优先全 Session 单调 packet sequence + 每方向/epoch 密钥，stream/flow ID 与 frame type 纳入认证；若采用独立子流 key/seq 则严格域分离。切换/rekey 防 nonce 回绕。控制帧独立有界幂等重试，不被 bulk 丢包卡住。
- [ ] FEC 初版按 Stream/Flow 独立分组，工厂/矩阵缓存共享；不跨业务流、epoch、安全上下文或 profile 组包，不等其他流填组。控制帧不等待 FEC；保留各档参数、普通 UDP 无 ARQ。跨流 FEC 仅后续有证据再评审。
- [ ] 真实 peer/carrier 出口统一拥塞预算，Session 统一 pacing，子流独立 KCP 窗口/流控；单一总带宽控制权，不将 N 条 cwnd/BDP 简单相加。实际 wire bytes（头、ACK、FEC/复制、重传）计费。DRR/等价有界公平调度候选，控制/短交互有界优先，bulk 不独占；慢消费者不阻塞其他 Stream。P0 基础公平/硬限必做，T08/T09 细调。
- [ ] global/peer/session/stream 预算与背压覆盖总/每流窗口、队列、pending OPEN、replay、FEC/重组及 fallback；保留控制额度，慢流只暂停自身，不无限积压、不降级；关闭释放 ByteBuf、KCP/FEC、目标 channel、定时器、预算。验证 768 MiB 下无跨流内存放大。

#### N6.3 共享路径切换与故障边界

- [ ] Session 物理路径/epoch 统一；健康 UDP 时所有业务流 UDP，持续不可达才在 Session 层一次 dial/认证/绑定 fallback TCP，不每 Stream dial。保留 20s 默认、10–30s 范围、两次认证探测回切、四阶段 PREPARE/READY/COMMIT/COMMIT_ACK。OPEN/FIN/RESET 与切换竞态按 barrier 与 openId 幂等处理，不双发。
- [ ] 切换冻结旧 epoch，保存各可靠流发送/接收 offset/ACK cursor 与未确认数据；有界 per-stream resume state 分批控制帧协商，仅重放未确认可靠数据，不重复交付、不跨 epoch FEC；普通 UDP 不主动重发。新 OPEN 受控排队或新路径确认后发送；失败按真实状态恢复/关闭，不重新连接目标。KCP ACK 不等同目标已收数据。
- [ ] 共享原生 TCP fallback 固有跨流 TCP HOL；方案 B 隔离保证针对健康 UDP 的独立可靠交付，不宣称 TCP 消除 HOL。用有界 frame/公平排队降低影响；单流慢、拥塞或丢包不触发 fallback。共享 Session 故障影响多个流，允许受控多 Session，不追求最大复用率。
- [ ] hop/udp2raw 互斥，每 Session 一个选定 carrier；NAT rebind/端口跳跃/映射重启在 Session 认证路径层处理，不重建每流。外层 SOCKS5 必要 TCP 控制连接独立统计。

#### N6.4 必须验收

- [ ] 同兼容 key 1/4/8/16/32 并发可靠流 + 多 UDP flow，核对 Session 复用、目标与独立 KCP、热 OPEN 无新握手/RPC、单流失败/FIN/RESET 不影响其他流；不同用户/ACL/安全/载体不能串用，未授权 ID 拒绝。
- [ ] 确定性丢 bulk Stream A 有序数据，验证 Stream B 可交付数据不等待 A 修复；慢读/零窗口/bulk 与短交互混跑，记录 P95/P99/完成率/聚合与单流 goodput、公平性、内存峰值。共享拥塞可影响延迟，禁止额外跨流有序阻塞。
- [ ] 并发首次 OPEN、重复 OPEN、迟到 ACK、ID 冲突/重放、未知 ID flood、预算耗尽、close/reload、GOAWAY、空闲回收、Session 上限、序号回绕、控制丢失；无重复目标 socket、泄漏、串流、无界队列。
- [ ] 多活 TCP Stream + UDP Flow 同时 UDP→TCP→UDP、单向黑洞、TCP_BIND 重放、切换中新增/关闭流、ACK 丢失；每流 SHA-256/顺序、数据报边界/TTL、目标连接不重复、旧路径关闭、业务单路径与同会话恢复；另测 TCP fallback HOL。
- [ ] 比较旧 per-flow session、Native 单流与复用模式的 session/socket/tick 数、握手/RPC/线字节、CPU s/GiB、堆/direct/RSS、TTFB/P99；不以复用率替代性能。参数可调整但不退回单 KCP 多业务。

## C. P0：统一自动载体管理（Direct / Port Hopping / 外部 udp2raw）

### C1. 现状、目标与所有权

- 基线 [aac4c8a](https://github.com/RockyLOMO/rxlib/commit/aac4c8a5363b4c2187a63a23078e0a7703c54a2e)：[RssUpstreamManager.java](https://github.com/RockyLOMO/rxlib/blob/aac4c8a5363b4c2187a63a23078e0a7703c54a2e/rxlib/src/main/java/org/rx/util/rss/RssUpstreamManager.java#L587-L601) 当前要求外部固定映射；[RssServer.java](https://github.com/RockyLOMO/rxlib/blob/aac4c8a5363b4c2187a63a23078e0a7703c54a2e/rxlib/src/main/java/org/rx/util/rss/RssServer.java) 使用 fixedUdpPort；[AdaptiveUdpPort.java](https://github.com/RockyLOMO/rxlib/blob/aac4c8a5363b4c2187a63a23078e0a7703c54a2e/rxlib/src/main/java/org/rx/net/rss/tcp/AdaptiveUdpPort.java) 有主/别名端口、探测；[rss-udp-hops.sh](https://github.com/RockyLOMO/rxlib/blob/aac4c8a5363b4c2187a63a23078e0a7703c54a2e/rxlib/src/main/resources/rss-udp-hops.sh) 已有 nftables 配对映射、stdin EOF/trap 清理；[deploy/rss-hops.sh](https://github.com/RockyLOMO/rxlib/blob/aac4c8a5363b4c2187a63a23078e0a7703c54a2e/deploy/rss-hops.sh) 已有端口预留和防火墙部署；[ShellCommand.java](https://github.com/RockyLOMO/rxlib/blob/aac4c8a5363b4c2187a63a23078e0a7703c54a2e/rxlib/src/main/java/org/rx/core/ShellCommand.java) 已有进程树关闭/正常退出 hook。
- 仓库原 org.rx.net.socks.Udp2raw* 是 Java 自有 UDP 数据报封装，不等于 wangyu-/udp2raw 外部 raw socket 程序；现有 SocksRpcContract.openUdp2rawTunnel 等接口需先核对语义，不能误复用旧 wire/密钥/压缩/冗余作为外部进程控制。新能力名/版本明确区分 ExternalRawCarrier，保留仍被旧协议使用的 Java 实现及兼容接口，不再增加重复算法。
- Transport Core 拥有通用 TransportCarrierManager/CarrierLease/DirectUdpCarrier/PortHoppingCarrier/ExternalUdp2rawCarrier（类名建议）；复用现有固定入口、AdaptiveUdpPort、ShellCommand、Disposable、Tasks、线程池与 EventLoop。RSS 只将上游有效配置、认证 RPC 授权映射到 acquire/release；不让 Core 依赖 RSS 业务。公共载体资源以 RSS runtime/server 为所有者，按实际物理入口管理，不按用户、Stream、Flow 启进程或创建跳跃范围。
- 配置/实例关系：plain 不支持 hop/udp2raw；四个增强档可选，默认两者关闭；每上游和 Session 互斥且热更新/协商同样检查。Native 与旧 RSS 增强通过已认证 capability 判断自动载体支持；旧 peer 如只支持原显式映射或 hop 静态范围，保留其合法兼容方式，不自动降安全。外部标准 SOCKS5 最终出口仅 plain；嵌套 SOCKS5 不可假定能传 raw socket 封装，只有已验证的映射/载体才允许。

### C2. udp2raw：Server 单实例、Client 按上游复用、透明载荷

- [ ] 一个 RSS Server runtime 默认且本轮只管理一个外部 udp2raw Server 实例、一处公网 raw 入口、一处逻辑固定 UDP 入口；所有兼容客户端共享该实例。Server 全局确定 raw mode、外部认证参数、可执行版本、入口与本地转发配置；冲突申请拒绝，不能由客户端改变共享实例参数或另开 Server 实例。RSS 用户/Session 仍独立鉴权、限速、ACL、重放保护及资源配额；不依赖外部共享载体密钥区分用户。若部署多个独立 RSS Server 实例，各自有独立资源所有权及不冲突端口。
- [ ] RSS Client 每个不同远端 raw endpoint/兼容 carrier key 至多一个外部 udp2raw Client 进程，多个上游项实际指向同一兼容入口时复用；多个不同 Server 各自实例。多 Stream/Flow/Session 共享该本地映射，不为每个连接启动进程；根据真实 udp2raw conversation/socket 解复用做并发回归。原生 UDP 和 hop 不启动 udp2raw。服务端公网端口在管理员允许范围内分配，客户端本地 UDP 回环端口独立分配；不要求两端本地端口号相同。TCP fallback 保持独立原生 TCP 入口。
- [ ] **强制透明载体：两端外部 udp2raw 使用 --cipher-mode none，不使用 AES/XOR 二次加密，不做二次压缩、FEC、复制或业务 ARQ；输入 RSS 已处理的 UDP payload，输出必须逐字节相同。** udp2raw 必要的 raw 封装、会话头、控制/保活与校验不属于业务变换，不声称线上 IP 包字节完全相同或零开销。RSS Transport Core 原有认证、AES-128-GCM、压缩、KCP、FEC 及保护端口策略不变，外部 raw carrier 不是安全边界，不能因此关闭内层认证/加密。对于原有显式明文 bypass，必须保持明确策略、不冒充已加密；管理模式不得把未授权明文流量送入公开入口。
- [ ] 外部 --auth-mode 与 cipher 独立；用户仅明确不加密，因此初版保留固定版本的上游默认载体认证（或安全审查后选择兼容认证参数），不擅自改为 none。上游明确不推荐关闭 cipher/auth，内层认证无法保护外部握手/状态分配，必须保留外层限额/来源校验/必要控制保护，做 CPU/流量及异常输入对照；若要进一步关闭外部认证，须单独确认并通过安全测试。参考 [udp2raw 官方 README](https://github.com/wangyu-/udp2raw/blob/unified/README.md)、[命令选项源码](https://github.com/wangyu-/udp2raw/blob/unified/misc.cpp)。固定已验证可执行版本、平台/架构与完整性校验，默认不自动下载/升级，不通过 RPC 指定任意可执行路径或命令参数。
- [ ] Server 固定入口仅监听必要内部地址（优先 loopback），由外部进程转发；Client 监听回环 UDP 端口，不开放公共代理。管理端口分配由 OS/原子本地 allocator 和实际 bind/readiness 确认，避免先探测空闲再无保护抢占；发生冲突重试有界，禁止抢占他人端口。raw TCP 端口还需检查 TCP listener/防火墙规则冲突，端口范围与 hop、RPC、SS、生产服务隔离。
- [ ] 启动和探测经统一 carrier manager，RPC 申请/续租、固定入口注册、Transport Core 双向认证探测成功才 READY。健康时所有数据、ACK、FEC 和探测均走已选 carrier，不暗中直连裸 UDP；进程异常重建仍使用同一逻辑会话/epoch 管理，不直接重开目标。持续不可用按原 20s/10–30s 门槛进入 TCP fallback，恢复后两次独立认证探测再切回，业务不双发。

### C3. RPC 自动申请与资源生命周期

- [ ] 管理模式建议 Client 只需 upstream transport.udp2raw=true 或 udpHop=true；Server 配置管理员许可、预装 executable、允许 raw mode、专用端口池及实例/租约配额。默认关闭自动创建能力，管理员显式启用；沿用合法显式映射兼容。具体字段由现有 RssClientConf/RssTransportPolicy/SocksConfig 继承及热更新规则审查后确定。
- [ ] 认证 FAST RPC capability 与 acquire/renew/release/status（候选名）绑定用户/peer/实例 generation、请求 ID、允许的 carrier 参数及租约；幂等 single-flight、并发原子引用计数、权限/配额/限频，客户端不能指定任意命令、脚本、外部目标、系统规则或公网端口。返回结构化 endpoint/lease/generation/必要载体参数，秘密仅认证加密 RPC 传输，不输出日志或明文文件/命令行；若外部程序必须使用配置文件，使用最小权限临时文件并清理，核对进程可见性。
- [ ] 生命周期 DISABLED→STARTING→READY↔RECOVERING→DRAINING→CLOSED；首个引用触发启动，共享资源单一所有者；其他申请等待同一有界启动结果；配置未变复用，变化按 generation drain/rebuild；失败原子回滚进程、规则、端口与租约，不能留下半成功状态。启动/停止和进程等待由已有业务池/异步 IO 执行，禁止阻塞 EventLoop；统一 Tasks 定时维护，不每实例起监控线程。
- [ ] 候选租约 180s、续租 30s、最后引用释放后延迟 60s、异常重启退避 1–30s；有效已认证数据面活动可在权限未撤销且绑定正确租约的情况下续期，不能仅因 RPC 短断关闭正常业务，普通 raw 收包不算授权续租。共享 Server 实例仅最后有效引用释放/过期才停止；显式 server shutdown 强制收尾。Client 删除上游/热更新/退出释放本地引用并尽力通知远端；断线或强杀由远端租约回收。
- [ ] 进程生命周期三层：正常 close/Disposable/ShellCommand shutdown hook；Linux systemd/cgroup 或父进程绑定 supervisor（stdin EOF、parent death 等经实测确认）保证 JVM 异常退出也收尾，Windows 使用经过验证的 Job Object/服务进程组等平台机制；远端 lease 回收。不能仅依赖 ShutdownHook、PID 名称或 udp2raw -a 自动规则清理；kill -9/OOM 后规则/子进程必须由独立可靠 owner/supervisor 清理，或者明确不支持 managed mode 而拒绝启动。Linux 进程组、容器及 Windows 具体能力按部署环境验证，不为实现新增 JNI 依赖。
- [ ] 规则按 owner/instance generation 标记，专用 chain/table，原子安装/删除；不 flush 全局防火墙、不杀同名不属于 RSS 的进程；启动恢复只清理证实本 owner 遗留资源，防 PID 重用和并发实例。二进制权限、CAP_NET_RAW/CAP_NET_ADMIN、systemd/防火墙预配置由管理员部署；Java 不无条件 root，不远程提权；不支持平台显式失败或走用户批准的既有映射，不默默绕过配置。

### C4. 端口跳跃：Server 全局专用池与冲突保护

- [ ] Server 一套共享端口范围（用户确认新默认 **20000–20511，共 512 个端口**，含首尾；旧默认 20000–20127 共 128 个，仅作历史基线及显式兼容配置），所有 hop Client 共用，不每个 Client 分配一段；范围保持可配置。选择 20000 起始主要为减少与常见 Linux 临时端口范围的重叠，不代表端口号具有更好的网络可达性。根据现有配对映射和认证跳跃状态共享有限 UDP Socket；实际监听 socket 数量应独立于端口池容量有界控制，不为 512 个端口逐一创建 socket，不擅自改成全范围指向单 socket。复用 rss-udp-hops.sh/AdaptiveUdpPort，Linux 优先 nftables 内核转发、原子规则、限制目标本机地址/协议/接口范围，正确处理回包源端口与 conntrack。平台无内核转发支持时，仅在现有明确许可方式下使用有限真实绑定方案，不新增默认用户态转发层。
- [ ] 将默认范围作为单一有效配置来源，同步 RssServer/SocksConfig、载体协商、端口预留、部署脚本、防火墙放行、运行时 nftables 映射及文档；不得保留脚本中独立硬编码的旧范围。现有显式自定义范围不被覆盖；旧 peer 使用合法协商范围。升级时先验证新增端口无冲突，不抢占已有服务；热更新按 generation 安全切换。
- [ ] **端口预留与转发生命周期分离。** 管理员部署阶段复用 deploy/rss-hops.sh，将完整专用范围合并入 net.ipv4.ip_local_reserved_ports（包括既有保留项，必要时持久化）；启动/运行检查实际 network namespace 和 sysctl 值，不覆盖其他预留，不临时改全局 ephemeral range。Linux 自动分配端口（bind(0)/connect）避开预留，但显式 bind(port) 不受限制，预留不等于独占，依据 [Linux kernel 文档](https://docs.kernel.org/networking/ip-sysctl.html)。RSS 普通 relay/DNS/出站 UDP、固定入口、raw 入口不得显式选用 hop 专用范围；独立预留或排除自身分配器端口。部署期防火墙许可与运行期转发分开，长期端口预留可保留，RSS 退出必须删除本实例运行时转发/临时放行。
- [ ] 激活前核查完整范围真实 TCP/UDP 绑定（按协议/地址/namespace）、现有 nft/iptables 规则、已保留端口的归属及其他服务；发现冲突拒绝安装，不强占、不把现有流量重定向。多 JVM/管理器用独占 owner lock 与原子登记；保护显式绑定需专用端口运维约束或真正绑定/隔离，单靠 sysctl/启动扫描无法防后来第三方显式 bind。运行期检测异常占用并告警、停止有冲突的受管转发或按管理员策略重新配置，不能静默吞其他服务流量；对要求严格排他的环境必须采用独占绑定/独立 network namespace 或明确拒绝启用共享重定向。处理检查与安装竞态，不能把 /proc 扫描当成独占证明。
- [ ] 第一个合法 hop lease 启动/复用共享端口池与 nftables，后续引用共享；最后引用释放/过期后延迟停用，Server 正常退出立即停用，异常退出由 C3 owner/supervisor 清理。现有 shell stdin EOF/trap 机制需验证父进程被强杀、管道继承、shell 强杀等失败路径；删除自有规则并处理自有旧 conntrack 映射的生命周期，不全局清 conntrack。规则停止不代表云安全组/部署永久放行自动取消，明确责任边界。
- [ ] 同一 Server 可同时运行 direct、hop、一个 udp2raw 实例，入口与端口互不冲突；单 Session/上游只选一种。原有 60s/30s hop 周期差异保留 T9 后续调优，不在本轮凭空换算法。

### C5. 必须测试与性能测量

- [ ] 两个以上 Client 共享唯一 udp2raw Server，同 Client 多个上游 key 复用/不兼容拒绝，多个不同远端各一个 Client；并发 acquire/release、RPC 授权/配额、lease 丢失、热更新、失败启动、进程重启、正常退出/kill -9/OOM 模拟、远端崩溃、owner 重启、端口抢占、无权限和不支持平台；检查残留进程/端口/规则/临时文件及不误杀外部进程。
- [ ] 验证双方实际 --cipher-mode none，内层 wire 按原安全策略、外部前后 UDP payload 比较 SHA-256/长度/边界；无重复压缩/FEC/复制/AEAD，raw 头部/控制实际字节计入 MTU 和线流量。认证失败、攻击性外部握手/洪泛、错误 raw 参数、inner replay、非法 RPC 命令或端口请求不影响正常业务；不记录秘密。
- [ ] hop 默认 512 端口全范围多 Client、128/256/512 端口配置对照（实际 socket/FD、CPU、内存、conntrack、映射数、可达性及冲突），验证 socket 数量不随范围线性增长；自定义范围及旧配置兼容、普通 UDP bind(0) 大量分配、显式 bind 冲突/后启动冲突、预留合并与持久化、多实例 owner、IPv4/IPv6、NAT 回包源端口、conntrack、关闭后规则失效、非 RSS 服务不受影响；外部 raw/hop 并存、互斥非法组合、同会话切换与普通 UDP 无 ARQ。
- [ ] C/D 正式 weak/Hysteria2 仍均 hop 关、udp2raw 开，使用同版本外部程序、cipher none、相同外部 auth/raw mode、有效 MTU、资源与测量边界；weak 由 RSS 自动管理，Hysteria2 可用等效独立管理，启动成本与稳态分开。Z0 可先用既有合法固定映射冻结历史基线，Z6 必须验收自动管理路径。统计子进程 CPU/RSS、进程/socket 数量、载体启动/恢复/清理耗时、有效线字节，不能把关闭外部加密的收益误归 KCP。

## T. Transport Core 收口与 weak 性能（保留原计划详细工作项）

### T1. 目标、范围与优先级

| 优先级 | 内容 |
| --- | --- |
| P0 | 握手/绑定安全、初始握手半成功恢复、传输配置与 codec 单一所有者、补齐普通 UDP 压缩/分片、发送队列内存硬限 |
| P1 | weak 单流/上传/多并发性能、动态 deadline、共享出口预算、流量/CPU 优化、固定载体公网对照、多 Stream 同一活会话切换及本轮资源/稳定性验收（1h 稳定性验收） |
| P2 | daily 专项性能、game-fec/game-replication 专项性能、端口跳跃专项调优 |

P0/P1 是本轮交付范围。daily/game 后置的是性能专项，不是安全、正确性或共享组件回归；plain 必须原样透明。禁止为了提升 weak 而破坏其他 profile、RPC、公共 TCP/UDP 或现有端口安全契约。

weak 优化优先级：可靠交付与资源安全为硬约束；先达到稳定延迟和持续吞吐门槛，再按实际双向 IP bytes/goodput、CPU seconds/GiB 降低成本。不能单纯用高冗余或无约束发送换跑分。game 仍以延迟第一，daily 仍以省流量优先，本轮不改其专有算法参数。

#### T1.1 五档契约不变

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

### T2. 已有公网基线与待证实结论

依据 [test-benchmarks.md §10](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/docs/test-benchmarks.md#L343)，1 vCPU / 960 MiB VPS，RTT 181.3ms，原始 UDP 200×256B/100 PPS 回显缺失率 10.5%（回显往返缺失，不直接等同单向独立丢包概率）；公网测窗有波动。

| 指标 | 新 weak | Hysteria2 | 当前差距 |
| --- | ---: | ---: | --- |
| 单流 10 MiB 下载 | 1301.9–1445.0 KiB/s | 902.4 KiB/s | 本次 weak 更快 |
| 4×4 MiB 并发下载 | 759.4 KiB/s | 1948.5 KiB/s | weak 39% |
| 单流 4 MiB 上传 | 614.3 KiB/s | 3607.3 KiB/s | weak 17% |
| weak-hop 单流 10 MiB | 740.7 KiB/s | — | 与 weak 非严格配对，不能归因于跳跃 |
| 普通 UDP weak | 199/200，P99 192.6ms | 未记录同类对照 | 短样本，不代表长稳 |

旧 weak 10 MiB 截断测得 29.4 KiB/s；已有显著单流提升，但未证明所有方向、并发和成本全面优于 Hysteria2。既有公网文档未明确 Hysteria2 实际是否启用端口跳跃、完整拥塞控制配置和精确双向线字节，不能推断差距由 hop 导致。旧恢复实测是解除黑洞后新建连接，不是同一存活 TCP fallback 会话恢复。960 MiB 短测也不等于 768 MiB 1h 稳定性验收通过。

### T3. 正式测试：weak / Hysteria2 公平对照（P1，基线先做）

#### T3.1 载体组合

| 组别 | 实现 | 端口跳跃 | udp2raw | 用途 |
| --- | --- | --- | --- | --- |
| A | weak | 关 | 关 | 裸 UDP 协议成本对照 |
| B | Hysteria2 | 关 | 关 | 裸 UDP 协议成本对照 |
| C | weak | 关 | 开 | **正式部署验收主组** |
| D | Hysteria2 | 关 | 开 | **正式部署验收主组** |

- C/D 是用户指定的正式主对照，不以 A/B 替代。A/B 为可选诊断基线，用于分离外部载体开销；所有组均关闭跳跃。旧 weak-hop 成绩只作历史参考。
- Hysteria2 固定单端口，核对客户端实际生效配置及抓包；不能仅凭服务端开放端口范围判断是否启用跳跃。weak 显式 udpHop=false，C 按 C 章自动管理外部 udp2raw（Z0 可用原显式固定映射冻结基线）；双方外部 udp2raw 使用 cipher none、同版本/认证/raw mode、同等有效 MTU 和网络环境，分别记录原生 UDP 及外部封装成本。
- 记录 Hysteria2 版本、BBR/Brutal 模式、Brutal bandwidth 参数、QUIC datagram/stream 设置；不得把不同模式的成绩合并成一个最优数字。真实可用带宽先校准；测试负载、限速、CPU/内存资源、上游应用、目标服务器与测量区间一致。两协议不同时抢占链路。
- 检查双方实际走预定载体，无端口跳跃、无隐式原生 UDP 旁路或 TCP fallback 混入性能样本。若触发 fallback，记录原因并作为单独故障样本，不混入 healthy UDP 性能统计。
- 只在授权的隔离环境执行；保护生产配置、进程及流量，测试完成清理临时规则、文件和进程。不得在计划/日志输出认证密钥。

#### T3.2 测试矩阵

| 类别 | 测试内容 |
| --- | --- |
| 单流 | 10 MiB 基线、100 MiB 持续下载/上传、60–300s 稳态；冷/热连接 |
| 并发 | 1/4/8/16 路，必要时 32 路；上下行分别测试，记录聚合和单流吞吐/公平性 |
| 混合 | bulk 下载/上传同时运行短 TCP echo、普通 UDP echo；P50/P95/P99/Max、TTFB、抖动、完成率 |
| 原生 UDP | 64/256/512B、近 MTU、超 MTU、8/32/60 KiB 合法数据报；可压缩/不可压缩负载，1/20/100/1000 PPS，期限内送达率、重复与过期 |
| 模拟链路 | RTT 50/150/250/400ms，独立双向 0/1/5/10/20/30% 丢包，非对称丢包、burst、乱序、限带/真实拥塞 |
| 真实公网 | 至少 3–5 轮交错/随机化测试，记录每轮 RTT/丢包基线和测窗时间；公网本身不可固定随机种子，netem 使用固定种子 |
| 故障 | 同一存活会话 UDP→TCP→UDP、单向黑洞、初始 ACK 丢失、载体短断、udp2raw 外部进程重启 |
| 资源 | 1 vCPU / 768 MiB；有限时长稳态/并发/连接反复创建释放（与 60–300s 性能测窗配合）；RSS 与外部进程合计 CPU/内存、FD、direct memory、GC、预算拒绝；1h 稳定性验收列入 Z7，替代原 24h soak |

#### T3.3 记录与验收

- 所有可靠流校验 SHA-256，失败/超时单列，不只报告成功者。goodput 仅有效业务字节，明确 KiB/s、MiB/s；双向 IP 层字节按同一边界计数（含 ACK、重传、FEC、头部及 udp2raw 外层封装，避免双重计算），CPU 秒计入两端各自协议进程和各自 udp2raw；单列客户端/服务端及合计。记录冷启动额外代价与稳态成本。
- 主目标沿用原计划：weak 在可比的高丢包条件下达到 Hysteria2 有效吞吐 80% 以上作为首轮目标，分别列单流上传/下载和并发，不能只用下载达标掩盖上传短板；若未达标明确瓶颈，不擅自下调目标。达到吞吐与延迟约束后再比较线路流量及 CPU。
- 建议同等负载、完成率下 P99 不高于冻结 weak 基线的 110%（沿用前案候选值；各档绝对延迟/时限在基线后确定），不能通过丢慢包降低统计延迟。无新增 TCP 健康路径业务、数据重复、安全降级、无界积压。
- 先冻结 d6f26c5 基线与测试脚本，再每阶段 A/B；固定实际载体与 MTU，单独比较每项改动的收益。报告中位数、最差轮及失败原因，不挑选最好的一次。
- 补充指标：每方向 KCP sndWnd/rmtWnd/cwnd、inflight、delivery rate、SRTT/minRTT/RTO、重传/FEC 恢复、队列深度/dwell、token deficit、socket writability/drop、每会话 goodput、CPU profile、idle tick 次数、实际线路发送字节及预算峰值。不要以 sessionId 作为常驻高基数指标标签。

### T4. P0：握手、绑定与路径正确性

#### T4.1 TCP_BIND 防重放与原子替换（T01）

证据：[RssUdpFirstHub.java L552–571](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/socks/RssUdpFirstHub.java#L552-L571)、[RssUdpFirstSession.java L713–740](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L713-L740)。现有 attach 在拒绝过旧 epoch 后立即换掉 fallback socket；未见同 epoch 一次性绑定确认。属于静态审查风险，需测试复现。

- [ ] 新绑定与已认证逻辑 session、用户、session 密钥、方向、目标 epoch、独立挑战/nonce 绑定；使用一次性 challenge 和有界防重放状态，旧/重复/不匹配绑定不能替换现有 TCP。不要仅凭长期共享 PSK 或原始 clientNonce 判断新的物理连接已认证。
- [ ] 新连接先处于候选状态，通过双向认证和切换状态校验再在 session EventLoop 原子发布；失败/超时只关闭候选，保留当前可用连接。并发 bind、关闭旧 channel 的异步回调不得误关新 channel。
- [ ] 明确合法重试与同一物理连接的幂等行为，验证跨连接、跨用户、同/旧 epoch 重放、并发合法绑定及错误 challenge。禁止因无效绑定影响现有业务。

#### T4.2 初始 UDP HELLO 半成功时的 TCP 恢复（T02）

证据：[RssUdpFirstHub.java L574–612](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/socks/RssUdpFirstHub.java#L574-L612) 初始 TCP HELLO 在已有同 sessionId 时拒绝；[RssUdpFirstSession.java L977–1039](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L977-L1039) 首连无 ACK 到门槛后复用 HELLO 走 TCP。

- [ ] 区分 server 已收 HELLO、client 未确认与双方已建立业务状态；允许同一认证的未完成会话安全恢复到 TCP，不重新创建重复逻辑 session，不绕过 anti-replay，不把已活动 UDP 会话被任意新 HELLO 强制切到 TCP。
- [ ] 将 HELLO_ACK、迟到 UDP ACK 与 TCP dial/ACK 的竞态收口；获胜路径确定后取消候选并释放资源；恢复机制保留原有安全/配置协商，必要时明确版本升级。
- [ ] 测试 C→S 通、S→C HELLO_ACK 全丢、两边都黑洞、ACK 延迟至 TCP dial 后、重复 HELLO、已活动会话被重放；默认等待 20s 后才尝试 TCP（确定性本地不可用按原契约例外），合法场景成功恢复且无双业务路径。

#### T4.3 UDP 握手协商与安全约束（T03）

证据：[RssUdpFirstSession.java L378–460、L1041–1105](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L1041-L1105)、[RssUdpFirstHub.java L260–310](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/socks/RssUdpFirstHub.java#L260-L310)。HELLO/ACK 已有 HMAC，不能把缺少字段约束等同于已证实认证绕过。

- [ ] 服务端按实际允许的 profile、载体、AEAD、保护端口、压缩策略、MTU 与 wire 版本校验，而非直接信任客户端 securityFlags。客户端 ACK 校验所请求的 profile、carrier、必需安全 flags、datagram/stream 类型、压缩范围、MTU 上限、session/epoch；未知保留位拒绝或显式版本处理。
- [ ] 校验应在分配高成本会话、KCP/RS 缓存和业务激活前完成；错误配置、缺密钥、错误认证、强制保护场景降级 fail closed。维持 FAST AES-128-GCM + HMAC-SHA256；已有合法端口保护/绕过不被统一配置意外改变。
- [ ] 测试合法签名但不允许的协商字段、客户端/服务端配置不一致、错密钥、重放、明示降级、MTU 边界、TCP/UDP 两种首连、固定映射及非 RSS 公共传输。不要只测篡改后 HMAC 不通过。
- [ ] 同一存活会话双向切换的真实集成/公网故障验收保留为 P0 正确性门槛，不以新连接恢复代替。验证连续 COMMIT/ACK 丢失、重放、单向黑洞、FIN/RESET、队列清理、原生 UDP 过期与不重传。

### T5. P0：Transport Core 成为唯一通用传输实现（T04）

#### T5.1 现状证据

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

#### T5.2 目标分层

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

这是职责图，不是强制每种路径串联所有层。流压缩与数据报压缩的生命周期不同；协议级数据加密与外部 SS/TLS 是不同信任边界；外部 udp2raw 仅透明载体，不重复加密；Egress ZLIB_STORED 是格式包装而非业务压缩。不能因为算法名相同就删除必要层。

- [ ] Sockets 仅保留 socket 创建/连接/绑定、Bootstrap、DNS、EventLoop、通用 Channel 操作、Socket options 与基础 IO 诊断；TLS 证书构造等通用基础工具可保留，但是否安装/何时安装由 Core 传输配置决定。
- [ ] addTcpClientHandler/addTcpServerHandler 暂作薄委托入口（不再自行做 profile/压缩/加密/egress 决策）；清点调用方迁移后，删除无引用入口。旧公共 API 如需暂保，仅做配置适配，不保留第二套运行时协议逻辑。不要为整理目录大范围机械搬迁。
- [ ] 引入单一传输 pipeline/codec 组装器（建议名 TransportPipeline），明确 physical carrier 安装和 logical session 安装的不同阶段，避免在物理 fallback TCP 上重复安装逻辑业务 zlib 或私有 AEAD。握手前/后、重连、切换、AUTO 识别分别验证。
- [ ] TransportClient/TransportServer 不再反向调用包含协议增强的 Sockets 逻辑；RSS TransportCoreCarrier/Lightweight、RssUdpFirstSession、AdaptiveTcpStream、普通 UDP adapter 使用同一 Core factory/codec 生命周期。
- [ ] 通用 Session/逻辑 Channel、认证握手、路径健康、FEC、pacing 从 RSS 特定实现逐步抽取或委托到 Core；RSS 保留 Native OPEN/SOCKS CONNECT/UDP association 业务适配、目标路由、DNS 业务策略、用户策略与限速。公共 Core 的 adaptive UDP 入口尚使用旧 AdaptiveTcpHandler/TCP anchor 的地方必须盘点；本轮优先统一组件与配置，不强迫所有公共 RPC/非 RSS 协议迁移成 UDP-first。明确纯 TCP RPC 继续纯 TCP。
- [ ] 无增强透明路径不新增私有 handshake/header、FEC、压缩或加密；普通 TCP/UDP/标准 SOCKS5 不强制经过私有协议。保留 plain 及显式合法 legacy wire 兼容，必要迁移单独记录，不静默改变。

#### T5.3 TransportConfig 为唯一有效配置（不是删除业务配置）

- [ ] 将 SocketConfig 的 transportFlags/cipherKey/tcpCompressionLevel/egressConfig、SocksConfig 的 adaptiveProfile/security/UDP feature/端口策略与 TransportConfig 做完整字段、默认值、继承、热更新、缓存键清单。RSS 用户与端口策略生成 Core 有效配置，不再直接决定安装哪个 Handler。
- [ ] 先规范化为单一不可变或防御性复制的有效配置快照：profile、carrier、stream/datagram codec、compression level/threshold、inflate limit、MTU、security policy、auth secret reference、egress 与 handshake 策略；明确默认值与优先级、角色及信任边界。
- [ ] legacy SocketConfig/TransportFlags 仅在边界转换一次，配置冲突显式拒绝。例：COMPRESS_BOTH 与 enableCompression 同时开启，不允许装两套 zlib；CIPHER_BOTH 与 Core AEAD 同层双开必须拒绝或在明确迁移规则下归一。真正的多层外部协议安全有独立配置与边界，不混为重复。
- [ ] 不修改其余枚举数值；GFW 退役 bit 0x4000 继续拒绝，不恢复。保留用户所需端口保护、绕过、SS 用户限速、FAST RPC fail closed、密钥脱敏、缓存隔离；禁止把 authSecret 序列化到日志/JSON。热更新只影响新会话或显式认证迁移，不让存活 session codec 突然改变。
- [ ] 迁移后删除确认无调用的旧传输字段、转换分支、重复安装器；对仍有外部使用的公开入口写明适配/退役策略。不新增隐式兼容路径。兼容性范围以现有文档及测试为准，无法兼容的私有 wire 需显式版本协商、双端升级。

#### T5.4 统一 codec 实现而非一刀切（compression / security / egress）

- [ ] 压缩：统一 zlib stream encoder/decoder 工厂、最大解压预算、异常和关闭处理、安装命名与幂等检查，替换 Sockets、TransportClient/Server、TransportCoreCarrier、RssUdpFirstSession 各自创建逻辑；保留 lazy encoder 避免未连接关闭时无效 trailer 的语义。TCP 普通不压缩的策略不因默认值迁移而改变；保护端口仅在显式允许时压缩，避免压缩与秘密混合产生风险。
- [ ] UDP：复用已有 RssDatagramCompression 实现及压缩收益/跳过策略（源码名 LZ4，实际 wire 算法需核对），不在本轮未经核实擅自更换算法。先恢复新路径功能，再按 weak 实测优化；流 zlib 不能直接装到 UDP datagram 上。
- [ ] 加密认证：盘点 CipherEncoder/Decoder、TransportAeadCodec、UdpFirstProtocol.PacketAuth、RssDatagramCipher/Mac、AdaptiveUdpPort。统一密钥派生、方向/epoch/nonce、replay 策略和公共密码学实现；流 AEAD 与包 AEAD 保留各自正确 framing。不能将同一逻辑层重复加密/认证当成安全提升，也不能删除可靠流跨路径、FEC 分片及控制面需要的独立认证。对 legacy adaptive 路径逐个验证真实编码次数后再合并或退役。
- [ ] Egress：保留 EgressConfig 唯一出口配置，NONE、ZLIB_STORED、HTTP、服务端 AUTO；仅 TCP stream 适用现有包装器，确认仅安装一次。不要为健康 UDP 机械增加 HTTP/zlib stream 包装；udp2raw 是自动管理的独立透明载体，cipher none，不算业务压缩或 Core Egress。GFW 不恢复。
- [ ] 建议目录 compression/security/datagram/egress/stream/fec/path；类名仅参考。优先小步重构与最少修改现有实现，不重复 copy 已有 codec，不新增运行时依赖。

#### T5.5 防重复处理验收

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

### T6. P0：补齐 UDP-first 普通 UDP 压缩、分片与 MTU（T05）

证据：[SocksUdpUpstream.java L1770–1786](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/socks/upstream/SocksUdpUpstream.java#L1770-L1786) -> RssUdpFirstSession.sendNativeDatagram -> [TransportPathManager.java L805–853](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/transport/core/path/TransportPathManager.java#L805-L853)，直接 datagramFec.encode；[RssUdpFirstSession.java L1403–1411](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L1403-L1411) 超 negotiatedMtu 拒绝。旧 [RssDatagramHandler.java L362–424](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/udp/RssDatagramHandler.java#L362-L424) 有压缩与分片。新路径未见完整接入，存在大包丢失/压缩回归风险；未实测复现，不宣称全部包已丢。

- [ ] 用可压缩和不可压缩的大数据报先复现，确认原有压缩收益、最大支持业务长度、SOCKS5 header 与端口策略。不能以 256B Echo 通过代替大包测试。
- [ ] 通用 DatagramCodec/Fragmenter/Reassembler 迁入 Core 或成为其唯一实现；复用已有 RssDatagramCompression、RssDatagramFragmenter 的可用算法与安全约束，而不是让新路径再通过整套旧 RSS handler。
- [ ] 推荐逻辑：完整业务数据报按策略压缩 -> 按协商最终 MTU 分片 -> 每个可恢复单元进入 FEC -> 每个外层 shard 认证/保护 -> pacing/carrier；接收逆序，认证后才能分配重组状态，恢复的分片必须符合认证/长度/会话契约。具体 wire 格式、安全边界、恢复 shard 校验以协议设计和测试为准。
- [ ] MTU 预算扣除 IP/UDP、外部 SOCKS/udp2raw、PacketAuth、FEC、分片 header 等实际开销，禁止依赖 IP 分片；限制原始报文长度、压缩膨胀、分片数、重组字节数/组数/TTL；乱序、重复、缺片、旧 epoch、恶意长度均安全处理。统一内存预算，分配前原子预留，失败丢弃不可靠报文并记录。
- [ ] 保留源目标地址与完整数据报边界；不经 KCP、不自动重发普通 UDP。TCP fallback 使用有界 length frame/TTL，明确压缩与重组处于逻辑还是物理层，切换时不重复编码、不跨 epoch 拼组、不重放过期包。
- [ ] 端口保护与 bypass 保留：需要加密的 UDP 端口拒绝未经授权数据；不因统一 AEAD/压缩而默默改写原有配置语义。plain 不新增功能。
- [ ] 测试近 MTU/超 MTU/最大合法报文、空/异常/不可压缩/高压缩比、双向 0–30% 丢包、burst/乱序、不同载体 MTU、fallback 前后、内存耗尽；验证无重复数据报、无 IP fragmentation、可解释的过期/超限丢弃、压缩实际收益。

### T7. P0：发送 Pacing 内存硬限（T06）

证据：[UdpPacingScheduler.java L142–167](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/transport/core/path/UdpPacingScheduler.java#L142-L167) MAX_BULK_HARD_PACKETS=1024 只对可选 parity/TTL 报文丢弃，可靠数据仍 addLast；未见 scheduler 直接使用 RecoveryMemoryBudget。KCP 核心原子预算已改善，不等于总发送队列硬限已达成。

- [ ] 全局恢复/传输预算（现 32MiB 候选）、peer、session 与单队列字节/包硬限，覆盖 KCP/ARQ/replay、FEC、sealed ByteBuf、pending cross-loop task、pacing queue、Netty 待发送缓冲；按实际持有容量和所有权预留/转移/释放，避免同一 buffer 重复计费。控制面保留有界额度，避免预算耗尽导致 ACK 死锁。
- [ ] enqueue 前 tryReserve，拒绝后立即背压或向 ARQ 返回明确未发送；KCP 不得持续产生无法入队的新数据/重传；未发送不应推进真实发送时间、误触发 RTO 或丢掉可靠数据。控制报文饱和也必须有可解释的限速、合并或可靠状态机重试，不能默默丢切换控制后假称成功。
- [ ] UDP send 成功/失败与 Netty writability/实际 socket 队列协调；预算释放唤醒受阻 session。所有正常、异常、切换、TTL 过期、close 路径都释放；不以 TCP fallback 逃避内存压力。
- [ ] 回归：低带宽、慢消费者、长时间不可写、并发预算争用、重复重传、FEC burst、跨 EventLoop 排队、控制流量；内存硬限不突破、无无限积压、可靠数据最终完整或明确失败，PARANOID LEAK=0。

### T8. P1：weak 性能专项

#### T8.1 动态 deadline 调度（T07）

证据：[RssUdpFirstSession.java L97、L1221–1243](https://github.com/RockyLOMO/rxlib/blob/d6f26c5/rxlib/src/main/java/org/rx/net/rss/tcp/RssUdpFirstSession.java#L1221-L1243) 每 session 10ms scheduleAtFixedRate；TransportPathManager 已有 nextDelayMillis。1000 idle session 理论每秒 100000 tick 调用，不等同实际 CPU 或 OS 唤醒数。固定 tick 对 1ms FEC deadline 也有潜在影响，game 专有参数不在本轮调优。

- [ ] 使用 nextDelayMillis 合并 KCP update/check、FEC deadline、pacing、健康探测、切换重试、close/flush barrier、重建等时间点。按最早 deadline 进行一次性调度；新增数据/ACK/预算释放/状态变化可提前唤醒，避免 missed wakeup。
- [ ] 空闲无任务不高频扫描；每个 EventLoop 可用共享 deadline scheduler，先评估现有 timer 能力，避免引入额外线程或复杂全局锁。限制零延时 busy-spin，单次处理有界，取消陈旧任务，使用单调时钟。
- [ ] 验证 weak 吞吐/P99 无回归，空闲 10/100/500/1000 session 的实际 tick/CPU、活跃与空闲切换、FEC 8ms、控制/close deadline；共享修复也验证 game 1ms 超时，不承诺 JVM 硬实时。

#### T8.2 多 Stream / Session 共享出口预算和公平调度（T08）

证据：TransportPathManager 每 session 独立 SendBudget / BdpPacingCongestionControl / UdpPacingScheduler；当前 4 并发吞吐明显不足。是否由竞争导致仍需观测，不能仅凭独立 controller 断言根因。

- [ ] 先采集各 session goodput、delivery rate、cwnd、snd/rmtWnd、RTT、retransmit、FEC encode/decode CPU、发送排队、socket drop、EventLoop CPU/profile、线程调度。区分 CPU/RS、实际公网、窗口/ACK、pacing budget 等瓶颈。
- [ ] 按可观测瓶颈选择轻量级共享 peer/carrier egress budget（保留 per-stream KCP/流控、per-session 安全状态；统一 peer/carrier 出口 CC），DRR/等价有界公平调度候选；总体额度不是简单累加每条流的 BDP。服务端共享 socket 与客户端多个 socket 按实际出口/peer 组织，避免跨无关路径误限速；不能把端口跳跃当成独立额外带宽。
- [ ] 控制/短交互保留有界优先级和带宽额度，bulk 公平；所有 parity、copy、retransmit、ACK、实际线路字节计费，不能只在发送后统计。无单一 stream/session 永久独占，不因共享控制器引入健康 UDP 跨流 HOL 或频繁跨线程同步。按 N6 实现多路复用，P0 基础公平/硬限不可延期；T08 优化算法与参数。
- [ ] 验收 1/4/8/16/32 并发聚合、单流公平性、冷/热及混合交互；若复杂公平算法收益不足或成本过高，保留简单有界共享调度并记录证据；N6 独立流与共享 Session、基础公平及总预算仍必做。

#### T8.3 weak 上传、单流及并发吞吐（T09）

- [ ] 下载与上传分别定位：客户端/server 发送节奏、接收 ACK 延迟、SACK/UNA、窗口限制、RTO/Karn、FEC 反馈、RS 开销、UDP socket 写水位、TTL/MTU 及实际丢包。现有上传 614.3 vs 3607.3 KiB/s 不足以认定 CPU 或拥塞控制单一根因。
- [ ] 保留现有内置 KCP 与 BDP 方向；先比较 KCP-only（实验开关，不新增公开 profile）、固定 RS 20:10、低 CPU 10:5、自适应 RS，固定载体与负载。检查动态 512→2048 的真实窗口/内存预算/对端通告是否有效，只有观测到窗口限制才调整。
- [ ] 对照 pacing 队列等待与真实发包时间，防止本地等待被错误计入 RTT/RTO。针对多流和方向性瓶颈分别改动、分别 A/B，禁止为了吞吐关闭全部拥塞保护或用 TCP repair 回退。
- [ ] 先达到 T3.3 吞吐/完成率与延迟门槛，再优化 adaptive RS 冗余、矩阵缓存、减少 ByteBuf 复制/分配、批量 flush、控制报文合并、业务压缩收益与 CPU。仅在测得收益时启用；普通 UDP 无 ARQ，保留更保守的降档策略。
- [ ] 记录总线字节/有效业务字节、FEC data/parity/padding、重传、CPU s/GiB、堆/direct/RSS、JVM GC；同等效果下优先省流量再省 CPU。避免只看某一方向的发送字节或 CPU 瞬时百分比。

### T9. P2：延期专项（保留，不遗漏）

- [ ] daily：docs/test-benchmarks.md §10.3 写 daily 关闭 FEC，但 FecEngineFactory DAILY 明确使用 XorFecEngine，内部复用 AdaptiveUdpFec。纠正文档为“自适应 XOR；实测是否激活待指标核实”，不未经证据将 19–20 KiB/s 认定为合理上限。后续专项验证 REPORT、parity、AIMD、cwnd、低丢包成本及相对旧版回归；本轮不调参。
- [ ] game：TransportPathManager.sendSealedKcpPacket 当前将可靠流数据与 parity 全置 BULK，短可靠交互的低延迟调度候选后置；以后在同载体、同 KCP 参数下对比两个 game，使用有界交互优先级且不破坏可靠语义。原生 UDP game 已有 INTERACTIVE；不自动合并两个 profile。
- [ ] 端口跳跃：RssUdpFirstSession.HOP_INTERVAL_NANOS 为 60s，核对旧文档/配置 30s 的设计差异，后续决定周期；此次主对照一律关闭 hop，只保留功能与互斥回归。不预设 hop 导致先前性能差距。
- [ ] 共享安全、资源、codec 修复仍需覆盖以上 profile 的正确性与基本性能无严重回归；P2 不阻塞 weak 专项发布，前提是公共硬门槛通过。

## D. DNS Core：统一缓存与简单后台刷新（保留 V2 全量工作项）

### D1. 当前实现与问题

- [DnsResolverSupport.java L235–287](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/net/dns/DnsResolverSupport.java#L235-L287)：通用 DNS MEMORY 使用 MemoryCache；PERSISTENT/HYBRID 均使用 H2StoreCache，第三个构造参数分别 1/2 为写入 stripeCount，不是缓存层数。
- [H2StoreCache.java L528–577](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/core/cache/H2StoreCache.java#L528-L577)：L1 MemoryCache + L2 H2；L1 默认容量由 DNS maximumSize（4096）传入。是否实际启用缓存取决于 interceptor/response cache 配置；HYBRID 是默认存储模式，不代表所有请求必然进入缓存。
- [RssDnsInterceptor.java L58–61](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/util/rss/RssDnsInterceptor.java#L58-L61)：RSS 有地址列表和 wire response 两个独立 MemoryCache，各最多 4096 条，没有自己的 L2。这两份缓存不是 L1/L2。
- [RssRuntime.java L100–101](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/util/rss/RssRuntime.java#L100-L101)、[DnsResolveCore.java L51–56](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/net/dns/DnsResolveCore.java#L51-L56)：RSS queryHandler 绕过通用 response cache。原生 DNS 有命中时 prefetch 和 serveExpired，RSS 自己的缓存未接入。RSS 地址 RPC resolveHost 返回列表无真实 TTL，默认 dnsTtlMinutes=600；wire cache 到期直接删除。

### D2. 默认配置

| 功能 | 通用 DnsServer | RSS |
| --- | --- | --- |
| prefetch | false | true |
| prefetchThresholdPercent | 10 | 10 |
| serveExpired | false | true |
| serveExpiredReplyTtlSeconds | 60 | 60 |
| serveExpiredTtlSeconds | 86400（24h） | 86400 |
| serveExpiredClientTimeoutMillis | 1800 | 1800 |
| RSS 负缓存 | — | 5s 上限 |
| SERVFAIL / timeout 结果缓存 | 不缓存 | 不缓存 |

- 保留原有开关与配置覆盖；RSS 专属默认值不要修改全局 RxConfig.INSTANCE，显式 false 必须生效。两项都关闭时不启动 DNS 背景刷新。
- 现有 10%、24h、1800ms 作为默认；过期回复 TTL 调为 60s（用户要求）。通用 DNS 负缓存沿用现有协议行为，不扩大 RSS 负缓存策略。
- 取消 V1 的 CPU/ResourceWatchman 监控、专用线程池、令牌桶、每上游限额、优先队列、时间轮/堆、冷任务公平性、复杂热度评分与全量覆盖目标。只保留正常网络超时、单 key 合并和后台最多一个在途任务的必要保护。

### D3. 缓存统一：复用现有 L1/L2，不新增第三层

- [ ] DnsResolveCore、DnsServer、RssDnsInterceptor 使用公共 DNS cache/entry/loader 实现，复用 DnsResponseCacheEntry、DnsRecordExchange、MemoryCache、H2StoreCache。RSS 保留路由、用户、ACL、目标解析及上游适配，不再维护独立的 List<InetAddress> 与 wire 两套缓存算法。
- [ ] MEMORY 使用 L1；HYBRID/PERSISTENT 使用现有 H2StoreCache（L1 内存 + L2 H2）。前台 L1 miss 按原有存储配置查 L2，命中后按现有 L1 晋升机制恢复。不要新增缓存层或全量扫描 H2。建议保持 RSS 原有 MEMORY 默认，支持复用现有 storage 选项显式启用 HYBRID/PERSISTENT，不擅自默认写盘；如确需变更默认存储，单独确认。
- [ ] 后台候选只来自 L1 内仍有近期真实访问的正记录；L2 是可选的持久化/冷记录层，不主动遍历/预热/刷新。若 H2StoreCache 缺少 L1 只读遍历入口，仅增加必要的轻量 API，不能用 entrySet() 全量查数据库。容量、过期清理沿用现有缓存实现。
- [ ] 缓存完整 RRset/响应、真实上游 TTL、rcode、freshUntil、retainUntil、必要访问元数据；优先使用已有 queryDnsRecord RPC 或补齐 TTL 返回结构。核对服务端真实 TTL、CNAME/AAAA、ACL 与 fake endpoint；不要把 dnsTtlMinutes=600 当成真实上游 TTL。旧 resolveHost 兼容路径无法提供真实 TTL 时明确保守策略，不冒充真实 TTL。
- [ ] 新鲜记录返回每条 RR 的剩余 TTL，不重置为原 TTL；过期成功记录最多保留 24h，允许 stale 回复 TTL=min(60s, 剩余保留期限)。返回 stale 或刷新失败不延长 freshUntil/retainUntil；正常新解析成功才更新。
- [ ] 保留 A/AAAA、NODATA/NXDOMAIN、SOA、qtype/qclass、flags 的真实语义。RSS 负缓存最多 5s，wire 无有效 SOA 不缓存；TTL=0 不缓存。有效否定响应替换对应旧正记录；SERVFAIL/网络失败不覆盖上次成功结果，BLOCK/ACL 失败不能用 stale 绕过。

### D4. 前台正常查询（不走后台队列）

| 状态 | 处理 |
| --- | --- |
| fresh hit | 立即返回，上游剩余 TTL；记录真实访问 |
| miss | 正常前台查上游，成功写缓存 |
| expired hit | 正常查上游；成功更新，暂时失败或达到现有等待期限时返回上次成功记录（若仍可用，TTL≤60s） |
| 同 key 已有在途请求 | 复用现有 promise/single-flight，不能因后台在途而无限等待；前台仍遵守自身 deadline |
| 无有效历史且解析失败 | 返回实际错误，不缓存 SERVFAIL |
| 明确 NXDOMAIN/NODATA | 返回真实否定响应，不回退历史地址 |

前台无需排队提升权重，也无需独立的优先级调度器。它直接使用现有 DNS/网络执行路径，成功写缓存。背景刷新不替代前台，不阻塞其他 key 的正常查询。若后台与前台恰好同 key，复用已有请求合并机制；不得在同一线程池里同步等待自身提交的子任务造成死锁。

### D5. 一个定时任务，慢慢刷新热域名

直接复用 org.rx.core.Tasks.schedulePeriod / WheelTimer 和 rxlib 已有线程池/网络执行器。建议初始周期 1000ms，每次最多选择 1 条记录，后台最多 1 个在途查询；前一条未完成则跳过本 tick。不需要累积任务队列，也不补刷错过的 tick。

热度仅基于前台真实访问。建议每条 entry 记录 lastAccessAt 和饱和访问计数，或直接复用现有 L1 热记录能力；候选规则保持简单（例如近期访问且至少重复访问一次，建议近期窗口 30min，参数可调）。后台写入不算访问，不让冷域名靠自刷新维持热度。扫描只限有界 L1，允许小批/游标轮询以减少每次工作量；在可见候选中优先最近/常用域名及已过期记录。没有候选即返回。

```text
Tasks.schedulePeriod(refreshTick, 1000)
    if backgroundInFlight: return
    entry = selectOneEligibleHotL1Entry()
    if entry == null: return
    submitToExistingPoolOrAsyncLoader(entry)
    onCompletion:
        if generation/key still valid and valid response:
            updateCache()
        else:
            keepLastSuccessfulRecord()
        clearBackgroundInFlight()
```

以上仅伪代码；实际使用 Tasks 与现有网络调度 API 的生命周期/拒绝语义，异步 DNS 不需要再套一层线程池。定时器不执行阻塞网络 IO；不能新增专用线程或同步等待任务。

- [ ] fresh 正记录在最后 10% TTL 区间可由后台主动刷新，无需新的 DNS 查询；即使没刷新到也允许自然到期。
- [ ] 已过期且仍可用的热正记录在 serveExpired=true 时由后台尝试恢复，即使没有下一次查询。暂时失败保留历史，简单设置下一次可尝试时间（建议 30s），避免每秒连续打同一失败域名。成功按新 TTL 重新安排；背景不更新 lastAccessAt。
- [ ] 热记录失去近期真实访问后停止主动刷新；冷记录不保证覆盖、不保底配额、不为了赶 TTL 增加速率。冷记录可自然过期/淘汰，若配置 L2 则依现有保留期限清理，不永久保存。
- [ ] 背景任务只在 prefetch 或 serveExpired 开启时启动；同一 RSS runtime 共享一个任务（内置 DNS 与 53 拦截不能各起一套），独立通用 DnsServer 若显式开启也复用同一机制。关闭/热更新时取消旧任务并按 generation 拒绝迟到结果；不重复注册。
- [ ] 资源边界：L1 容量按现有配置，背景一个在途任务，无待刷新大队列、无 CPU 监控、无专用调度系统。1000ms、30s、30min 均为建议起始值，并非用户指定的硬参数。

### D6. 路由与安全不变

- [ ] 沿用 DNS 路由计划的 cache key 隔离：generation、用户/策略、必要来源、DIRECT/PROXY、routeId/resolver、qname/qtype/qclass、影响结果的 flags。背景刷新前校验当前 generation 与合法路由，PROXY 不允许失败后改走 DIRECT；合法 failover 使用正确 scope 写缓存。
- [ ] 记录已淘汰、用户删除、ACL/BLOCK、上游撤销/weight=0、配置更新时停止旧任务；旧请求不得覆盖新 generation/新版本。不要持有请求 ByteBuf、旧 runtime 或 channel 作为定时任务状态。
- [ ] 复用现有单 key promise、DNS 响应验证、RPC/标准 SOCKS5 loader、超时及能力健康机制。所有失败、任务拒绝、close 路径清理 in-flight；不得缓存伪造响应、把 SERVFAIL 当 NXDOMAIN 或将过期 DNSSEC 结果宣称已验证。静态 hosts 不参与后台刷新。

### D7. 实施与验收

| 阶段 | 内容 |
| --- | --- |
| D1（历史阶段） | 公共缓存复用、真实 TTL/rcode、RSS 默认开关、前台查询及过期回退 |
| D2（历史阶段） | 一个 Tasks 周期任务、热 L1 候选、慢速刷新、简单失败冷却 |
| D3（历史阶段） | 删除重复 RSS 缓存，路由/ACL/reload/close 回归，双 JDK 测试 |

验收重点：

- 普通 DnsServer 默认无后台刷新；RSS 默认两项开启，独立开关有效。MEMORY/HYBRID/PERSISTENT 使用现有存储层，RSS 不默认增加磁盘开销。
- 前台正常解析有结果写缓存；fresh TTL 衰减；失败可返回上次成功记录，stale TTL≤60s，不延长最大保留期限；真实否定与故障区分。
- 热域名快到期及已过期能在无人继续查询时由后台刷新；冷域名不主动续订。后台一次最多一条，未完成跳过，不补刷，不扫描 L2；1000 条同时到期也不突然提交大量任务。
- 前台与后台同 key 合并、其他 key 前台不排后台队列；错误/超时/线程池拒绝不留永久 in-flight；无死锁。
- 内置 DNS/TCP/UDP 53、RSS RPC/nested SOCKS5/UDPClient/标准 SOCKS5、DIRECT/PROXY/BLOCK 与热更新隔离正确，抓包无 DNS 泄漏；JDK8/21 无泄漏。
- 在 1 vCPU / 768 MiB mixed weak 业务下记录基础 CPU/内存及刷新次数用于验收（不是运行时控制机制），确认无突发调度与资源回归。冷域名刷新率不作为门槛。

更新 docs/reference/net/dns.md、docs/rss-transport.md 及 test-benchmarks/roadmap，记录真实实现与默认值。V2 以简单、易维护为主，不新增依赖，不实现 V1 的复杂调度和 CPU 自适应。上述为 DNS V2 的验收内容；本轮统一阶段见 Z。

## Z. 统一实施顺序、依赖、验收与发布（实施状态更新：2026-12-03）

| 阶段 | 实施内容 | 必须交付/通过 | 当前状态（`master` / `rss-21`） |
| --- | --- | --- | --- |
| Z0 | 固化当前 master 与 T2/T3 历史基线；隔离测试环境；阅读 AGENTS、.memory 与已有代码；冻结 weak C/D 对照 | 源码/配置/脚本/指标及差距；旧问题复现，安全问题优先；不以历史数字替代实测 | **已完成**（基线固化；可复用实网脚本 `d:\projs\rss-env\rss\tools\bench-rss-vps247.py`） |
| Z1 | N1–N6 正式 Native multiplex wire、C1–C4 载体管理/授权/安全与生命周期设计、配置/能力/票据/安全状态规范与 golden vectors；T04 有效 TransportConfig、单一 pipeline 工厂、T01/T02/T03 绑定与协商；T06 全局预算基础 | 0-RTT/cold/活 Session OPEN/拒绝/切换同一 multiplex wire；安全/兼容测试先行；不提交临时协议 | **已完成**（`master@3258d3a8e`，JDK 8 26/26 `PARANOID LEAK=0`） |
| Z2 | 实现 Native 能力与 grant、OPEN/OPEN_RESULT、热/冷、early data 边界、原子去重与路径恢复；N6 Peer/Session/Stream、独立 KCP、共享调度/预算、流级生命周期；RSS adapter 接入；T04 收口 codec / Egress；T06 pacing/背压硬限 | 热 OPEN 无 per-flow RPC/额外握手，安全测试全过；plain wire 不变；旧 SOCKS5 合法兼容、独立流/跨流隔离、同多流会话 UDP→TCP→UDP、预算与泄漏 | **已完成**（`master@3c7208cbd`，JDK 8 17/17 `PARANOID LEAK=0`） |
| Z3 | C1–C5 外部 udp2raw 单实例自动管理、hop 全局端口池/动态规则、RPC lease、退出清理；T05 普通 UDP 压缩/分片/重组/MTU；完整 Native DatagramFlow/UDP association 与合法 early datagram；清除已无调用旧增强入口 | 大报文与 TTL/加密/分片/FEC、13 载体组合、端口策略、外部协议回归；原包透明、端口冲突/异常退出清理、兼容旧 RSS | **已完成**（`master@9f61adb31`，JDK 8 16/16 `PARANOID LEAK=0`；注：受管 `udp2raw` 真机 root 权限长稳留待 Z7） |
| Z4 | DNS Core D1/D2/D3：统一 cache/entry/loader、TTL/rcode、真实 TTL RPC/标准 SOCKS5、一个背景定时任务、删除重复 RSS 缓存 | 真实 TTL/stale/路由隔离/热刷新/关闭，前后台同 key 合并，不增加专用线程或 L2 扫描；可与 Z2/Z3 独立实现，合并验收依赖最终路由 | **已完成**（`master@8d331b670`，JDK 8 55/55 `PARANOID LEAK=0`） |
| Z5 | T07/T08/T09 动态 deadline、weak 上传/下载/并发、混合公平性、冗余和 CPU/流量；单项 A/B | 先到吞吐和稳定性约束，再降成本；保留独立 benchmark commits 与数据 | **已完成**（`master@177eb6456`，JDK 8 12/12 + 24/24 `PARANOID LEAK=0`） |
| Z6 | 全集成：Native/旧兼容、DNS Core + weak 混合负载、C/D 自动载体主对照、双 JDK、768MiB/1核有限时长资源/稳定性回归、真实多流同会话故障恢复 | 完整报告，安全/资源硬门槛、吞吐/延迟/流量/CPU、失败与剩余问题；无跳过后宣称完成 | **工程/安全/功能/实测已完成，C/D 吞吐门槛未达标（诚实归因见 [test-benchmarks.md §11](../test-benchmarks.md)）**（`a6341bae0`、`551701390`、`rss-21@9ccd20f3a`） |
| Z7 | P2 后续 daily/game 专项、hop 周期调优（T9）、单核 `weak` RS/CPU 降本达标 C/D 80% 门槛、Native/旧 SOCKS5 增强 weak 同条件回归及 1h 稳定性验收 | weak 性能与资源验收未达标不得标记通过；game 两档同条件对比；1h 稳定性验收替代原 24h，记录实际结果 | **R0–R6 专项已执行（`master@3145aecd8` / `rss-21@e2e7630d2`，见 [test-benchmarks.md §12](../test-benchmarks.md)）**：`L0/L1/N1` 同窗回归、60m 混载稳定性、受管 `udp2raw` & 512 Hop 真机 Root 全部通过；C/D 下载 `91.0%` 与 4 并发 `104.8%` 达标，**Part A 单流上传 `49.8%` 未达 80%（`vps247` `net.core.rmem_max=212992` 导致）** 及 `daily`/`game`/hop 周期专项仍保留待后续 |

### Z.1 交叉验收清单

- [x] **Native 与旧 RSS SOCKS5 增强 weak 性能回归诊断**：已完成 R0 四组（`L0/L1/N1/H1`）归因与 R1–R4.16 单因素优化（详见 [test-benchmarks.md §12.1–§12.3](../test-benchmarks.md)）；`r6_acceptance_v7` Part B 同窗实测 `N1-C` 下载 `3138.1 KiB/s`（`507.9%` L0 / `306.6%` L1）、上传 `2037.6 KiB/s`（`498.6%` L0 / `284.6%` L1）、4×3M `3632.9 KiB/s`（`404.6%` L0 / `206.8%` L1），冷/热 `ping` 较 L0/L1 降 `30.1%–34.6%`，`tcp_fallback_bytes=0 B`。
- [x] **1h 稳定性验收（用户确认替代 24h）**：已于 `master@3145aecd8` / `rss-21@e2e7630d2` 完成连续 60 分钟（`3610s` + `60s` grace）真机混载压测（`soak_60m.json`，详见 [test-benchmarks.md §12.4](../test-benchmarks.md)）：`242/242` 轮 0 失败（`2.364 GiB` SHA-256、UDP 256B `99.97%`、UDP 8KiB `99.92%`、DNS P50 `0.88 ms`、40 次受管 `udp2raw` 续租、`T+1806s` 受控 25s 黑洞 `tcp 0->1->0` 恢复），VPS `VmRSS` 稳态 `294–300 MiB`（零爬升，注宿主内存 `960 MiB`）、FDs `51 -> 42`、CLI `FGC=0`、`0` OOM/LEAK/`epoll_ctl` 错。不将 1h 表述为 24h 长稳通过，DNS 24h stale 不变。

- [x] 统一代码审查：公共 ThreadPool/ObjectPool/Tasks/cache 优先；Transport Core 唯一有效配置、codec 和协议安全所有者（`TransportPipeline`）；DNS Core 唯一 DNS cache/刷新；RSS Native/标准 SOCKS5 仅业务适配。无新运行时 JAR/JNI、无 kcptun、GFW 不恢复（`3258d3a8e`..`3145aecd8`）。
- [x] Native 冷连接、warm grant、0-RTT OPEN/early data 安全边界、票据撤销、RPC 中断/重连、明确协议降级、无凭据冷路径、普通/增强 profile、直接/嵌套/udpclient 的单元/集成与公网实测验证；禁止双业务路径、目标副作用重复及未授权降级（`Z1`–`Z2` + `R1`–`R5` 双 JDK `PARANOID LEAK=0` + §12 全健康大流 `tcp_fallback_bytes=0 B`）。
- [ ] T1–T9 原计划全部 P0/P1 验收与 **C/D 80% 吞吐候选门槛（部分未达标）**：R6 3 轮交错主对照（`r6_acceptance_v7`）已实现 **下载 `91.0%` PASS（`1.30x`、`456.5 s/GiB`）** 与 **4×3M 并发 `104.8%` PASS（`1.33x`、`428.4 s/GiB`）**、普通 UDP 256B/8KiB 均 `100.0%` 及 60m 稳定性 PASS；但 **Part A 单流 6 MiB 上传为 `49.8%`（`987.9 vs 1982.6 KiB/s`，`vps247` 默认 `net.core.rmem_max=212992` `UdpRcvbufErrors` 导致）**，且 P2 `daily`/`game`/hop 周期专项（T9）待后续，故本条如实保持未勾选。
- [x] N6 多路复用硬门槛：共享会话、独立 KCP、普通 UDP 无 ARQ、stream/flow 生命周期和安全隔离、总预算/有界 DRR 公平调度、活多流会话 `UDP→TCP→UDP` 切换（§11、§12 Part C 及 60m 压测 `T+1806s` 均实证 `sha_ok=True`、`tcp 0->1->0`）、热 OPEN 无新增 RPC/握手；TCP fallback HOL 如实记录（`3c7208cbd`..`3145aecd8`）。
- [x] C1–C5 自动载体管理硬门槛：Server 单 `udp2raw` 实例、Client 按兼容上游共享、强制 `--cipher-mode none`、512 端口 `20000-20511` hop 全局按需池与 `ip_local_reserved_ports` 保护、4 个 RPC lease（含 owner 校验与半 TTL 续租）、`0600` 临时密钥与 stdin-EOF/shutdown 清理均已完成双 JDK 单测（`R5StabilitySecurityAndCarrierTest` 10/10）及 **Linux 真机 Root 实测（§12.3 Part D1/D2 与 §12.4 60 分钟连续 40 次续租全通）**；`udpHop` 周期调优（T9）归后续。
- [x] D1–D7 验收：统一 DNS Core 缓存、EDNS0 OPT `ttl=0` 跳过且保留 ECS 拒绝、默认 RSS `prefetch=true`/`serveExpired=true`/`MEMORY`/5s 负缓存上限、通用 DNS 默认关闭、`serveExpiredReplyTtlSeconds=60`/24h 保留/1800ms timeout、单 1000ms 热 L1 后台刷新（单在途、不扫 L2）全部通过双 JDK 回归（`8d331b670`，`Z4DnsCoreUnifiedCacheTest` + DNS 回归 55/55 PASS、`LEAK=0`）。
- [x] 安全与资源：复现再修（Z6 修复 7 项实网缺陷）、真实编解码与 `nftables` 计数、跨 EventLoop/backpressure、双 JDK 全量 `PARANOID LEAK=0`、故障和半关闭、认证/重放/放大、32 MiB `RecoveryMemoryBudget` 总预算与 VPS `279–312 MiB` `VmRSS`。
- [x] 分阶段小 commit、先 `master`（严格 JDK 8，`-DskipTests=false`）后 `git merge master` 至 `rss-21`（验证 `git merge-base --is-ancestor master rss-21 == 0`）、JDK 21 回归与 Fat JAR 打包、隔离公网端口/目录自动清理核验（`vps247_live_intact=true`、`rssClient_live_intact=true`）。
- [x] 同步 `docs/rss-transport.md`、`docs/reference/net/transport.md`、`docs/reference/net/dns.md`、`docs/test-benchmarks.md`、`docs/roadmap-plan.md` 及 `.ai-agents/network_and_proxy.md` ADR，如实记录已通过项与未达标/延期项。

### Z.2 非目标、候选参数与风险

不替换 KCP/RS/XOR/复制基础，不新增 profile、不翻译/内嵌外部 udp2raw raw socket 代码、不自动下载或升级可执行程序（按 C 自动启动/管理预装程序）、不复刻 QUIC/Hysteria2，不强制公共 RPC 转 UDP，不改无关 NodeRegistry/SS 用户限速业务；DNS Core 统一不等于新建第三缓存层或 DNS 调度体系。早期数据重放、加密 nonce、跨重启副作用、目标连接状态与路径切换是关键风险，先审查协议与复现，不宣称任意透明应用 0-RTT 安全可重放。共享 Session 扩大故障影响范围，TCP fallback 固有 HOL 不能承诺消除；1h 稳定性验收待 Z7（替代原 24h soak），不降低其他安全/资源门槛。外部 udp2raw 认证模式、系统权限、父进程异常退出与端口独占/conntrack 必须实测；具体 carrier 类名/租约/端口配置、新 wire 版本/类名、每 Session/peer 上限及 idle 参数、票据 5min/1min、early budget、3倍放大限制、32MiB、共享公平算法、80% 吞吐/110% P99 候选及 DNS 1000ms/30s/30min 初值需按基线与安全审查验证。旧计划的源码证据不等于最新代码已复现问题。此提交只更新计划，不执行 Java/Maven/真机测试。
