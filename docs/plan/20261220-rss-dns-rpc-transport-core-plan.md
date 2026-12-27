# RSS DNS RPC 复用 Transport Core 实施计划

2026-12-20 · 待实施 · 源码基线 `master@4c241a50d` · Java 8 开发，合并到 `rss-21` 后做 JDK 21 回归。本文只做静态审查与设计，未变更运行配置，未执行压测。

**先扩展 Transport Core，再让 RssLauncher 的全部 RSS 网络 RPC 走 UDP 优先、TCP 兜底的可靠流。** DNS、白名单、fakeEndpoint、relay、grant、lease 以及双向事件一起覆盖。正常时不预建 RPC TCP 数据连接。UDP 不通时在 Core 内走同协议 TCP，恢复后自动回 UDP。RSS RPC 双端同步升级，移除旧协议入口和兼容代码，不设切回旧实现的开关。

这是 [12 月 5 日 RPC 统一计划](20261205-transport-core-rpc-unification-and-fault-isolation-plan.md) T03–T06 的 DNS 落地方案，延续 [DNS 路由约束](20261130-rss-dns-routing-refactor.md) 和 [DNS Core 缓存方案](20261202-rss-native-0rtt-transport-dns-core-unified-plan.md)。本次明确取消 RSS RPC 的旧线协议兼容要求。旧计划中的 fakeEndpoint 映射重做、全库废弃代码删除和其他 RPC 产品迁移不作为前置。本次按当前 [AGENTS.md](../../AGENTS.md) 的 1 vCPU、768 MiB 整机预算验收，不沿用旧计划的 896 MiB 数值。

## 1. 现状与需要改的层

以下为当前源码事实。生产代码位置相对于 [org/rx](../../rxlib/src/main/java/org/rx/)，下文用 `rss/` 指 `util/rss/`，用 `core/` 指 `net/transport/core/`。表中行号仅对应上述基线。

| 环节 | 入口与证据 | 结论 |
| --- | --- | --- |
| 接入和路由 | `rss/RssLauncher.java:32–37`、`RssRuntime.java:100–102,805–806`、[RssDnsInterceptor](../../rxlib/src/main/java/org/rx/util/rss/RssDnsInterceptor.java#L172) | 内置 DNS、代理目标端口 53、后台刷新共用查询逻辑。ACL 先于缓存，`DnsServer.resolveCachedWire` 管缓存、合并、过期应答及刷新。只改 PROXY 未命中后选到 RSS 的分支。 |
| 远端方法 | `RssDnsInterceptor.fetchProxyFresh/fetchViaRpc:293–389`、`RssUpstreamManager.selectDnsCandidates:913–943` | 按用户授权、权重及能力选至多 3 个不同上游。优先 `queryDnsRecord(domain, type, tcp, token)`，A/AAAA 有旧版 `delegate.resolveHost(srcIp, domain)` 兼容路径。标准 SOCKS5 独立走 `RssSocks5DnsTransport`。 |
| 客户端 | [RssUpstreamManager](../../rxlib/src/main/java/org/rx/util/rss/RssUpstreamManager.java#L1427) 的 `getOrCreateRpcFacade`、`configureRssRpcClientTransport` | 同一上游有 pooled 普通调用和 stateful 事件两类代理。DNS 与白名单、fakeEndpoint、relay、grant、lease 共用普通池。默认 `rpcMinSize=1`、`rpcMaxSize=6`、`rpcRequestTimeoutMillis=3000`。两类代理均关闭 adaptive UDP 与压缩，启用 FAST 加密。 |
| 传输 | [Remoting](../../rxlib/src/main/java/org/rx/net/rpc/Remoting.java#L368) 的 `createFacade/sendEncoded/doRegister`、`net/rpc/RpcTransportClientPoolImpl.java:20–149` | 已有 `NetObjectPool<TransportClient> → TransportSession.send → TransportServer`。RPC 仍自行克隆配置、处理建连和握手取消、检查心跳、读 TCP 重连配置、取物理 channel 的 allocator。 |
| 服务端 | `rss/RssServer.java:148–178`、`RssRpcApp.java:112–150`、`net/dns/DnsRecordExchange.java:37–51,163–223` | `pureTcpServer` 注册同一个 `RssRpcApp`。方法参数 `tcp` 决定服务端对 DNS resolver 的查询方式，与 RPC 载体独立。出站仍用标准 DNS，现有 32 槽、单次 2000 ms、总计 3500 ms，短缓存上限 4096 项 / 2 MiB。 |
| Native 差距 | `core/TransportClient.java:443–456`、`TransportServer.java:148–150,185–189`、[MultiplexSessionPool](../../rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexSessionPool.java#L64) | 打开 `enableAdaptiveUdp` 只会进入旧的单端口 daily 快路。Native 已有 `openStream`、`MultiplexStreamChannel` 和 `ServerOpenHandler`，服务端接入仍耦合 SOCKS 目标连接，`attachCarrierChannel` 会再次安装 RXTC 握手。 |

**另一个可直接修复的问题**在 `fetchProxyFresh:302–317`。标准 SOCKS5 收到 `deadlineNanos`，RPC 仅在挑下一个候选前检查。借池与 `Remoting.awaitMethodResponse:802` 分别计时，地址兼容调用还能再等一次。即便只用 TCP，也无法靠当前写法保证 3 秒总预算。Native 的 `onOpenRetryTick` 又使用默认 20 秒的 UDP 判死阈值，`hotOpenTimeoutMillis` 默认至少 5 秒。直接换载体会把这个问题带到冷启动和热开流。

## 2. 统一后的调用链

```text
DNS Core → RssDnsInterceptor ─┐
其他 RSS 控制方法与双向事件 ────┴→ SocksRpcContract
                ↓
Remoting · Fury、方法、事件、请求关联、幂等与业务超时
                ↓
TransportClient / TransportServer → TransportSession 有序消息
                ↓
Core · MultiplexSessionPool → MultiplexTransportSession → 每流 MultiplexStreamChannel
                ├─ 正常路径   Native v4 UDP 可靠流，KCP + daily FEC
                └─ 故障路径   Native v4 TCP，冷建 SESSION_OPEN，热切 TCP_BIND
                ↓
RssRpcApp → DNS 方法走 DnsRecordExchange → 标准 DNS resolver
          → 其他方法交给原业务处理器
```

- **Core 先行。** T-01 固定基线。T-02、T-03 的验收用任意二进制消息，启动测试时不需要 RSS 服务或 RPC 授权。T-04 让 Remoting 只面向连接和消息契约。T-05 再替换 RSS 双端，T-06 完成验证及迁移说明。
- **只保留一条 RSS RPC 路径。** 不新增 DNS 专线、DNS 连接池、RPC 专用切路状态机或第二套 KCP。删除 RSS 侧 pure TCP、旧 adaptive 选择和为旧 peer 保留的 DNS 方法降级。TCP 兜底承载同一 Native 协议。传输按序补发未确认字节，RPC 不能因此重复执行有副作用的方法。
- **范围判断。** 按本次入口覆盖全部 RSS RPC。通用能力提供给其他服务复用。标准 SOCKS5、SS、普通 DNS 出站和 LocalChannel 保持各自契约。Local 不产生网络连接。独立的 Nameserver、Rendezvous、ShardingEntityDatabase 不在本次业务迁移范围。Rendezvous 使用独立观察端口，Sharding 和部分 Nameserver 允许省略 Native 必需的凭证。不得因 RSS 清理而删除仍有调用者的公共 API。

## 3. 端点与资源契约（拟定）

RSS 双端直接选择 Core 的可靠流入口，不增加协议选择项。沿用显式 `rpcEndpoint`、`rpcPort` 或现有端口推导。Server 的 `actualRpcPort` 同号绑定 UDP 与 TCP，一个 `TransportServer`、一次 `Remoting.register`。端口限 1–65535，任一冲突或绑定失败撤销本次已建资源并报错。服务端监听 TCP 无需客户端预连。控制流首版采用 `DAILY_ID`、`UdpCarrierMode.DIRECT`、固定目标、MTU 1200 B、FAST 加密、关闭业务压缩与 0-RTT。KCP、FEC、路径恢复由 Core 管理，不依赖用户数据面 profile、跳端口和受管租约。

| 上游 | UDP 优先路径 | TCP 兜底路径 |
| --- | --- | --- |
| RSS 直连 | 与 TCP 共用 RPC 端点，启动时用独立 bootstrap resolver 固定到代际，避免注入 DNS 后解析自身 | 同一已解析 RPC 端点，沿用物理 TCP Egress |
| SOCKS5 → RSS | 复用 `net/socks/RssSocksCarrier.open` 的 UDP ASSOCIATE，在 lease 就绪前不发包，MTU 只扣一次外层头 | 经同一代理 `installTcp` 发 CONNECT，冷建和热切都生效。代理拒绝 UDP 时可走 CONNECT，禁止绕过代理直发。UDP ASSOCIATE 必需的 TCP 控制连接单独计数 |
| UDPCLIENT 固定映射 | 为该类型拟增可选 `rpcUdpEndpoint`，必须是有效的专用 RPC UDP 映射，不挪用数据专用 `udpClient/adaptiveUdpClient` | 使用既有 `rpcEndpoint`。未配置 RPC UDP 映射视为本路由无可用 UDP 载体，记录原因，直接进入同协议 TCP，禁止越过映射发裸 UDP |
| 无内层 RSS 的标准 SOCKS5 | 原 DNS UDP 交换 | 原 DNS TCP 交换，不建 RPC |

| 资源 | 归属与硬边界 |
| --- | --- |
| 普通与事件连接 | 保留 `NetObjectPool` 的 min/max 与独占 lease，Native 每个 pooled client 持有 1 条逻辑流，多次调用可重复借用。每个上游池键最多 1 个普通父会话，事件键另有 1 个父会话和 1 条长流。默认 6 个并发普通调用加事件共 7 流、最多 2 个父会话。数据面不共享这两个父会话。 |
| 容量与隔离 | 首版要求 `0 ≤ rpcMinSize ≤ rpcMaxSize ≤ 64` 且 max 至少 1，超范围拒绝，沿用 Native 默认每父会话 64 流上限。服务端拟限 32 个 RPC 父会话、128 条活跃或待开逻辑流，叠加现有更小的全局限制。预留名额后才创建，满额返回 capacity 或拒绝建连，取消、异常、关闭只退一次。 |
| 内存与等待 | 复用 `RecoveryMemoryBudget.GLOBAL` 默认 32 MiB 含 512 KiB 控制保留，沿用 daily 单父 4 MiB 切片上限，不预分配。不为 DNS 再划 32 MiB。Native RPC 每方向按进程累计尚未写完或尚未组装完的帧，分别限 16 MiB + 5 B，包含帧头。发送前、收到长度头后预占，写完成、转交解码、失败或关闭时归还。拒绝发生在写帧头前，入站超预算关闭该流。已接纳帧随 Netty 水位排空。 |
| 生命周期 | 使用现有 EventLoop、业务调度器、池回收和 `MultiplexSessionPool` 的 60 秒空闲回收 / 10 秒巡检。池对象按配置代际持有，不能随 `Sys.deepClone` 复制运行时句柄。按键隔离端点、服务、普通/事件角色、身份与凭证指纹、路由、代际、安全模式、Egress、profile、载体和预算。剩余请求时间不进池键。 |

## 4. 实施任务（全部待实施）

### T-01 · P0 · 固定基线与可观察结果

先在 `rxlib/src/test/java/org/rx/util/rss/` 拟增 `RssDnsRpcTransportTest`。复用 `RssTest.dnsAopInterceptsShadowAndSocksTcpUdpAcrossRulesMixedUpstreamsAndServerGuard` 的启动及清理方式，只配一个 RSS 上游。真实走 `Remoting`、FAST 握手、`RssRpcApp`。基线阶段只用测试夹具和当前配置隔离出站 DNS。生产类改动放到 T-05，若测试不能注入回环 resolver 列表，在 T-05 为 `RssRpcApp` 增加包内构造重载，生产默认仍取 `DnsClient.remoteNameServers()`。分别记录 DNS 入口次数、RPC 方法次数、resolver 收包数、逻辑流及父会话数。禁止合计 SOCKS5 与 RPC 命中数作为通过证据。

记录旧版 A/AAAA 兼容调用、正常 RCODE、重载、池满和超时分段，故障样本只记录实际结果。旧版仅用作测量对照。T-02、T-03 必须先用纯 Core 回环通过，再改 Remoting 与 RSS。

### T-02 · P0 · 在 Transport Core 补齐通用可靠消息入口，依赖 T-01

在 `core/TransportConfig` 拟增 `reliableClient(endpoint)` 和 `reliableServer(port)`，双端使用同一套 Native v4 可靠模式。Core 输入为端点、服务标识、认证材料、载体初始化器、预算与代际，输出为现有 `TransportSession`。缺少非空凭证、FAST 加密或存在相冲突的旧 adaptive 设置时，在创建连接或绑定监听前拒绝。

1. **复用建连与接入。** 在 `core/multiplex/` 从 `net/socks/RssNativeHub` 的 `handleUdpSessionOpen`、`createServerSession`、`NativeTcpAttachHandler` 提取拟增 `NativeSessionAcceptor`，复用认证、nonce 防重放、反放大、`OpenClaimTable`、TCP_BIND 和关闭清理。SOCKS 目标解释与拨号留在原 Hub。给 `MultiplexSessionPool.openStream` 和 `MultiplexTransportSession.createClient/createServer` 增加接收通用 socket 配置及 MTU、压缩、流数限制快照的入口，原 SocksConfig 调用处转成快照。RPC 不得构造虚拟 SOCKS 目标或回拨自身端口。
2. **双端接线。** 在 `TransportServer.start/initChannel` 为可靠流服务同时绑定 UDP 和 TCP。TCP 在物理 Egress 解码后只接 RXU4，保留分段读取、未读字节、握手超时和连接配额。UDP 接 SESSION_OPEN 和已认证会话包，TCP 只接同一服务的 SESSION_OPEN 或 TCP_BIND。未知类型、越界或认证失败关闭或丢弃。认证使用上层注入的本监听器凭证，不能拿数据面授权替代。客户端由 `TransportClient.connectAsync` 调用 `openStream`，Core 不依赖 Remoting 或 DNS 类型。
3. **固定服务。** 由 RPC 适配传入固定 OPEN metadata（拟定 ASCII `rpc/1`），Core 只比对不透明服务标识。复用 `MultiplexTransportSession.ServerOpenHandler.onOpenStream`，仅接入当前注册服务。拒绝任意目标、datagram、grant、early data 及提前转发。设置 `zeroRttEnabled=false`、grant supplier 与 early data 为空，冷启动不调用 `capabilities`、`issueNativeGrant` 或任何租约方法。新流通过认证并确认 OPEN 后才允许业务消息。
4. **只装一次帧层。** 抽取 `TransportClient/Server` 握手完成后的共同装配。客户端通过 `preConnectInit`、服务端通过 OPEN 回调在激活前安装解码器及 session handler。Native 已有认证与 AEAD，禁止再走 `attachCarrierChannel` 或叠加 RXTC、AEAD、压缩、FEC。复用 `DefaultTransportSession` 的 4 B 长度、1 B 类型、payload 和 READY 逻辑。核验两端解码器现有 `maxFrameBytes + 1` 与实际总长，按 payload 上限加 5 B 校验，防整数溢出，默认 payload 16 MiB。半帧断开只清本流。
5. **身份与代际。** Native 每流用现有非零随机 `openId` 作逻辑 sessionId，传到 `MultiplexStreamChannel`。服务端用 `putIfAbsent` 防冲突，按实例条件移除，独立 attrs、metadata、pending 与订阅。认证和加密状态来自已验证的父会话，服务端取认证客户端 peerId 及实际观察到的地址，冷 TCP 时从该 TCP channel 取地址。Native ACK 无服务端 peerId 字段，客户端不冒用自己的 peerId，未提供时明确为空。路径切换不换逻辑 ID、身份快照或触发重订阅。新连接代际才恢复订阅，拒绝旧代际回调。保留 `isAdaptiveUdpNegotiated` 的旧含义，`isUsingUdp` 读取实际路径。

6. **连接创建和释放。** 拟增 `core/TransportClientFactory`，把原 `RpcTransportClientPoolImpl` 中通用的配置快照、连接及握手取消、迟到关闭先放到 Core。工厂只依赖传输配置、载体和截止时间。抽取 `TransportClient` 内与 `AbstractTcpReconnectClient` 绑定的重连通知和代际判断，让 Native stateful 在父会话终止时重新发起 UDP 优先的可靠流，禁止调用旧 TCP 连接入口。新流直到 READY 前都不能对外借出。

### T-03 · P0 · 在 Core 补齐控制流的时间预算与载体适配，依赖 T-02

**为什么要扩展。** [PathHealthMonitor](../../rxlib/src/main/java/org/rx/net/transport/core/path/PathHealthMonitor.java#L19) 限制判死 10–30 秒，探测间隔 1–2 秒。仅修改全局参数既达不到 DNS 的 3 秒预算，也会改变数据面。拟在 `TransportConfig` 和 `MultiplexSessionConfig` 注入不可变的控制流时序策略，把策略标识加入父池键。复用 `PathHealthMonitor` 与 `MultiplexTransportSession` 的动态 tick、探测与切换状态机，保留数据默认值。以下为拟定初值。

| 场景 | Core 行为 |
| --- | --- |
| UDP 冷建 | 发起者的建连剩余时间为 B 毫秒，从启动载体算起。载体就绪后立即发 OPEN，UDP 窗口 W 取 `min(600, floor(B / 3))` ms，W 至少 2 ms 时在 W/2 重发一次。默认 3000 ms 对应 0、300 ms 两次尝试，600 ms 开始 TCP。使用 `armOpenRetryTimer/onOpenRetryTick` 调度，绑定或载体确定不可用立即回退。到达 W 时仍未就绪则取消载体准备，晚到的 lease 必须关闭。总时间已耗尽不再发起 I/O。 |
| UDP 到达但 ACK 丢失 | 现有 `dialInitialTcpFallback` 会复用 UDP 的 sessionId/nonce，而 `RssNativeHub:984–988` 拒绝重复 OPEN。为未确认的控制连接在 Core 重新建立握手代际，TCP 用新的 sessionId、nonce 和 openId。先作废原尝试，再移交未完成的逻辑开流请求，旧迟到 ACK 丢弃。未确认服务端父会话 5 秒内回收，重放记录按原 TTL 保留。只允许一个 READY 胜者发送业务，禁止放松去重或认证。 |
| 活跃 UDP 黑洞 | 控制流专用探测间隔 250 ms，有待开流、在途请求或未确认数据且无有效认证 UDP 接收时，在 250 和 500 ms 发独立探测。连续 750 ms 无有效接收且至少两次探测无响应，触发 `initiatePathSwitch`。无活动不降级，单次丢包、高 RTT、DNS 慢或拥塞本身不触发。复用 `nextDeadlineMillis`，不增加轮询线程。 |
| 已确认会话热切 | 原父会话经 `TCP_BIND` 认证，用 PREPARE → READY → COMMIT → COMMIT_ACK 屏障同步 epoch 与流偏移。仅恢复未确认字节。TCP 冷建和热切的拨号、绑定、开流均计入预算，单条流到期只取消该流的等待，不剥夺其他活流的切换机会。 |
| 恢复 UDP | 在 TCP 上沿用 Core 的恢复探测，5 秒起步、退避上限 30 秒并带抖动。两个独立认证应答后按同一屏障切回 UDP，排空并释放回退 TCP。冷 TCP 成功后也必须补建或恢复 UDP socket / 代理 lease 才能回探。没有映射时不做直连探测。 |
| 两条路径都失败 | 截止时请求只完成一次，清除待开流、重试、定时任务与缓冲引用，最后一个等待者离开且无活流才回收未建成的父会话。认证失败或明确策略拒绝直接失败。禁止换成旧协议或明文。短于切换耗时的调用允许按期失败。 |

在 `MultiplexTransportSession.bindClientUdpSocket/dialRawTcpChannel` 和 UDP 重建处拟增加通用载体初始化回调，默认直连，RSS 传入外层 SOCKS5 的适配器。lease 失效关闭相应载体并通知 Core，重建也必须经过相同代理。端点、代理身份和映射纳入池键。对待响应但 KCP 已收到 ACK 的情况，由调用方登记通用“等待对端数据”计数，完成或取消时归还，接入 `hasActiveTrafficOrUnacked`，不能把业务方法名引入 Core。

### T-04 · P0 · Remoting 使用统一消息契约，依赖 T-02、T-03

1. 为 `RpcClientConfig.poolMode/statefulMode` 增加接收 `TransportConfig` 的重载，`RpcServerConfig` 使用已有构造器，保留池大小、事件版本和重连语义。`RpcTransportClientPoolImpl.createPooledClient/createSharedClient` 改用 T-02 工厂并删除重复的建连实现。保留 `RpcTransportClientPool` 接口及 `NetObjectPool.awaitAsync`。池化禁自动重连，归还时清 handlers，损坏连接 discard。stateful 长期持有，竞争失败的候选立即 close，Local 不重连。配置可深拷贝，父池和执行器由工厂按代际注入。
2. 在 `TransportClient` 统一 ready、重连策略、最近有效接收时间和代际，替换 `isClientSessionReady` 与 `Remoting.isClientHealthy` 的两份判断。用单调时钟从 READY 起算，收到有效帧更新，启用心跳时超过 2 倍心跳超时判不可用，未启用时只看连接与 READY。保留 `Remoting.ping` 业务探测，路径 ACK 不能代替方法可用性。
3. 给 `TransportSession` 拟增默认 `allocator()`，从 `Remoting.sendEncoded` 移除直接取物理 channel 的要求。请求写使用 `sendAsync` 观察异步失败，`DefaultTransportSession.writeFrame` 对帧头与负载组合完成，任一写失败关闭该逻辑流。发送所有路径消费一次 ByteBuf，接收回调借用，跨线程先 retain、结束 release。发送完成仅代表本地写出。

**RPC 截止与取消**

- T-04 提供接口，T-05 在 `fetchProxyFresh` 复用现有单调截止时间 D，传到 `fetchViaRpc` 和普通查询，后台刷新也走该入口。正数配置限在 1500–8000 ms，非正数按 DNS 现值 3500 ms。每个方法还受 `resolveRpcRequestTimeoutMillis` 限制。有效截止取 D 与方法自身截止较早者，借池、建连、握手、开流、排队写、等待响应共用。例如 3000 ms 中借池及建连耗掉 850 ms，首个上游再耗 1600 ms，所有剩余候选合计最多 550 ms。
- 拟增 `Remoting.withDeadlineNanos(long, Func<T>)`，仅包住同步代理调用。复用现有 FastThreadLocal 模式，嵌套取更早值，finally 恢复或移除。代理在借池前捕获截止写进 `ClientBean`，异步回调显式读取该值。禁止改共享 `RpcClientConfig`、向远端发送本机 nanoTime 或把线程上下文带给下次调用。
- 为 `net/rpc/RpcTransportClientPool` 及其 `RpcTransportClientPoolImpl`、`net/NetObjectPool`、`org.rx.core.ObjectPool` 拟增 `borrowLeaseUntil(long deadlineNanos)`。保留无参 API，在 `borrowConf` 和原池超时、嵌套借用取最早截止。复用 `remainingMillis/resolveBorrowTimeout/awaitAsync` 及阻塞线程检查。公共扩展若未实现限时借用，应显式拒绝该重载，不能忽略截止。超时取消待开流，晚到连接只销毁一次，预热不继承请求截止。
- `Remoting.awaitMethodResponse/completeMethodResponse/resendPending` 对成功（含合法 null）、失败、超时做单次原子完成，匹配请求 ID、client 与代际。迟到包不唤醒下一租户，待发任务在 EventLoop 写入前复查截止。已写出后不保证远端停止，服务端出站保留自身上限。同步等待只允许业务工作线程。
- 保留 Fury、MethodMessage、EventMessage 和 MetadataMessage。按每条逻辑会话的 READY 顺序先发版本元数据，再开放方法及事件。路径切换不重订阅。新会话代际按最新订阅集合恢复一次，只有原幂等白名单内且尚未到期的请求可以跨会话重放。事件、租约变更和其他非幂等请求不能因写失败自动再发。

### T-05 · P1 · 一次替换 RSS 双端并移除旧路径，依赖 T-04

1. `rss/RssSupport` 拟增 `applyRpcTransport`，供 `RssUpstreamManager.getOrCreateRpcFacade` 的 pooled / stateful 和 `RssServer.configureRssRpcServerConfig` 使用。改用 T-02 可靠流入口，删除两端重复的纯 TCP 配置和旧协议分支。复用 `resolveRpcAuthSecret` 的显式配置、环境变量、凭据派生顺序，保留 token、事件版本、敏感方法表与服务端计算超时。min=0 也提前校验凭证。两类代理共用稳定客户端身份，当前 `username:UUID` 按 UTF-8 校验 1–64 B，超限明确拒绝，不能截断导致串身份。
2. `RssClientConf.SocksServer`、自定义 reader 的字段白名单及解析、`RssClient.validateForRuntime` 同步处理第 3 节专用映射。仅 UDPCLIENT 可配，地址与端口按 `validEndpoint` 校验。为 `RssUpstreamManager` 的 facade 键加入有效路由及映射，比对完整隔离维度，不能只比较 hash。服务端新增同号 UDP 监听前检查与固定 UDP、跳端口、其他服务的冲突。
3. `RssDnsInterceptor.fetchViaRpc` 统一只调用 `queryDnsRecord`，传递 T-04 截止，移除 A/AAAA 兼容重查、拆 delegate、合成 TTL 常量和失效形参。清除 `SocksRpcContract.queryDnsRecord` 的旧版 unsupported 默认行为，更新实际实现和测试替身。保留 `DnsResolveInterceptor.resolveHost` 在独立地址解析入口的现有用途。服务端 `RssRpcApp.queryDnsRecord` 同时要求已认证加密会话及合法 token。地址兼容调用次数应为 0。
4. 只接受 12–65535 B 的对应 DNS 响应，复用 `DnsRecordExchange.validateWireResponse` 的问题校验，远端出站 ID 由服务端校验，客户端以 RPC 请求关联和问题匹配为准，再回填本地 DNS 请求 ID。保留 TTL、CNAME、SOA、NXDOMAIN 及现有 RPC 有效 SERVFAIL 直接返回语义。标准 SOCKS5 的 SERVFAIL 换候选规则不变。超时、无效包或失败在剩余预算内选下一个授权候选，全部失败交由 DNS Core 的过期应答或 SERVFAIL 处理。禁止 PROXY 转本机 DNS。保留 ACL、hosts、内置 .lan、缓存分区与合并刷新逻辑。
5. `RssRuntime` 发布新代际后新查询用新池，刷新先检查代际、用户和规则。旧请求沿用 `tryRetainDnsQuery/releaseDnsQuery`，`closeLater/closeWhenIdle` 按现有 30 秒首次检查、1 秒复查、60 秒强制关闭。失败回滚关闭新代资源并恢复原 delegate。仅持有者关闭父池。检查白名单对端地址、relay/lease 身份和事件定向不受切路影响。
6. 更新 `RssReviewFixesTest:302` 的阻塞替身使它阻塞在 `queryDnsRecord`，改造 `RssTest:2839–2892` 及 `R5GfwCleanupEgressAndFastRpcTest` 的 RSS 对端和 TCP 专属断言。测试只靠旧实现通过时必须修改夹具，不为测试保留旧协议。用 `rg` 逐项复查 `SocksRpcContract` 实现类、匿名类和测试桩，删除仅供旧 RSS RPC 使用的工厂、开关、注释与文档。

### T-06 · P1 · 验证、发布前检查及回退，依赖 T-05

沿用 `DiagnosticMetrics`，按角色、载体、结果分类采集借池、握手、开流、写入和响应耗时，记录父会话创建/复用、活跃流、切换原因、队列深度与字节数、超时阶段、拒绝、迟到响应。RPC 可用性、事件订阅、DNS RCODE 与数据面健康分别计数。指标及新增日志不含域名、凭证、token、个人地址或逐请求标签。同步更新 [RPC](../reference/net/rpc.md)、[Transport](../reference/net/transport.md)、[DNS](../reference/net/dns.md) 和 [RSS 传输说明](../rss-transport.md)。

**不支持新旧混跑。** 发布前确认双端制品版本、同号 TCP/UDP 映射与监听、各上游实际 UDP 可达性。先用隔离端口验证新的一对，再安排双端配套切换。认证串用、重复执行、泄漏或性能门槛未过时不发布，已切换时成对恢复上一版制品和配置。无运行期旧协议回退。本文不触发部署、改防火墙或修改生产配置。

## 5. 验收矩阵

测试目录为 [rxlib/src/test/java/org/rx](../../rxlib/src/test/java/org/rx/)。拟增 `util/rss/RssDnsRpcTransportTest`（A-01、A-05、A-06）、`net/rpc/RemotingDeadlineTest`（A-02）、`net/transport/core/NativeTransportSessionTest`（A-03、A-04）。测试使用独立回环临时端口与可控 resolver，串行恢复 DNS 注入、系统属性、调度任务和监听器。所有下列结果均为预期。

| ID | 操作 | 通过标准 |
| --- | --- | --- |
| A-01 | 内置和代理 TCP/UDP 53 分别查 A、AAAA、TXT、CNAME、带 SOA 的 NXDOMAIN 和 SERVFAIL。对同一冷 key 同步发 32 个请求，延迟 resolver 响应，随后立即复查，再触发一次刷新。 | 健康 UDP 与强制阻断 UDP 两组各执行一次。可缓存正答并发仅 1 次 RPC，预取阈值外的热命中新增 0 次，单次刷新新增 1 次。各自 ID、TTL 与 RCODE 正确。BLOCK、DIRECT、hosts、标准 SOCKS5 新增 0 次 RSS RPC，A/AAAA 返回坏包不调用 resolveHost。 |
| A-02 | 池满、初连慢、响应慢、失效候选、3 候选、超时同时返回 null、发送拒绝、迟到响应与下一次租用交错。覆盖配置 0、1000、3000、10000 ms。 | DNS 预算依次 3500、1500、3000、8000 ms，方法仍受自身更短限制。可控时钟下截止后无新写，空闲回环实际等待不超对应预算加 100 ms。合法 null 正常完成，pending、借出数归零，无线程上下文残留。 |
| A-03 | 同一上游 6 个不同域名并发未命中，在测试 resolver 延迟回包期间采样，另建 1 条事件流，同时传输大文件。关闭一条普通流并定向推送事件。分别拆包、粘包、半关闭，测 payload 上限减 4、上限、上限加 1。 | 直连且 UDP 健康时不建 RPC TCP 连接，普通 1 个父会话 6 条流，事件另 1 个父会话，数据会话隔离。7 个逻辑 ID 不重复，无串包。前两个边界长度独立测试成功，超限写被拒绝且正确释放，截断不影响兄弟流。无额外 RXTC 握手或 grant 调用。 |
| A-04 | 冷启动屏蔽 UDP、单向丢弃全部 UDP 建连 ACK、热流 UDP 断开 25 秒后恢复。再模拟父会话断开、队列满、开流取消、并发迟到 ACK。 | 默认预算下冷 UDP 黑洞在 600 ms 加 100 ms 调度容差内发起 RXU4 TCP，健康回环 TCP 上 3 秒内完成查询。单向丢包使用新握手只执行一次。热切在回环黑洞下从有未完成请求且认证包断流起 850 ms 内发起 TCP，3 秒内完成在途查询。恢复双向 UDP 后观测连续两次认证探测成功、自动切回及 TCP 释放。热切换不重订阅，真重连只恢复一次。未授权重放次数 0，失败或超时后无遗留开流与字节额度。仅丢单包、空闲或 resolver 慢但探测正常时，TCP 拨号次数为 0。 |
| A-05 | 旧协议拒绝、Local、外层 SOCKS5、UDPCLIENT、全部现有 TCP Egress，错误密钥、错误 token、重放、非法 metadata、64/65 B peerId、min=0、端口冲突。 | 旧 RXTC 在 RSS RPC 端口成功数为 0，Local 不绑网络端口。嵌套代理测试覆盖 UDP ASSOCIATE 成功、被拒、途中失效三组，抓取测试代理两端计数确认无直连。固定映射无裸发。拒绝无认证、错误服务和明文。校验白名单观察地址、relay/lease 身份和事件定向。 |
| A-06 | 同端点不同用户权限、凭证、配置代际，切换 RPC 端点，删除用户、刷新未完成时重载及发布失败回滚。 | 无越权、无跨代消息完成、无失效刷新覆盖新答案。PROXY 失败时本地 resolver 收包 0。旧代 60 秒加 1 次巡检内释放，不影响新代。 |
| A-07 | 运行下述定向回归、A/B 与 1 小时混载。 | 保存提交号、JDK、实测数据、资源曲线、失败分类和回滚演练记录，满足下述门槛才建议扩大使用。 |

### 执行方式与拟定门槛

仓库根目录 PowerShell，选定对应 JDK 后运行。第一组测试用于基线和迁移后回归，第二组类须先实现。故障注入仅用隔离测试夹具，长稳与性能取样关闭 PARANOID，两版保持相同设置。

```powershell
$baseline = 'TransportCoreTest,TransportPathManagerTest,Z2NativeMultiplexAndZeroRttTest,RemotingTest,RemotingTransportConfigTest,RpcLeaseAbaAndDualSaturationTest,NetObjectPoolAndSocksV4Test,ObjectPoolV4HardeningTest,R5GfwCleanupEgressAndFastRpcTest,RssUpstreamManagerTest,RssReviewFixesTest,RssStandardSocks5DnsTest,RssTest#dnsAopInterceptsShadowAndSocksTcpUdpAcrossRulesMixedUpstreamsAndServerGuard,DnsServerIntegrationTest,DnsRecordExchangeTest,Z4DnsCoreUnifiedCacheTest,RrpIntegrationTest,SocksProxyServerIntegrationTest,ShadowsocksServerIntegrationTest,Socks5ClientIntegrationTest'
$planned = 'RssDnsRpcTransportTest,RemotingDeadlineTest,NativeTransportSessionTest'
mvn.cmd -pl rxlib -am "-DskipTests=false" "-Dio.netty.leakDetection.level=paranoid" "-Dtest=$baseline" test
mvn.cmd -pl rxlib -am "-DskipTests=false" "-Dio.netty.leakDetection.level=paranoid" "-Dtest=$planned" test
```

- 检查 Surefire 报告中每个目标实际执行，失败、错误、目标漏跑和 Netty LEAK 均为 0。按仓库流程先在 master 用 JDK 8 验证，实施提交合并至 rss-21 后用 `git merge-base --is-ancestor master rss-21` 核对，JDK 21 重跑并执行 `mvn.cmd -pl rxlib -am "-DskipTests=true" package`。不以打包替代测试。
- 使用基线提交的 TCP 与改后 UDP 优先版本对照，另在改后版本阻断 UDP 验证同协议 TCP 兜底。Server 1 vCPU / 768 MiB 计入 OS、JVM、堆外、线程栈、socket 和同机服务。Client 独立固定机器，记录硬件和 JVM 参数。固定本地 resolver 延迟 5 ms，用唯一域名强制未命中，热缓存另测。链路取 RTT 1 ms / 0% 丢包及 RTT 80 ms / 双向各 2% 独立丢包。并发 1、6、32，预热 30 秒，测 120 秒，交错 3 轮取中位数。区分冷连首查和池已预热，额外混入一条持续数据下载及每秒一次 RPC 探测。
- 每组报告成功率、QPS、P50/P95/P99、CPU、堆外、队列峰值、连接/FD 数、线流量和数据吞吐。无损 UDP 首选路径及已切稳的 TCP 兜底路径分别对基线，成功率均不得下降，QPS 至少 95%，P99 至多 110%。弱网 UDP 首选成功率不低于基线，记录 P99 和 QPS 比值，目标为 P99 下降至少 10% 或 QPS 提升至少 10%。混载数据吞吐至少保留同条件基线的 95%。上述均为决策门槛，无实测收益结论。
- 最终候选做 60 分钟混载，每 10 秒记录资源，含一次 25 秒 UDP 中断及一次配置重载。无 OOM、无持续控制请求饥饿，结束排空后借出、pending、待写和未释放预算归零，关闭夹具后存活连接及任务回到基线。实机规格更高时单列结果，不能替代 768 MiB 整机验收。

## 6. 需求追踪

| 必须交付 | 任务 | 验收 |
| --- | --- | --- |
| R-01 保留 DNS Core 的路由、缓存和解析语义 | T-01、T-04、T-05 | A-01、A-06 |
| R-02 统一 RPC 会话、健康、连接创建和预算 | T-02、T-04 | A-02、A-05 |
| R-03 通过 Core 多路可靠流实际复用 Native 与安全回退 | T-02、T-03、T-04、T-05 | A-03、A-04 |
| R-04 保护既有 RPC、认证、事件、重载及回滚 | T-02、T-04、T-05、T-06 | A-03、A-05、A-06 |
| R-05 在单核资源边界证明收益与稳定性 | T-01、T-06 | A-07 |

实施交付物包括代码与定向测试、配置说明、两版 JDK 报告、A/B 和长稳记录。当前交付物仅为本计划。
