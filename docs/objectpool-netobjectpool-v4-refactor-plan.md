# V4 ObjectPool / NetObjectPool 收口、Transport Core 统一与 Review 加固计划

- 状态：待实施，本次只新增计划文档。
- Review 基准：master `5703699bd0eb86ceff68c910aa978dfe44aec5a3`（up asynctrace）。
- 前置：[V2 精简加固](threadpool-objectpool-v2-hardening-plan.md)、[V3 Review / AsyncTrace](threadpool-objectpool-v3-asynctrace-plan.md)、[ObjectPool ADR](../.memory/memory_and_pool.md)、[ThreadPool ADR](../.memory/thread_and_timer.md)。
- 目标：公共资源管理只实现一次；core 不依赖 net；网络协议与资源所有权分离；Transport Core 成为唯一私有消息流传输实现，清理旧重构遗留，不做无收益的大重写。
- 约束：master 严格 JDK 8；AsyncTrace Agent 本阶段只针对 JDK 8；rss-21 仅 merge master 接收变更，其他 JDK Agent 适配暂不开展。RSS Server 按 1 vCPU / 768 MiB 整机（含 OS）验收。保留 Global + Net 两个默认动态业务池；关键终结基础设施不得扩展为第三个通用业务池。

## 1. 已确认取舍

| 项目 | 决策 |
|---|---|
| ObjectPool.RETIRE_LEAKED | 保留并恢复实际强制销毁能力 |
| closeObjectOnLeak | 恢复，建议默认 false；业务按借用寿命显式开启 |
| ObjectPool + NetObjectPool | 两层收口：通用资源状态机与网络资源适配分开 |
| runAllAsync / runAnyAsync / MultiTaskFuture / newCompletionService / computeThreads | 五项全部保留 |
| BLOCK / TRANSFER / CALLER_RUNS / queueOfferMode | 保持删除，无兼容层 |
| completionReturnedValue / INHERIT_FAST_THREAD_LOCALS / Unsafe CF 全局补丁 | 保持删除 |
| ObjectPool.setMaintainExecutor | 保持删除；构造期确定执行器 |
| AsyncTrace / Reject Handler / Managed Blocking / SINGLE / SERIAL / PRIORITY / Lease | 保留 |
| ForkJoinPoolWrapper | 迁移调用及测试后删除 |
| TcpClient / DefaultTcpClient / TcpServer | 迁移至 Transport Core 后删除旧私有 TCP 实现，不保留无必要的双栈 |
| TCP WarmPool | 先做最小原型及压测，满足原有语义且确有净简化才迁移 |

API 命名、Config 形式、Lease 接口、销毁回调、共享预算、TCP 迁移细节均为待验证设计，不要求逐字实现。公共 ObjectPool raw API 不在已确认删除范围。网络 raw 接口在迁移所有调用方后清理，不宣称 raw API 能防止跨代 ABA。旧 TCP 公共 API 删除可能是破坏性变更，外部消费者与 wire 兼容要求尚未核实；实施前明确迁移范围。

## 2. 最新代码 Review 概览

V3 已落地 AsyncTrace / AsyncTraceAdvices / AsyncTraceAgent / AsyncTraceBridge；新增有界关键终结 dispatcher；RPC pooled 路径、SOCKS UDP 内部路径开始真正持有本次借用凭证；ObjectPool 剩余毫秒向上取整，网络工厂识别 0 耗尽。五个便利 API 恢复方向保留。直接使用 ObjectPool 的网络业务主要为 RpcTransportClientPoolImpl 和 Socks5UpstreamPoolManager.UdpLeasePool；另有独立 TcpWarmPool。RPC 非池化模式为 facade 持有的共享连接，并非每次请求重新连接或关闭。

本轮是重点源码审查，不是全仓库每行代码重新审计。GitHub 搜索索引可能滞后，以固定 SHA 文件及实施时全仓库扫描为准。

## 3. ObjectPool + NetObjectPool 两层架构

```text
org.rx.core.ObjectPool<T>
  Lease/generation/CAS、容量、需求、空闲队列、维护、退避
  泄漏检测及强制销毁、deadline、Config、destroyHandler、统计
                         ↑ 复用
org.rx.net.NetObjectPool<T>
  默认 Net scheduler、网络创建 deadline、异步连接及取消/迟到清理
  必要时共享创建/空闲连接预算适配
                         ↑ 复用
RPC / SOCKS / RSS
  factory/validator/destroyer、协议、路由 key/generation、认证、pipeline
  每次请求/session 持有实际借用凭证
```

ObjectPool 只知道 T、通用回调、资源状态，不依赖 org.rx.net。NetObjectPool 不再实现一套队列、计数、Lease 状态机、扩缩容或维护调度。薄继承、组合或静态工厂均可；若继承导致 super 构造期调用未初始化子类，优先组合/工厂。默认使用 Sockets.scheduler()，不增加线程池。业务专用路由、认证、熔断和事件不下沉到 core。

## 4. ObjectPool 通用能力

### 4.1 恢复泄漏强制回收（用户明确要求）

ObjectPool.java L36 保留 RETIRE_LEAKED，L746–768 目前只做告警。恢复 closeObjectOnLeak / setCloseObjectOnLeak 或等价 Config，默认 false，leakDetectionThreshold=0 禁用；有阈值而未开启强制关闭时仅告警和指标。idleTimeout、maxLifetime 独立。

- 扫描读取同一 BORROWED 代次的 stateAndGen 和 borrowTime，阈值满足后复查状态、时间、身份及 generation；精确 CAS BORROWED -> RETIRED 获得唯一退休权，禁止先无条件从 conf 移除再 CAS。
- 与 recycle/discard/close/扫描协调；获胜者只执行一次计数、索引移除、销毁、补充信号。审计现有 doRetire 和 discardLease 对已经 CAS 到 RETIRED 的处理，避免漏减 borrowedCount 或重复减数。
- 强制回收必须销毁而不是归还空闲；旧 Lease 随后归还为 no-op，不影响新借用。合法长时间操作可能被主动关闭，配置文档明确风险；UDP 长 session 默认不应因短借用阈值强制关闭。
- 保留疑似泄漏限频日志、OBJECT_POOL_LEAK 指标及 RETIRE_LEAKED 退休原因统计。
- 测试：扫描暂停后 A 归还/B 新代借用；强制回收与 recycle/discard/close 并发；回收后补足容量；销毁异常；阈值为 0、关闭策略为 false、合法长操作与开启策略的区别。

### 4.2 统一 Lease 与统计

现有 ObjectPool.Lease<T> 已有 get/isReleased/recycle/discard/close 和 generation 防护。网络不应再复制这些状态。
- pooled RPC 和 UDP 内部直接传递 ObjectPool.Lease<T> 或共用同一轻量通用 Lease 接口。非池化共享 RPC 如需特殊释放策略，可通过通用 handle 适配；必须保留 facade 引用计数、pending 请求和关闭规则，不把共享连接改为每次关闭，也不把非池化语义硬塞进 ObjectPool 状态机。
- 迁移后删除 RpcTransportClientPool.ClientLease、UdpLeasePool.BorrowedLease 的重复包装及 AtomicBoolean。避免通过资源 identity 查找当前 Lease（上一轮 ABA 问题），实际借用凭证随异步请求/session 传递。
- UDP borrowedLeases 冗余计数改用 delegate.borrowedSize()；size/idle/borrowed/waiting 等使用 core 统一统计。业务 hit/miss、协议失败、路由标签仍有意义，可通过池名、低成本指标或必要回调保留，不引入每次借用的额外包装。
- ObjectPool Lease 本身已具备幂等释放，禁止网络层额外执行 raw recycle/close 作为找不到凭证的兜底。
- 不强制删除所有 ObjectPool raw API；记录裸对象借还不具备跨代 ABA 防护的契约。

### 4.3 统一超时预算

新增轻量通用方法（示意）：

```java
public static long resolveBorrowTimeout(long timeoutMillis) throws TimeoutException;
```

- 无当前 borrow deadline（-1）使用有效业务超时；耗尽（0）立即抛 TimeoutException；其余取业务超时与剩余时间最小值，剩余毫秒向上取整；负数/无限等待参数语义须明确，不默认为无限连接等待。
- 现有 currentBorrowRemainingMillis() 保留或收口为内部基础工具，避免重复计算。多层 connect/handshake/validate 必须共享绝对 deadline，不能每层重新获得完整预算；嵌套 borrow 时限制到父 deadline 的最小值，退出恢复。
- NetObjectPool 处理网络 timeout 适配；同步不可抢占的第三方工厂仍有时限边界，不能以 Thread.interrupt 或 Future.cancel 宣称真实 socket 已取消。
- 不为了超时为每次借用新增任务/线程。

### 4.4 统一销毁

可选 destroyHandler（如 Consumer<T>），默认沿用 tryClose；NetObjectPool 可给 Channel 使用 Sockets::closeOnFlushed，给 TransportClient/Socks5UdpLease 使用 close。所有退休、未注册的新建对象失败、构造失败、池关闭及迟到创建的销毁均遵守唯一所有权。重复 factory 返回现有 live 实例不得误销毁。销毁在锁外执行，异常不破坏容量/索引/补充；对异步 Channel close 明确提交关闭与真正关闭的区别。不要把网络关闭方式引入 core。

### 4.5 初始 Config 一次性生效

ObjectPool.java L497–520 在构造内 insureMinIdle 并启动周期维护；RPC/UDP 随后才 setBorrowTimeout/setIdleTimeout/setLeakDetectionThreshold，首次创建和维护可能使用默认参数。建议轻量 ObjectPool.Config（不必复杂 Builder）一次传入 minIdle/max、borrowTimeout、idleTimeout、maxLifetime、leakThreshold、closeObjectOnLeak、validationPeriod、maintainExecutor、name、destroyHandler 等必要字段，完成校验后才启动创建/维护。现有常用构造重载可委托；动态容量/合理配置 setter 保留，不恢复维护线程池切换。

验收：首次预热即使用完整配置；构造/定时器注册失败无资源泄漏；无 this 逃逸造成未初始化子类访问。

## 5. NetObjectPool 网络层收口

### 5.1 异步网络创建及清理

建议提供统一适配器，将网络创建 operation（含 completion、真实 abort/close、资源销毁）适配到 ObjectPool factory/validator。网络层传入协议相关操作，NetObjectPool 统一：

- 计算单一连接 deadline；连接与握手共享，不重复等待完整超时。
- 对需要的已知依赖使用 Managed Blocking，禁止阻塞 Netty EventLoop 或 WheelTimer；不在同一个饱和 Net pool 排队创建后再同步等待而不提供推进保证。
- timeout/interrupt/close/cancel 时原子决定所有权并尽力 abort 底层 connect/handshake/channel。只有接纳成功的对象才交给 ObjectPool。
- late success 无论 Future cancel 是否成功，都必须在创建者能看见真实资源的完成边界关闭。单凭 CompletableFuture.cancel + whenComplete 无法获取被丢弃的迟到结果。
- 同步 factory 继续支持；不默认创建新的 per-resource timer/线程。底层创建方必须遵守完成失败即销毁的契约。

### 5.2 RPC 收口

RpcTransportClientPoolImpl.java L20–105 目前有 ObjectPool + ClientLease 包装、连接工厂和配置。迁移至 NetObjectPool；保持 TransportConfig clone、TCP/local carrier、resetHandlers、Reconnect、健康检查和诊断。借用资源应检查 TransportClient 的 session readiness 是否符合业务要求，而不只是 channel connected。避免连接 deadline 临时覆盖 config 后永久改变后续正常重连时限。

RpcTransportClientPool / NonTransportClientPool / Remoting.borrowFacadeClientLease（L551–625）：
- pooled 路径直接使用通用 Lease；非池化共享 facade client 单独保持现有引用所有权协议，避免重复 new TransportClient 工厂代码。
- 非池化 candidate 竞争失败和初始化失败路径需验证明确关闭责任；当前 NonTransportClientPool.returnClient 原样返回 client，不能把它当销毁函数使用。不得改变正常共享请求/事件订阅、重连行为。
- 删除未使用的 recycleClientLease(pool, sync, lease, discard) 中 pool/sync 参数（L853–862），能简化则直接调用通用 release。
- 只有当现有接口全部完成迁移且编译/集成通过，才删除旧 borrowClient/returnClient、ClientLease 和不再必要的 NonTransportClientPool 类。公共接口的外部使用未知。

### 5.3 SOCKS UDP 收口

Socks5UpstreamPoolManager.UdpLeasePool（L306–445）与 udpPool factory（L568–620）迁移至 NetObjectPool；删除 BorrowedLease 的重复释放标志和 borrowedLeases 计数；SocksUdpUpstream SessionGroup/holder 持有实际 ObjectPool.Lease<Socks5UdpLease>。保留路由隔离、remote idle hint、RPC relay group、熔断、指标与关闭策略。旧 raw borrow/recycle/discard 在迁移后删除。

UDP 池管理改进：udpPools key 维度随上游/generation 可能增长，而当前只在 closeEndpoint/closeAll 删除（L644–675）。参考 TCP 池做有界 key 容量、空闲淘汰；不能关闭仍有活动借用/创建的池。淘汰与 computeIfAbsent/closeEndpoint 的原子协议需明确，关闭周期维护及资源。共享池注册/管理如有普遍需求可在 NetObjectPool 侧做轻量复用，不将 route key 写入 core。

### 5.4 TCP WarmPool（原型评估，不强制合并）

现有 TcpWarmPool（L60–300）自行维护 readyChannels、validate、TTL、退避、预热容量、销毁和维护调度。它是一次性交付，非循环借还。建议原型探索 ObjectPool.tryTake()（名称待定）：
- 仅尝试取已有空闲资源，miss 立即返回 null；不等待容量/同步创建/阻塞验证，不在 EventLoop 执行外部回调。
- 原子从池移除、释放池内容量/统计，移交所有权但不 destroy；后续 close(pool) 不关闭已移交 Channel。
- 按需异步补充，保留无流量时目标为 0、每 key 路由/认证/generation/MTU/traffic user 隔离。
- 保留全局 warm channel / in-flight dial / key cap，共享懒维护调度（0 per-pool timers）；严格区分预热库存预算与已移交活动连接预算。不要为了复用改为每个 key 独立周期任务，或引入完整第二套状态机。
- 若共享预算、验证非阻塞、一次性所有权等要求让 ObjectPool 复杂度明显增加，则保留专用 TcpWarmPool，只复用网络创建、deadline、销毁和共享维护等真正共性。

## 6. 最新 Review 剩余正确性问题

### R5-01 [P1] SOCKS UDP 创建取消后的迟到资源泄漏

Socks5UpstreamPoolManager.java L583–620：超时 catch 中 future.cancel(true) 后注册 whenComplete，希望关闭 lateLease。Socks5Client.java L323–385 的 handshake callback 直接 result.complete(new Socks5UdpLease(...))，未检查返回值。Future 已取消时 complete 返回 false，迟到对象不可由 whenComplete 获取，TCP control 连接可能泄漏。

修复：在真正资源产生点判断 complete 是否成功，失败即销毁新创建 Lease；所有 connect/handshake 失败或取消均保留明确 Channel/operation 引用并关闭。避免同一 Channel 被重复拥有。与 §5.1 合并，不只在外层 catch 加回调。测试：timeout/cancel 在握手前后、late success、失败竞态，Channel/ByteBuf/租约计数最终回归。

### R5-02 [P1] TCP WarmPool 创建失败及关闭竞态

Socks5UpstreamPoolManager.java L245–280：connectFuture.get 和 handler.readyFuture().get 分别使用完整 timeout；catch 仅在 readyFuture 已完成时尝试取 Channel，connect 成功但握手未完成/失败时未必能关闭。refill 检查 isClosed 后 readyChannels.offerLast 与 dispose drain 存在窗口。

修复：单一 deadline；捕获实际 connect Channel/operation，在未接纳的任何失败/迟到成功中关闭；关闭与 publish/预算计数使用原子所有权协议。并发 key cap/拨号预算也验证，避免 cap 仅为近似检查。测试握手卡住、连接失败、关闭期间完成、同时 refill，所有预算最终归零。

### R5-03 [P1] UDP 池 key 和周期任务生命周期无界风险

见 §5.3。高 routeGeneration churn 下池 map/维护 timer 可能持续累积。加有界注册与空闲淘汰；不能牺牲活跃连接正确性。测试 endpoint 关闭与新建竞态、反复路由更新、多个池空闲后内存与维护任务回落。

### R5-04 [P1] ObjectPool 构造后设置配置

见 §4.5。先完整初始化，再预热和调度；统一配置而非网络层继续补丁。

### R5-05 [P1；关键 Future 永久 pending 场景升 P0] Finalizer 满后关键完成仍会丢失

Tasks.java L36–65、L144–173：独立 finalizer 最大 2 daemon、1024 有界队列、30s idle expiry，拒绝时记录 dropped 并返回 false。它保护了双池饱和的一般场景，却不是最终进度保证。
- ThreadPool.java L2986–3008：部分 SERIAL finalization 忽略 false；另一处回退直接 completeExceptionally，需核查执行线程，不能在 timer 跑同步用户回调。
- NtpClient.java L247–249、Remoting.java L247–249：最终拒绝只记录日志；PeerUdpPuncher.java L267–295 有内部清理/直接 linger fallback，仍需区分外部 Future 完成；AbstractTcpReconnectClient.java L154–169 忽略 dispatchFinalization 失败。
- 修复：对已接纳的关键任务建立有界终结责任/准入，保证内部状态清理与终结通知不丢。隔离用户 callback，不能用无限队列、无限线程、盲目加容量或 timer 内联作为解决方案。若外部 callback 永久阻塞，明确无法保证任意用户代码进度；拒绝新增请求之前必须保留已接纳请求的终结资源。统一消费 boolean，禁止关键失败只 log。
- 测试 Global/Net + finalizer 两 Worker 都阻塞且 1024 队列满，覆盖 SERIAL、NTP、UDP punch、RPC COMPUTE_ARGS、reconnect；记录最终完成、清理、失败可观测性及 timer/EventLoop 延迟。

## 7. 重构遗留类与方法清理

以固定 SHA 源码为准，实施时全仓库（含 rxlib-x、daemon、测试、配置、文档、反射、序列化）扫描；公共 API 外部消费者未知，明确破坏性变更。不是为了删行数而删除仍有价值的功能。

| 项目 | 建议 |
|---|---|
| org.rx.core.ForkJoinPoolWrapper | 当前仅 transform -> AsyncTraceAgent.installForkJoin；删除 facade，迁移 TestAgent/ThreadPoolTest 等 |
| Constants.ADVICE_SHARE_FORK_JOIN_FUNC_INDEX、Sys 旧 Function import | 删除旧 ForkJoin bootstrap bridge 残留；Sys.checkAdviceShare/ADVICE_SHARE_TIME_INDEX 仍服务 NtpClock，保留。若改共享数组长度先核对 daemon/TimeAdvice 固定索引与长度 |
| RpcTransportClientPool.ClientLease、UdpLeasePool.BorrowedLease | 通用 Lease 收口后删除重复包装 |
| UdpLeasePool.borrowedLeases、raw borrow/recycle/discard | 使用 ObjectPool 统计与凭证后删除 |
| RpcTransportClientPool.borrowClient/returnClient、NonTransportClientPool | 先迁移非池化共享连接语义与外部接口，再删重复方法或类 |
| ThreadPool.runSerialAsync 内部 reuse 参数 | L2754–2758 已无旧隐式结果传递用途；核实全部引用后删除多余参数/重载，不改公共 runSerial/runSerialAsync |
| Remoting.recycleClientLease 的 pool/sync | 当前未使用，删除 |
| ObjectPool.RETIRE_LEAKED | **保留并恢复强制回收** |
| ObjectPool.doRetire(action) | 保留并用于退休原因诊断（含 leaked）；若将来去冗余应保留等价信息 |
| ThreadPool.Task.runWithTrace/callWithTrace | 现在已委托 AsyncTrace；公共便捷方法是否保留按使用价值判断，不因一行委托机械删除 |
| AsyncTrace / AsyncTraceAdvices / AsyncTraceAgent / AsyncTraceBridge | 保留；不是旧 facade，不改 JDK8 范围 |

## 8. Transport Core 收口：旧 TCP 传输实现删除计划

### 8.1 当前证据与结论

源文件：org/rx/net/transport/TcpClient.java、DefaultTcpClient.java、TcpServer.java、TcpServerEventArgs.java、TcpChannelCodec.java；新版 org/rx/net/transport/core/TransportClient.java、TransportServer.java、TransportSession.java、TransportConfig.java。

固定 SHA 中 DefaultTcpClient 实现 TcpClient、继承 AbstractTcpReconnectClient；TcpServer 内部 ClientImpl 实现 TcpClient。TransportClient 也继承 AbstractTcpReconnectClient，TransportServer 使用 TransportSession 和会话表。代码搜索 `new DefaultTcpClient(` / `new TcpServer(` 均只命中 `TcpTransportTest`；`TestSocks.java` L53 与 `RssTest.java` L57 还有未使用的 `TcpServer` import，须同步清理（实际 RPC 构造仍使用 TcpServerConfig）。未发现生产模块在旧实现之外直接实例化；RPC 已通过 TransportClient/TransportServer，RSS/其他业务继续核对实际引用。GitHub 搜索不能证明全仓库/外部包无使用。

结论：建议删除旧 TCP 私有消息传输实现，统一至 Transport Core；**不是直接替换 wire protocol**。旧 TCP 支持 Object packet、TcpChannelCodec 自定义 pipeline、PingPacket/heartbeat 和旧事件；新版 ByteBuf、有独立握手、session、可选加密/压缩/Adaptive UDP。纯 TCP 场景优先使用现有 `TransportConfig.pureTcpClient(endpoint)` / `TransportConfig.pureTcpServer(port)` 工厂（L90–105），设置 enableAdaptiveUdp=false 保证不新增 UDP socket；按既有安全策略保留认证/加密，不因迁移降级。原始标准 TCP、SOCKS、Shadowsocks、HTTP、SFTP 等协议不得强制套入私有 Transport Core 握手；保留 Netty 原始通道能力。

### 8.2 删除和保留清单

| 类/字段 | 决策 |
|---|---|
| TcpClient | 旧接口；迁移后删除 |
| DefaultTcpClient | 旧实现；迁移后删除 |
| TcpServer | 旧服务端；迁移后删除 |
| TcpServerEventArgs | 旧事件类型；迁移后删除 |
| TcpChannelCodec | 目前仅旧实现及 TcpClientConfig/TcpServerConfig codec 字段使用；核对后删除字段和接口 |
| TcpClientConfig / TcpServerConfig | **保留**；TransportConfig/TransportClient/TransportServer 及 Sockets/RPC/RSS/RRP/Rendezvous 仍使用。仅清理确认旧实现专属配置 |
| AbstractTcpReconnectClient | **保留**；TransportClient 继承 |
| ClientDisconnectedException | 保留，TransportClient 使用 |
| TransportClient / TransportServer / TransportSession / TransportConfig / TransportCoreCarrier | 保留，唯一私有可靠消息流基础 |
| PingPacket / ErrorPacket | FuryRemotingCodecFactory L57–59 注册 ID 3001/3002；先核对真实 wire 使用/持久数据/外部依赖，再评估删除；不重新编号后续 Fury 类型 |
| KcpClient.java / KcpClientConfig.java | 当前为从历史恢复的注释源码；确认无有效定义后删除文件，Git 历史可追溯；不误删 DatagramTransport 或仍使用的 UDP 能力 |
| CipherEncoder / CipherDecoder / CipherCodec / HandshakeMode | 保留，仍有 Sockets/SOCKS/Shadowsocks/Transport Core 引用；不能因 Transport Core 存在即删除标准协议兼容 |

### 8.3 迁移与验收

- 列出全仓库旧接口/构造、event、codec、配置、反射、测试、文档及外部消费者。确认是否需要既有旧 wire 互通；如外部仍依赖旧协议，先迁移对端或单独明确保留理由，不假装兼容。
- 用 TransportClient/TransportServer/TransportSession 改写 TcpTransportTest 的真实能力测试：同步/异步 connect、失败/重连、会话 ready、双向收发、异常/关闭、heartbeat/idle、容量、并发。原 Object 消息需由业务 codec 显式 encode/decode，ByteBuf 所有权/retain/release 清晰；不要为了还原旧 API 再造整套 facade。
- 检查 endpoint map 与 sessionId map 差异、事件签名、同步 send 与异步结果、TCP-only/LocalAddress、协议握手/错误语义。对旧 waitConnectMillis/heartbeatTimeout/codec 等逐字段核查使用，不批量删除所有 TCP 配置。
- 保留 RPC/RSS/RRP/SOCKS 原有合法网络行为、独立数据面绕过策略与认证加密；测试 FAST AES-128-GCM + HMAC-SHA256 的实际启用条件、NONE 的合法边界、TCP-only 零 UDP socket、互通及 ByteBuf 泄漏。不要借清理改变安全配置默认值。
- 运行 TransportCoreTest、TcpTransportTest 迁移用例、RemotingTest、RemotingTransportConfigTest、FuryRemotingCodecTest、RrpRawRelayTest、RendezvousAndPathSelectorTest、SocksProxyServerIntegrationTest、RSS/RRP/Nameserver/DNS 回归。删除旧实现前后对比吞吐、P95/P99、内存和连接数。
- 旧类只在迁移完成、引用为零（允许历史文档保留）、全量 JDK8 编译/测试通过后删除。更新 reference 与架构图。未核实的外部 API/wire 风险必须记录。

## 9. 实施顺序

- [x] Phase 0：全仓库静态引用、实际调用链、初始基准及测试矩阵；外部公共 API/wire 迁移风险记录。
- [x] Phase 1：修复 R5-01/02/05 关键资源及终结问题，不等待收口架构完成。
- [x] Phase 2：ObjectPool 恢复可选泄漏强制回收，统一销毁/deadline/Config/统计；补 generation 并发与初始化测试。
- [x] Phase 3：薄 NetObjectPool 与 RPC/UDP 迁移，去掉重复 Lease/统计/raw 接口；R5-03 有界池管理、R5-04 初始化收口。
- [x] Phase 4：TCP WarmPool 最小原型与 A/B；实测专用一次性队列快 10.5x 且零 per-key 定时器、零每操作分配，决定保留专用 `TcpWarmPool` 并复用 `NetObjectPool.awaitAsync` / `channelDestroyer`。
- [x] Phase 5：Transport Core 旧 TCP/KCP 迁移与清理（删除 7 个旧类），保留共享配置/重连基类/Fury 3001-3002 注册，重写 `TcpTransportTest` 并修复 `TransportClient.onReconnected`。
- [x] Phase 6：ForkJoinPoolWrapper、旧 ForkJoin 共享索引常量及 `runSerialAsync` 无用 `reuse` 参数清理，保留五个便利 API，AsyncTrace JDK8 回归通过。
- [x] Phase 7：完整 JDK8 编译测试、基准对比与 1 vCPU 低堆验收完成，已更新 `docs/reference/*` 与 `.memory/*` ADR；保持在 `master`，未改动 `rss-21`。

每阶段小提交，优先删除已被替代的实现，而非新增多套状态机；若共用能力使代码更复杂、低资源开销更大，保留有明确语义差异的专用模块并说明理由。

## 10. 验收与实测记录（2026-11-29，JDK `1.8.0_504`）

### 10.1 编译与测试矩阵（全部显式 `-DskipTests=false -Dmaven.test.skip=false`）
- **编译**：`rxlib`（486 主源 + 200 测试源）+ `rxlib-x`（35 主源）`test-compile` 全部 `BUILD SUCCESS`。
- **Core / Pool / ThreadPool / AsyncTrace（14 类，非 Agent JVM）**：**199/199 通过**（0 failed, 0 errors, 0 skipped）。
- **独立 Agent JVM**：`CompletableFutureTraceAgentTest` **7/7**、`ForkJoinTraceAgentTest` **4/4**。
- **Network / Transport / RPC / SOCKS / Nameserver / DNS（19 类）**：全部通过（含 `TcpTransportTest` 8、`TransportCoreTest` 10、`TransportCoreCarrierTest` 8、`RemotingTest` 22、`RemotingTransportConfigTest` 4、`FuryRemotingCodecTest` 6、`RpcLeaseAbaAndDualSaturationTest` 3、`FinalizerSaturationV4Test` 1、`NetObjectPoolAndSocksV4Test` 5、`SocksUdpLeasePoolAbaTest` 2、`RssLightweightAndRpcOptimizationTest` 9、`Socks5SessionPoolTest` 6、`Socks5ClientIntegrationTest` 10、`SocksProxyServerIntegrationTest` 39（2 pre-existing skipped）、`RrpRawRelayTest` 5、`RendezvousAndPathSelectorTest` 11、`NameserverImplTest` 19、`DnsServerIntegrationTest` 10、`DnsTcpPortMuxHandlerTest` 4）。

### 10.2 对比基准 `5703699` 与低资源验收
| 指标 | 基线 `5703699` (`-Xms128m -Xmx256m`) | V4 实测 (`-Xms128m -Xmx256m`) | 1 vCPU 低堆 (`-XX:ActiveProcessorCount=1 -Xms64m -Xmx192m`) |
|---|---|---|---|
| `ObjectPool raw` | `2.43M ops/s`, `411.5 ns/op`, `24.0 B/op` | **`2.54M ops/s`, `393.5 ns/op`, `0.0 B/op`** | — |
| `ObjectPool / NetObjectPool lease` | `2.34M ops/s`, `427.5 ns/op`, `80.0 B/op` | **`2.60M ops/s`, `384.9 ns/op`, `19.3 B/op`** | **`2.14M ops/s`, `466.8 ns/op`, `25.5 B/op`** |
| `TransportCore TCP` (264B echo) | `7,498 req/s`, P50=`119.8us`, P95=`216.1us`, P99=`296.1us`, direct=`12,582,912 B` | **`6,888 req/s`, P50=`135.0us`, P95=`218.2us`, P99=`298.8us`, direct=`12,582,912 B`** | **`5,795 req/s`, P50=`162.1us`, P95=`244.7us`, P99=`303.1us`, udpPort=0, direct=`8,388,608 B`** |
| Phase 4 WarmPool A/B (64 keys) | — | **Dedicated**: `20.44M ops/s`, `48.9 ns/op`, `0.0 B/op`, `104,864 B` (0 timers) vs **ObjectPool**: `1.95M ops/s`, `512.6 ns/op`, `224.0 B/op`, `135,160 B` (64 timers) | — |
| 1-vCPU 运行态 | — | — | `heapUsed=12.8 MiB`, `heapCommitted=61.9 MiB`, `gcDelta=12 (67 ms)`, `liveThreads=12`, `globalPool=1`, `netPool=1`, `finalizerDropped=0` |

### 10.3 破坏性变更与未核实边界
- 已移除公共类/方法：`org.rx.net.transport.{TcpClient, DefaultTcpClient, TcpServer, TcpServerEventArgs, TcpChannelCodec, KcpClient, KcpClientConfig}`、`TcpClientConfig`/`TcpServerConfig.codec`、`org.rx.core.ForkJoinPoolWrapper`、`org.rx.net.rpc.NonTransportClientPool`、`RpcTransportClientPool.{ClientLease, borrowClient, returnClient}` 及 `Socks5UpstreamPoolManager.UdpLeasePool.{BorrowedLease, borrowedLeases, borrow, recycle, discard}`。
- 仓外外部消费者调用及旧 TCP wire 互通需求不在本仓静态扫描覆盖范围内，升级前须协同确认；真实生产 1 vCPU / 768 MiB RSS Server 整机长稳压测待独立部署环境验收。
