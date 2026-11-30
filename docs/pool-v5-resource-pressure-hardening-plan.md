# V5 Pool 资源感知、自适应容量与生命周期加固计划

- 状态：已实施（JDK 8 编译、41 类单测/集成回归与 10 轮同 JAR A/B 实测通过；真实 Linux 1 vCPU / 768 MiB 整机容器验收与 `rss-21` 合并待独立环境/按需执行）。`ObjectPool` 容量语义以补充计划 [objectpool-v5-dynamic-capacity-plan.md](objectpool-v5-dynamic-capacity-plan.md) 的动态 `capacity` 模型为准。
- Review 基准：master `d890e8538a361a8180ab8dde64914234d28d0cf6`（up core v4）。
- 前置：[V4 ObjectPool / NetObjectPool](objectpool-netobjectpool-v4-refactor-plan.md)、[V3 AsyncTrace](threadpool-objectpool-v3-asynctrace-plan.md)、[ThreadPool ADR](../.memory/thread_and_timer.md)、[ObjectPool ADR](../.memory/memory_and_pool.md)。
- 目标：低成本、按需分配、快扩慢缩、共享资源压力采样；优先消除资源所有权与关闭竞态，不重构已有双业务池架构。
- 环境：master 严格 JDK 8，AsyncTrace Agent 仅 JDK 8；rss-21 按既有规则 merge master。RSS Server 按 1 vCPU / 768 MiB 整机（含 OS）独立验收。普通业务路径优先省内存、低 CPU、低分配、低延迟。
- 本文覆盖 R6 Review 及其后续讨论；Finalizer 的保障范围以本文为准，不再追求 V4 的极端情况下绝对通知交付。

## 1. 最终决策与不变项

| 模块 | 决策 |
|---|---|
| Global / Net ThreadPool | 两个共享动态业务池，保持 CPU + demand 控制，禁止外部 shutdown/shutdownNow |
| ResourceWatchman / ResourcePressure | CpuWatchman 重命名演进为唯一资源采样与控制入口；ResourcePressure 为各 Pool 统一的只读资源压力访问接口及缓存快照，无独立线程或控制器；不兼容旧 Watchman API |
| ObjectPool | 并发需求 + 内存压力，动态目标，保留安全硬上限 |
| NetObjectPool | 薄组合层，复用 ObjectPool；附加 CPU/内存压力、网络创建反馈及可选跨池预算 |
| TCP WarmPool | 保留专用一次性交付队列，复用 NetObjectPool 的网络创建；不强行模拟 Lease |
| Finalizer | 尽量简单；固定有界懒加载基础设施，删除复杂预留机制，不做动态扩容 |
| closeObjectOnLeak / RETIRE_LEAKED | 保留，默认 false，可由业务显式启用；强制退休必须精确 generation CAS |
| AsyncTrace | 保留现有 JDK8 实现；ForkJoin 默认关闭按需启用 |
| runAllAsync / runAnyAsync / MultiTaskFuture / newCompletionService / computeThreads | 五项全部保留 |
| BLOCK / TRANSFER / CALLER_RUNS / completionReturnedValue / INHERIT_FAST_THREAD_LOCALS / Unsafe CF patch | 维持删除 |
| ForkJoinPoolWrapper / 旧 TcpClient、DefaultTcpClient、TcpServer、TcpChannelCodec | 维持删除；保留 Transport Core 与仍使用的 TCP 配置、重连基类、协议能力 |

V4 已完成 NetObjectPool、统一 Lease、Config 初始化、destroyHandler、泄漏强制退休、网络创建超时与取消、旧 TCP 与 ForkJoin facade 删除等主要工作。不新增第三个默认通用业务池、不为 ObjectPool 新增独立控制线程、不把业务协议下沉到 core。

## 2. R6-01：Finalizer 简化（替代原 P0 严格许可证方案）

### 2.1 已有共享池关闭保护

ThreadPool.java L1803–1842：createGlobalPool/createNetPool 均 sharedManaged=true；L3278–3304：公开 shutdown/shutdownNow 对共享池仅限频或记录警告后忽略。Tasks.executor / Sockets.executor 的非所有者包装也不关闭底层池。

保持既有语义即可，不再新建一套 shutdown 机制。用户自行创建的池仍可正常关闭；内部框架关闭方法不暴露给业务。补直接调用、ExecutorService 包装调用及自建池关闭测试。保持全局 JVM 生命周期与框架 shutdown hook 独立。

### 2.2 简化方案

现状 Tasks.java L41–121、L208–352；ThreadPool.java L2764–2820、L2999–3058：FinalizationPermit、activePermits、occupiedSlots、pendingRetries、预留/普通双路径与多次 fallback。预留上限 512 和总队列上限 1024 不等价，NTP、SERIAL、RPC 等可能在 permit=null 时继续接纳。当前不是绝对交付保证，继续加许可证也不能解决任意用户回调永久阻塞。

按用户确认的正常运行场景，取消严格终结容量预留作为常规业务接纳条件：

- 删除 FinalizationPermit、tryReserveFinalization、MAX_RESERVED_PERMITS、activePermits 及仅服务预留的统计；迁移 SerialChain、NtpClient、PeerUdpPuncher、Remoting、AbstractTcpReconnectClient 等持有/释放许可路径。
- 保留固定 0..2 懒加载 daemon 线程、1024 有界队列、30s idle expiry（沿用当前参数作为基准，不扩大容量）。优先使用 JDK 有界队列自身的容量语义，避免重复 slot 计数；若有其他必要计数用途，明确保留理由。
- 统一 handoff：目标池非阻塞提交 -> 另一共享池非阻塞提交 -> Finalizer -> 必要时有限非阻塞重试。优先复用现有 timer retry 能力，避免不同模块嵌套重试；同一个终结任务只有一个所有者、至多一次交付。保留有界 retry backlog、有限次数/截止时间、拒绝指标与限频日志。具体重试次数/间隔用实测确定，不能把有界队列换成无界 timer 任务积压。
- 删除依赖预留的全局常规准入门槛；只在实际拥塞需要保护时快速拒绝/降级，不因 Finalizer 暂时无空闲许可拒绝正常业务。
- 正常数据面和成功路径不创建终结许可证、不增加不必要 CAS。极端失败才进入终结器；不新增第三个默认业务池。

### 2.3 保障边界（必须明确）

不要求所有执行线程永久阻塞时仍保证任意用户通知最终运行。已接纳业务正常完成或有限饱和恢复时，应正常交付结果；极端重试耗尽允许用户通知丢失并显式记录（普通 JDK8 CompletableFuture 可能未完成，调用方必须有独立超时/取消途径，不能宣称其已异常完成）。这不是普通可恢复饱和时静默丢失任务的许可。

- 内部终结与用户通知分离：pending map、连接、资源、SERIAL 链等内部所有权必须清理，不能依赖可能永远不执行的用户 callback。内部清理不能只把 next.node.task 置空而不解除链阻塞；需在安全状态确认后推进或终止未执行后继，绝不让仍执行的同 ID 任务被越过。
- timer/EventLoop 仅允许有界、非阻塞内部状态推进，不执行可能触发同步用户 continuation 的 CompletableFuture.complete/completeExceptionally/cancel，不批量扫描大链或复杂协议操作。大批待终结任务采用有界分批与明确清理责任。
- NTP/RPC/punch/reconnect 的内部超时状态与对外通知独立；保证正常回包、超时、取消、失败之间的原子所有权转移。重试失败应有明确 metric 和限频日志；不得创建无限补救线程。
- 不把普通连接失败、用户自建池正常关闭与所有共享池永久失去进度混为一谈。保留自建池 shutdown 后任务清理、Future 生命周期的既有正确性。
- 测试双池暂时饱和、Finalizer 队列满后恢复、永久阻塞模拟及 retry 耗尽，验证 timer/EventLoop 延迟、内部状态无泄漏、SERIAL 后续链可继续、正常路径无预留开销；对外通知未完成的极端边界单独记录。

## 3. R6-02：网络异步资源创建所有权 [P1]

Socks5Client.java L457–486、Socks5UpstreamPoolManager.java L312–417 的部分连接监听器以 aborted || result.isDone()/combined.isDone() 决定关闭 Channel；isDone 同时包含成功。若握手回调先交付资源、连接监听器后执行，会有误关成功资源的风险。需确定性复现实际 Netty callback 顺序，不将风险描述为已实测故障。

- NetObjectPool.awaitAsync / AsyncResourceOp 统一最小所有权契约：创建中 -> 成功接纳并转移所有权，或取消/失败/超时 -> 销毁未交付资源。正常完成不是取消。生产者以 complete(resource) 的结果确认交付，失败才清理；不能仅依赖 isDone 或 future.cancel。
- 优先复用已有 Future 原子完成语义，只有确有跨 Future/channel 竞态才引入小型状态或共享适配器；不为每次正常借用分配额外状态机。
- abort 必须幂等；明确实际 Channel 关闭责任，避免 NetObjectPool 与生产者重复销毁非幂等资源。握手期直接 close，避免 ProxyHandler 缓冲 EMPTY_BUFFER。调用者成功获得的资源不能被迟到监听器误关。
- 单一 monotonic deadline 覆盖 op.start + connect + handshake + get；检查 awaitAsync 在 deadline 已耗尽但 future 已成功时直接 return 的分支，明确严格 deadline 与成功接纳的线性化，避免接受确定迟到的资源。同步阻塞 callback 无法硬抢占，须在契约中明确。
- RPC、UDP、TCP warm 复用上述契约，协议握手本身保留各自业务实现。
- 测试握手先成功、监听器后执行；cancel/timeout 与成功竞态；异常、关闭、迟到连接；创建与销毁次数，真实 Channel 是否关闭。

## 4. R6-03/04/07：多 key Pool Registry 硬上限和生命周期 [P1]

位置：Socks5UpstreamPoolManager.java L612–685、L725–865、L899–931。

现状 maxUdpPools 默认 64，但 evictUdpPoolsLocked 在全部池活跃时 break，随后仍 new UdpLeasePool/put，突破上限；构造在 udpRegistryLock 内同步预热，可能将慢上游阻塞扩散到其他 key；closeAll/closeEndpoint 与创建发布没有统一线性化。TCP Registry 也需核对竞态。

### 4.1 用户确认的 UDP 上限方案

| 场景 | 行为 |
|---|---|
| 已有同 key 有效池 | 优先复用，不消耗新 key 预算 |
| 未达 maxUdpPools | 预留一个 key slot 后创建 |
| 达上限，有空闲可淘汰池 | 淘汰最久未使用且无借用/在途借用的池，再准入 |
| 达上限，全部活跃或无法安全淘汰 | 返回 null，走现有 initSlowPath 非池化路径 |
| cap 动态降低 | 暂停新 key 接纳，渐进淘汰空闲池；不杀正常 Session |

保持 maxUdpPools 可配置（当前默认 64），严格计算已发布 + 在途创建的 key 数；不能通过动态容量控制突破当前安全上限。非池化 fallback 不等于无限网络连接许可：后续可选共享资源/拨号预算如覆盖该路径，耗尽时按协议快速失败，不递归重试创建。TCP WarmPool key 上限同样核对。

### 4.2 创建、发布、关闭

锁内仅做 map、key 预留、淘汰决定及代次校验，锁外执行工厂/连接/关闭；优先使用延迟异步预热，或 per-key 在途占位，防止同 key 重复创建。不在 EventLoop 等待初始化占位 Future。

closeEndpoint 与 closeAll 使用统一 registry generation/生命周期协议：关闭已发布池，并撤销旧代在途创建资格；创建完成时若 generation 失效立即销毁且释放 slot，不重新发布。区分 closeAll 清空但允许下一代复用的语义与 Disposable 永久 close（拒绝后续创建）。明确 closeEndpoint 后新路由代次准入，不误伤其他 endpoint。淘汰与创建失败、部分初始化、异常均释放预算。维护任务的 start/stop 与空 map/在途发布协调。

优先在 Socks5UpstreamPoolManager 中实现精简共用规则；TCP 与 UDP 的资源所有权仍不同。只有出现其他真正复用场景时才提取 NetObjectPool registry helper，不另造通用多级缓存框架。

测试 cap=1/2/64、所有池活跃、多 key 并发创建、同 key 并发创建、慢握手不持有 registry lock、closeAll/closeEndpoint/永久 close 与创建发布竞态、淘汰失败、动态降低 cap、非池化 fallback、无残留 timer/连接/slot。

## 5. R6-05/06/08：ObjectPool 与 NetObjectPool 边界

### 5.1 非阻塞借用 [P1]

NetObjectPool.awaitAsync 已检查 WheelTimer / Sockets EventLoop，但 borrowLease/borrow 直接委托 ObjectPool，满池时仍可能进入 Condition 等待；仅在 factory 拒绝阻塞是不够的。

- ObjectPool 可提供 tryBorrowLease：只尝试已有空闲资源，不等待 Condition、不创建资源、不触发同步补池；若锁竞争不能保证非阻塞，使用 tryLock 或返回 miss。资源校验/激活 callback 仍可能阻塞，不能把通用 tryBorrowLease 无条件宣称为 EventLoop-safe。仅在明确快速非阻塞 callback 契约时允许 IO 线程直接使用，否则 miss 或转 Net Worker。
- NetObjectPool 对阻塞 borrowLease/borrow 和同步预热/创建入口统一实施线程保护，Netty EventLoop/WheelTimer 不阻塞。必要时用异步业务调用方式，不在 IO 线程做同步等待。
- 普通业务线程允许有限等待；Global/Net Worker 正确标记实际 RESOURCE wait 或已知 DEPENDENCY wait，避免对 EventLoop 直接完成的 Future 误补偿 Net worker。Sockets.isEventLoopThread 目前只识别其管理的 reactor，外部 Netty EventLoop 的支持边界需明确。
- 测试空闲、满池、慢校验、连接创建、锁竞争、外部 EventLoop、WheelTimer、跨池 Managed Blocking。

### 5.2 Idle Timeout [P1]

ObjectPool.java L810–815 构造期将正数 idleTimeout 提升至至少 10s，setter 同步审计。远端 UDP idle hint 可能小于 10s，持续活跃池中的空闲连接仍可能超期。

保留 0 禁用及合法正数值，负数按明确契约拒绝；不擅自提高协议上限。远端 deadline 还应在借用验证路径校验（维护周期不是精确过期保证），按资源最后活跃/归还时间与安全余量确定，不能仅依赖整个 pool 的 idle eviction。最小预热值也不能保护已经无效的连接。测试 1s/5s hint、持续借用其他连接、维护周期较长、配置更新。

### 5.3 泄漏回收与 Lease 可见性 [P2]

保留已恢复的 closeObjectOnLeak（默认 false）、RETIRE_LEAKED、leakedRetiredCount。精确 BORROWED + generation CAS 后销毁，绝不直接放回 idle；长生命周期 UDP Session 默认关闭强制回收。

PoolLease.isReleased 目前只代表句柄自身已释放；get 也可能返回已被强制退休/池关闭的资源。明确句柄状态和资源有效状态的差异，候选 isValid/isRetired 或在 get 增加轻量代次校验；不保证 get 返回后资源永久有效。不要破坏 raw 零分配路径。补强制退休与迟到 recycle/discard、重复归还、关闭竞态及借出计数测试。

## 6. ResourceWatchman 与共享 ResourcePressure

### 6.1 设计原则

**需求决定是否需要资源，系统余量决定是否允许新增资源。** CPU/内存空闲不是预热大量资源的理由。不同资源不能用统一 CPU 公式估算成本。

| Pool | 需求信号 | 主要约束 |
|---|---|---|
| ThreadPool | 任务队列、执行中、Managed Blocking | CPU + 现有线程硬预算；内存仅考虑安全辅助，不改现有算法 |
| ObjectPool | borrowedCount + waitingBorrowers、等待压力、历史并发峰值 | 内存余量、资源创建失败退避、硬上限 |
| NetObjectPool | 同 ObjectPool，连接池等待、创建耗时/失败 | 内存（含 direct/container）、CPU 预热限制、可选连接/拨号预算 |
| TCP WarmPool | 实际 warm hit/miss 与近期需求 | 同网络资源压力、既有跨 key 预算 |
| Finalizer | 不动态扩容 | 固定有界 |

### 6.2 合并采样入口，保留各 Pool 独立容量决策（已确认）

基线 CpuWatchman.java L271–442、L527–575 已有单例、独立控制线程、LockSupport 唤醒、活跃/空闲采样周期、CPU 缓存和采样成本反馈。将 CpuWatchman 重命名并演进为 org.rx.core.ResourceWatchman，复用现有线程、唤醒、CPU 采样及调度机制；不并存两个 Watchman，不新增独立采样线程、线程池、每池 timer 或第三方依赖。ResourcePressure 是面向各 Pool 的统一资源压力读取接口及只读快照，不是另一个控制器。Pool 消费资源指标时通过 ResourcePressure，不直接调用底层采样方法；现有 ThreadPool 与 Watchman 的内部需求唤醒/调度通信不经过快照。

```text
ResourceWatchman（原 CpuWatchman；唯一控制线程）
  ├─ 原 CPU / Worker CPU / ThreadPool BudgetGroup 调度（保持算法）
  └─ CPU / Heap / 容器内存等低频资源采样
       └─ ResourcePressure（共享只读快照）
            ├─ ThreadPool：CPU + 任务需求
            ├─ ObjectPool：内存 + 借用需求
            └─ NetObjectPool / TCP WarmPool：内存 + CPU + 网络反馈
```

- ResourceWatchman 负责资源采样、缓存、有效期、已有 ThreadPool 调度；ThreadPool 的 CPU 预算、扩容公式、Worker CPU 采样、Managed Blocking、即时唤醒等保持原有语义，不借重命名重新实现。
- ObjectPool 仍自行计算 target、执行借还/退休及维护；NetObjectPool 仍负责连接创建反馈和可选共享网络资源预算。Watchman 不注册、不扫描、不持有 ObjectPool / NetObjectPool 实例，不执行网络工厂、销毁或业务回调。
- 通过轻量只读访问器或 volatile 快照发布；按采样周期更新，不在每次控制循环或借还分配新快照。各指标具有独立采样时间和有效性，快速 CPU 采样不刷新旧内存数据的时间戳。普通资源借还不读系统指标。
- ObjectPool 可在未初始化 Global/Net 时使用快照；启动 Watchman 不得强制初始化两个业务池。尚未有样本则 UNKNOWN/fallback；不要因没有 ThreadPool 注册就永久停止内存采样，按真实消费者需求懒启/低频采样即可。
- 用户明确不需要兼容旧方法：直接将 CpuWatchman 及相关旧监控方法迁移至 ResourceWatchman / ResourcePressure，删除旧类、旧方法、旧签名及无用途的包装，不保留 deprecated facade、转发 alias 或双套 API。全仓库迁移调用、内部类、BudgetGroup、测试、配置引用、反射及文档，JDK8 全量编译确认无旧引用；仓外调用者自行迁移，明确记录破坏性变更。既有 CPU 调度算法及仍有实际用途的配置不因重命名而改动；不影响此前明确保留的五个 ThreadPool 便利 API。

### 6.3 独立采样频率与低开销约束

| 指标 | 候选周期 |
|---|---|
| ThreadPool 需求信号 | 原有即时唤醒 |
| CPU 活跃/有压力 | 约 200ms，沿用现有自适应频率 |
| CPU 空闲 | 1–3s，沿用现有空闲配置 |
| JVM Heap | 约 1s |
| Direct Memory | 1–3s |
| 容器内存使用量 | 2–3s |
| 容器内存限制 | 30–60s |
| FD / Socket 数量 | 5–10s，可选 |

周期为待压测建议，不覆盖现有 CPU 采样配置。复用现有控制循环的低频 tick，分别判定各指标是否到期；需求唤醒不触发全量资源采样。优先处理 ThreadPool 扩容信号，内存采样不得拖慢快速扩容。慢文件 I/O 低频、缓存路径、限制工作量；若实测同步 cgroup/系统采样显著阻塞控制线程，降低频率、跳过或利用现有诊断采样/既有执行器异步刷新缓存（单次在途、无堆积、不新增线程），不要牺牲控制响应。

- CPU：复用现有有效 CPU utilization 与采样 epoch；不重复读取 MXBean。
- Heap：Runtime.totalMemory - freeMemory 表示已用 heap；对 maxMemory 的比例与可用增长余量一起看，不能仅看 freeMemory。短时 GC 前峰值不立即触发剧烈缩容。
- 容器：优先可确认的有效 cgroup v1/v2 memory limit/current，考虑父级有限约束、无限/异常值、cache/reclaimable 的解释。低频缓存 cgroup 路径与限制；不每次 borrow 读文件。
- 非容器：可用物理内存作为辅助；宿主总内存不代表容器可用内存。若限制未知，标记未知，不伪造 100% 可用。
- Direct memory / FD：网络层按需要贡献已有 Netty allocator/PlatformDependent 指标及已知连接预算；core 不依赖 Netty 或 net。direct 指标可能只覆盖某些分配，不能当作整个进程 RSS；容器使用量已包含的内存不再相加重复计费。FD 仅在低成本现有指标可用时采样，不在热路径遍历 /proc/self/fd。
- 快照含各指标独立 timestamp、有效性与压力级别；按上表分别采样，滞回/连续样本抑制震荡；旧/失效样本回退原需求算法 + 硬预算，记录状态。内存压力来源与阈值可配置/观测，严禁以不可信样本无限扩容。
- 普通空闲资源 borrow/recycle 不采样、不扫描池、不重复分配压力对象；仅 create reservation、预热、维护及必要 trim 读取缓存。利用既有周期维护，压力严重时优先抑制新建和空闲冗余，不主动 System.gc()。

## 7. ObjectPool 动态容量（需求 + 内存）

现有 ObjectPool.java L1157–1181 使用 borrowedCount + waitingBorrowers 的周期峰值和历史均值，demandFactor=2；实际 borrow 在 maxPoolSize 以下可直接创建（L1609–1618）。已有动态实际容量和预热，不是固定大小池，但 maxPoolSize 是静态安全上限，仅能手工 setMaxPoolSize。

### 7.1 最少的容量状态

保留 minIdleSize（正常压力下的最小预热意图）、maxPoolSize（安全硬上限，现有 setter 保留）、动态 targetSize。不要同时新增动态 max 和 target 两套调度状态，也不取消硬上限。用户配置的 max 不自动覆写；如未来要支持 auto max，必须基于可验证共享预算/资源成本，另行压测及定义语义，而非把固定常量换成不受控值。

候选公式：

```text
D = max(当前 borrowed + waiting, 本周期峰值, 历史平均峰值)
F = demandFactor * pressureScale
desired = min(hardMax, max(normalMinIdleFloor, ceil(D * F)))
```

公式是目标而不是每次借用都创建到 desired。正常压力下保留现有 demandFactor=2.0 的兼容默认，明确 minIdle 是空闲数而非总数；计算总目标时考虑已借出数与空闲预热意图，避免既有 insureMinIdle 绕过内存压力。高压力下 minIdle 允许暂时降级为软预热目标，不关闭已借出的正常资源。

| 压力级别（示意，待压测） | 有效预热策略 | 按需创建 |
|---|---|---|
| 正常（如 <65%） | 原系数 2.0 | 有真实需求且预算允许 |
| 中等（65–80%） | 减少预热至约 1.5 | 有真实需求且预算允许 |
| 高（80–90%） | 约 1.0，不主动多建 | 仅真实等待需求、预算允许 |
| 严重（>=90%） | 暂停预热并优先释放空闲冗余 | 默认限制新建，已有资源可借还；不得误杀在用资源 |

百分比为讨论示例，不是已验证默认；按有效内存预算、GC 行为及压力来源解释。未测单对象实际成本时不使用“空余字节/平均对象大小”伪精确估算。

### 7.2 扩缩容与所有入口一致

- 空闲资源不足且有等待者时，沿用现有按需创建路径快速响应；不必等待下一周期。实际新建受 maxPoolSize、共享预算（若启用）、当前压力、失败退避共同约束，不能仅调整维护 target 而让 reserveSlot/doCreate/doCreateIdle/insureMinIdle 绕过。普通 idle hit 不改变性能。
- 预热批次与并发创建有界，创建失败/耗时异常降低增长速度并退避。不要以“等待者多”无限重试故障 factory。
- 缩容慢：正常负载下降结合已有 idleTimeout 和连续低需求/滞回；严重内存压力可优先清理空闲资源。仅退休空闲资源，不误关借出/验证/创建中的资源；保留独立可选泄漏强制退休策略。
- 原有等待者在容量/预算恢复、资源归还、关闭时获得有界唤醒，避免每次借用全局广播或定时轮询；压力持续时遵守 borrow deadline。
- 监控 current size/idle/borrowed/waiting/target、pressureLevel、扩容抑制原因、创建失败/耗时、空闲退休、borrow P95/P99、预算拒绝。默认不增加每次借用的高基数标签或计时开销。
- 测试低压突然并发、缓慢缩容、内存压力变化与迟滞、未知/过期采样、创建失败、minIdle 不绕过、手动降低 max、嵌套 deadline、泄漏回收，验证 hot path 分配与性能。

## 8. NetObjectPool：网络反馈 + 共享资源预算

NetObjectPool 继续薄组合 ObjectPool，不重复状态机。网络资源包含 Socket、FD、Netty direct buffer、协议上下文与远端容量，成本不能只靠 heap 推断。CPU 高主要压制主动预热/并发拨号，不因 CPU 高而一律拒绝已有连接借用或合法关键按需创建。

- 不将网卡带宽、吞吐或 RTT 单独作为扩容目标：低带宽可能是等待远端，高带宽可能已拥塞。优先利用已有等待者、借出数量、创建耗时与失败率，必要时低频 EWMA/计数反馈；没有等待需求不扩容。
- 按资源类型/业务组可选共享预算（类似 BudgetGroup，但更简单）：例如 UDP Lease 总量、RPC TransportClient 总量、warm ready+in-flight 数及并发拨号数。不同资源不假设等价；按 group 单位计数，不强制统一加权成本。沿用 TCP WarmPool 已有 64 ready / 8 in-flight 基准，UDP/RPC 默认值需实测，避免无依据设定统一上限。
- 当前 UDP 默认每池 max=32、key cap=64，理论池内上限 2048 个资源（不代表实测连接数，且不包含非池化路径）。按需分配共享容量可避免所有 key 同时预热满额；热点池在本地 hardMax 和共享预算内扩容，空闲池释放额度。
- 预算获取在真正新建资源之前，仅创建/销毁路径计数，普通借还不重复获取。覆盖在途创建、已发布、正在销毁（物理连接释放的时点需定义），创建失败/取消/迟到/重复销毁恰好归还一次。不可在开始异步 close 时就宣称 FD 已释放；如果仅限制逻辑池资源数，文档明确与实际 socket 总量的差别。
- 共享预算可选，先最小实现真实需要的 UDP/RPC 分组，若要限制非池化 fallback 必须覆盖其完整生命周期；不能用池 cap 冒充所有连接的安全上限。避免持有全局预算锁等待网络；预算不足遵守 deadline、快速失败或安全降级，限制重试风暴。
- 共享 ResourcePressure 与 budget 分离：压力为软控制/安全闸，预算为明确的计数硬约束；不能因内存看起来空闲绕过硬限制。动态调整预算配置时渐进缩容，不强制关闭在用连接。
- 保留 TCP WarmPool 专用一次性交付队列和共享维护器；复用网络创建/压力判断，不能为了统一而增加每 key timer、每次 Lease 分配。
- NetObjectPool 去掉业务层重复设置默认 Sockets.scheduler（仅保留有意覆盖）；评估收窄 delegate()/raw borrow/recycle，先确认外部依赖；网络内部统一 Lease。RPC 共享连接、SOCKS 路由/Relay Group 不下沉。

## 9. R6-10：TransportCore 性能回退复测 [P2]

仓库 V4 ADR（非本次独立复测）记录单连接 264B 回环：
| 指标 | V3 5703699 | V4 d890e85 |
|---|---:|---:|
| throughput | 7498 req/s | 6888 req/s（约 -8.1%） |
| P50 | 119.8 us | 135.0 us |
| P95 | 216.1 us | 218.2 us |
| P99 | 296.1 us | 298.8 us |
| direct memory | 12 MiB | 12 MiB |

本轮 diff 未修改 DefaultTransportSession、TransportServer、TransportAeadCodec、TransportCoreCarrier、AdaptiveTcpHandler 等主要收发路径；TransportClient 改动主要是 reconnect 标记/握手，AbstractTcpReconnectClient 新增许可在连接/重连路径。初步优先怀疑 JIT/预热、GC、系统调度/CPU 频率、测试条件差异；AsyncTrace 两版均已存在，需核对开关/Agent 状态；Finalizer 与 NetObjectPool 对稳态单连接收发影响预计较小（若 benchmark 实际走 RPC 借还/反复连接则另测）。这些是待验证假设，P95/P99 基本持平不能证明无回退。

- 同机、同 JDK8、相同 JVM 参数、CPU 约束、Trace/Agent 配置、日志、安全/压缩/FEC、payload、TCP-only 配置、连接数与预热时长。先核实 benchmark 计量范围，连接建立与稳态收发分开。
- 交替 A/B 各至少 10 轮，记录吞吐和延迟中位数及离散度、GC/分配、CPU、context switch、direct memory。不能把单轮差异归因到某个类。
- 若稳定回退超过约 5%（调查触发阈值，非已确定 SLA），先 CPU/分配 profiling，定位实际热点再做小改动；不因该数据回滚 TransportCore、改变安全策略或重写算法。
- V4 ADR 的 ObjectPool raw 2.43 -> 2.54M ops/s、24 -> 0 B/op；Lease 2.34 -> 2.60M ops/s、80 -> 19.3 B/op；TCP warm 专用队列 20.44M vs 模拟池 1.95M ops/s 均作为参考基准，不等于真实网络吞吐提升。V5 维持零/低分配方向。

## 10. 实施顺序与验收

- [x] Phase 0：固定 SHA、确认既有 JDK8 tests/benchmarks、补上述竞态的确定性复现；验证共享池 shutdown 保护。
- [x] Phase 1：R6-02 成功/取消所有权、R6-05 非阻塞保护、R6-06 idle hint；解决资源误关闭与超时，不等待新容量算法。
- [x] Phase 2：R6-03/04/07 UDP/TCP registry hard cap、锁外创建、关闭代次与 fallback。
- [x] Phase 3：R6-01 Finalizer 简化及内部状态终结回归；删除预留许可与重复 fallback，不扩大线程/队列。
- [x] Phase 4：CpuWatchman -> ResourceWatchman，保持原 ThreadPool 调度行为；共享 ResourcePressure 只读快照、独立采样频率与 UNKNOWN 回退；ObjectPool 动态准入 `capacity` / 压力感知创建与缩容（按补充计划执行）。补单实例/无新增线程、未初始化共享池、指标独立过期、慢采样与即时扩容延迟回归测试。
- [x] Phase 5：NetObjectPool 可选共享预算（`ResourceBudget`）、网络创建反馈与 warm 压力适配；R6-08/09 Lease 状态语义及低价值重复 API 清理。
- [x] Phase 6（开发机 JDK 8 部分完成；真实 Linux 1 vCPU / 768 MiB 整机容器验收待独立环境执行）：R6-10 TransportCore 10 轮同 JAR 交替 A/B（V4 median `7,870 req/s` vs V5 median `7,687.5 req/s`, `-2.3%`, P95 `194.2 vs 194.6 us`, P99 `252.6 vs 258.6 us`, `0 GC`, direct `12 MiB`，调优 `ResourceWatchman` 空闲唤醒为 `2s`）；JDK 8 41 类 444 passed / 2 skipped / 0 failed；已更新 `docs/reference` 与 `.memory` ADR。其他 JDK Agent 适配不在范围内。

测试重点 ObjectPoolV4HardeningTest、ObjectPoolHardeningTest、ObjectPoolRecycleOwnershipTest、NetObjectPoolAndSocksV4Test、SocksUdpLeasePoolAbaTest、FinalizerSaturationV4Test（按新保障范围改写，不仅删除断言）、RpcLeaseAbaAndDualSaturationTest、AdaptiveThreadPoolV2Test、ThreadPoolTest、ThreadPoolWheelTimerRegressionTest、TransportCoreTest、TcpTransportTest、RemotingTest、NTP/Rendezvous/RSS/SOCKS/DNS 回归；新增压力采样/预算/registry race 测试。AsyncTrace Agent 独立 JVM 验证，保持五项便利 API。

实际 JDK8 编译及测试使用 -DskipTests=false -Dmaven.test.skip=false。性能对比 V4：正常短任务/借还 TPS、分配 bytes/op、P95/P99、资源扩缩容速度、创建失败/退避、真实连接/FD/direct memory、key/timer 数、finalizer retry/exhaustion、CPU/RSS/GC。压力测试覆盖 1 vCPU / 768 MiB 整机，不能用 -Xmx192m 单独代替整机限制。所有新阈值和共享预算默认值先压测，记录实际选型原因。

## 11. 本次边界

基于固定 SHA 静态 Review、源码差异与仓库 ADR。V4 ADR 自报核心 199/199、独立 Agent 7/7 与 4/4、网络回归无失败（2 个既有 skipped）；SNAPSHOT Actions 46265824639 成功，但发布 workflow 跳过测试。本次未独立执行 Java 8 编译、测试、benchmark 或真实容器压测。ResourceWatchman 合并采样入口与 ResourcePressure 统一只读访问接口已确认，旧 Watchman 类及方法不保留兼容层；采样落点、各指标周期、压力阈值、共享预算默认值、tryBorrowLease 具体实现均待验证；Finalizer 简化是用户明确认可的保障范围调整，不代表已解决所有永久 pending 风险。仅修改计划文档。
