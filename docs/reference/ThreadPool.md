# ThreadPool 线程池组件（Adaptive ThreadPool V5、`ResourceWatchman` 与 JDK 8 AsyncTrace）

## 1. 核心架构：Global + Net 双动态业务池与精简有界离线终结器

`rxlib` 移除了旧版静态 `replicas` 多副本 + P2C 随机分发，以及分散在旧传输类与 `TransportClient` / `TransportServer` 中的独立静态 RPC 池，统一收口为 **Global + Net 两个默认自适应动态业务线程池**，共享统一的整机/进程线程硬预算（`ResourceWatchman.SHARED_BUDGET`）：

| 线程池入口 | 名称 | 默认职责 | 控制保留通道 |
| :--- | :--- | :--- | :--- |
| `Tasks.pool()` / `Tasks.executor()` | `GLOBAL` | 通用业务异步任务、非网络定时回调、事件分发（`EventPublisher`）、GeoIP / 数据库异步刷盘等 | 无（`controlReserve = 0`） |
| `Sockets.scheduler()` / `Sockets.executor()` | `NET` | Transport Core / RPC 服务端调用与客户端事件回调、`COMPUTE_ARGS`、SOCKS5/Shadowsocks/UDP/RRP/DNS/Rendezvous/Nameserver 异步任务、`NetObjectPool` 维护及网络定时器（`Sockets.setTimeout` / `Sockets.setPriorityTimeout` / `Sockets.schedulePeriod`） | 有（默认 `netControlReserve = 16`，保护 `RunFlag.PRIORITY` 控制任务免受普通流量洪峰阻塞） |

- **I/O 与专属池隔离**：Netty `EventLoop`、`WheelTimer` 单线程时间轮、`HttpServer.ownedBusinessExecutor`、`HttpTunnelClient.clientExecutor`、`ShadowsocksServer.SHARED_CRYPTO_GROUP` 及用户自定义的 `RpcServerConfig.executor` 均保持隔离。新增 `WheelTimer.isTimerThread()`、`ThreadPool.isPoolWorkerThread()` 与 `Sockets.isEventLoopThread()` 统一线程角色识别。
- **精简有界离线终结器（V5 R6-01，`Tasks.dispatchCriticalFinalization`，非通用业务池）**：
  - 严格维持固定上限 **`0..2` 懒加载守护线程 / 30s 空闲回收 / `1024` 标准 `LinkedBlockingQueue`**，绝不扩张为第三个业务池。
  - **V5 破坏性精简**：删除高复杂度的 `Tasks.FinalizationPermit`、`tryReserveFinalization()` 与 `isFinalizerSaturated()` 全局接纳拒流闸门（单类业务回调阻塞不应误伤无关业务）。保留内部清理与用户通知分离：`Tasks.dispatchCriticalFinalization(internalCleanup, userDelivery, context)` 立即执行 O(1) 内部状态清理（`AtomicBoolean` 至多一次），仅将用户回调投递至离线终结器；瞬时队列满时通过 `WheelTimer` 执行有界非阻塞重投退避（`MAX_PENDING_RETRIES = 256`、`MAX_RETRY_ATTEMPTS = 10`），**绝不在 `WheelTimer` 线程执行用户同步回调**。
  - 暴露只读观测：`finalizerQueueSize()` / `finalizerPendingRetries()` / `finalizerDroppedCount()` / `finalizerRetriedCount()` / `finalizerExhaustedCount()`。在极端所有终结器与业务线程永久死锁时，系统保证内部状态清理与 `SerialChain`（`advanceSerialChainBoundedOnTimer` 有界 O(1) 推进）绝不永久卡死且时间轮不阻塞，同时明确无法承诺阻塞用户回调自身的最终交付。内部清理不能只把后继 `task` 置空而不解除链阻塞，也不能越过仍在执行的同 `taskId` 任务。极端重试耗尽可以丢失用户通知并记指标，这不是普通可恢复饱和时静默丢任务。
- **共享池防误关闭**：`Tasks.pool()` 与 `Sockets.scheduler()` 标记为 `sharedManaged = true`，外部直接调用 `shutdown()` / `shutdownNow()` 仅打印告警并忽略；`Tasks.executor()` / `Sockets.executor()` 返回非持有包装器。

---

## 2. 自适应扩缩容与统一资源采样模型（`ResourceWatchman` / `ResourcePressure` V5）

V5 将原 `CpuWatchman` **直接重命名演化为 `ResourceWatchman`**（破坏性变更，删除旧类，不保留兼容 facade），在同一单守护控制线程（`℞Threads-watchman`，优先级 `NORM_PRIORITY + 1`）上完整保留原 ThreadPool 自适应 CPU / Worker-EWMA / Managed Blocking / `BudgetGroup` 调度算法，同时通过统一只读接口 **`ResourcePressure`**（`ResourceWatchman.pressure()`）向 `ObjectPool` / `NetObjectPool` / `TcpWarmPool` 发布不可变 volatile 快照 `ResourcePressure.Snapshot`：
- **独立多频低开销采样（不增线程、不触发 Global/Net 初始化）**：CPU（活跃 `200ms` / 空闲 `3000ms`）、JVM Heap（`1s`，首次访问懒采样 ~50ns 零 I/O）、cgroup v1/v2 容器内存（用量 `2.5s` 扣减 `inactive_file` / 限额 `30s`）、Direct Memory（`3s`，经 `ResourceWatchman.registerDirectMemoryProvider` 接入 Netty `PlatformDependent`，保持 `org.rx.core` 零 Netty 依赖）、辅助宿主机物理内存（`5s`）与可选 Unix FD（`10s`），空闲期控制线程休眠对齐 `2s`。当前实现里，存在紧急信号时会跳过 `sampleResourceMetricsIfDue`。这不是已关闭的设计：持续紧急信号可以把内存采样拖过 15s，快照变成 `UNKNOWN`（R7-03，master `ec80efa1` 仍未改）。cgroup 目前只读固定的 `/sys/fs/cgroup` 路径，不一定是进程真实 cgroup（R7-04）。综合 `memorySampleNanos` 取 heap / container / direct 时间戳的最大值，新的 heap 样本可能让更旧的 container 样本仍显示为新鲜（R7-05）。这三项的修复要求在 [R7 Review](../plan/20261130-pool-r7-review.md)，本文件不把它写成已修复。
- **独立时间戳与防抖迟滞**：每个指标族维护独立采样时间戳（CPU `10s` / Memory `15s` 过期），快 CPU 采样绝不掩盖过期内存；升级 `HIGH`/`CRITICAL` 需连续 2 样本确认抑制 GC 前瞬时毛刺，回落带 5% 迟滞；不可用/过期时返回 `Level.UNKNOWN`（保守缩放 `0.50`）。
- **配置防溢出与硬上限保护**：`RxConfig.ThreadPoolConfig.resolveGlobalMaxThreads()`、`ThreadPool.adaptive(...)`、`createGlobalPool()` 与 `createNetPool()` 全面使用 `long` 夹紧防整数溢出，且 `minIdleSize` 绝不反向抬高显式 `maxPoolSize`/`hardMaxPoolSize`。

### 2.1 双级采样与延迟保护
- **空闲低频采样**：无积压/依赖阻塞时按 `idleSamplingMillis`（默认 `3000ms`）采样。
- **积压高频采样**：存在队列积压或依赖等待时按 `activeSamplingMillis`（默认 `200ms`）采样。
- **事件即时唤醒**：队列首次出现积压（`queued > idle + starting`）、队列满载信号或 Worker 进入 `Managed Blocking` 时，通过 O(1) CAS 合并信号直接 `unpark` 控制线程，首次扩容与补偿不等待采样周期或任务完成。
- **慢 OS MXBean 保护**：Phase 0 先执行无须 CPU 指标的 `Managed Blocking` 即时补偿，再采样 OS CPU；若平台 `OperatingSystemMXBean` 调用耗时超过 5ms 预算（如 Windows PDH），动态退避 CPU 采样间隔，紧急唤醒先用缓存 CPU 扩容后再刷新采样。

### 2.2 Worker CPU Time 在线估算、共享预留与真实许可证
- **每 Worker CPU 占比 `R`**：按需采样活跃且非 `Managed Blocking` Worker 的 `ThreadMXBean.getThreadCpuTime(id)` 与有效墙钟增量（排除空闲与受管阻塞时长），经双速 EWMA（稳态 `0.35` / 负载突变 `0.60`）收敛为 `workerCpuRatioEwma`。当池完全空闲（`active == 0`）、`ThreadMXBean` 不可用或历史采样超过陈旧阈值时，自动重置 `R` 与 `ratioConfident`，防止负载类型切换后误用陈旧画像。
- **需求扩容公式**：
  - `H_cpu = effectiveCores * max(0, U_target - U_cpu)`（扣减同一有效 CPU 采样周期内跨池已预留的 `pendingCpuReservation`；无效 CPU `-1` 不提前释放未验证预留，超时后自动过期避免永久冻结）
  - `cpuGrowth = floor(H_cpu / max(R, minWorkerCpuRatio))`
  - `step = min(maxGrowthStep, max(1, ceil(effectiveWorkers * growthFactor)))`
  - `normalGrowth = min(demand, cpuGrowth, step, normalRemaining, poolHardRemaining, globalRemaining)`
- **统一 `+1` 探测与安全护栏**：
  - **迟滞回差**：CPU 达到 `targetCpu` 触发限流，回落 10% 后恢复；整机 CPU `>= 90%` 强制触发整机保护。
  - **锁竞争抑制**：半数以上活跃 Worker 处于 `Thread.State.BLOCKED` 时抑制常规扩容。
  - **受控 `+1` 探测**：CPU/MXBean 不可用或 `R` 尚未收敛时，按 `BudgetGroup` 全局节流并扣减 `pendingCpuReservation` 做保守 `+1` 探测，杜绝多池同周期重复消费 CPU 余量。
- **真实 Worker 生命周期 5 态原子许可协议（`BudgetGroup.activePermits`）**：
  - `PoolWorkerThread` 采用单次不可逆 5 态原子状态机（`ALLOCATED -> STARTING -> STARTED -> EXITED` 与 `ALLOCATED -> RECLAIMED`）：`PoolThreadFactory.newThread()` 构造或注册异常即时回滚许可；`reclaimUnstartedWorkers` 原子回收未启动线程后，若延迟 `start()` 发生，必须重新获取有效许可（预算耗尽则抛 `IllegalThreadStateException` 禁止无证启动 OS 线程）；线程真正退出时精确释放一次；已 `shutdown()` 但仍有存活线程的池持续计入总预算。
  - `SHARED_BUDGET` 在总上限 `>= 2` 时为无控制保留通道的 `GLOBAL` 池保底至少 1 个线程许可——即便 `Tasks.pool()` 尚未懒加载初始化也预留该保底槽，防止启动期网络突发长期饿死 Global。
  - `applyCoreTarget` 在扩容预启动被许可完全拒绝时回滚逻辑 `corePoolSize` 并返回 `false`，释放虚假 CPU 预留待许可恢复后重试。
  - 继承的 `setCorePoolSize`、`setMaximumPoolSize`、`setThreadFactory`、`setRejectedExecutionHandler` 均显式禁用（抛 `UnsupportedOperationException`），杜绝绕过 `ResourceWatchman` 与许可协议。
- **慢缩容**：持续无队列积压且无依赖阻塞超过 `shrinkIdleSeconds`（默认 `60s`）后，按步长 `1` 缓慢降低 `normalTarget`，实际线程空闲满 `keepAliveSeconds` 后自然回收。

### 2.3 Managed Blocking 依赖补偿与防死锁
- `ThreadPool.beforeManagedBlock(BlockReason, targetPool)` / `afterManagedBlock(token)` / `managedBlock(...)` 为 rxlib `PoolWorkerThread` 提供零分配受管阻塞登记（非 Worker 线程直接返回 `0` 零开销，嵌套调用仅外层计数一次）。
- **已接入点**：`FutureTaskAdapter` / `PoolCompletableFuture` / `SerialFuture` 的 `get`/`join`（已完成 fast-path 跳过）、`Tasks.await` / `awaitQuietly`、`ResetEventWait.waitOne`、`ObjectPool` 借用等待（`BlockReason.RESOURCE`，不触发依赖补偿）、`NetObjectPool.awaitAsync`、`TransportClient.awaitReady`、`Remoting.awaitComputedArgs`。
- **精准补偿**：仅当目标池存在可执行积压（`queued > idle + starting`）且存在 `DEPENDENCY` 阻塞（本池或跨池 `incomingDependencyWaiters`）时，在 `compensationMax` 与全局硬预算内立即增加 `compensationTarget`（不受 CPU 水位阻塞）；`BlockReason.RESOURCE` 与锁竞争绝不触发依赖补偿。
- **快速失败**：同 Future 自等待与 `SERIAL` 同 `taskId` 后继自等待直接抛 `IllegalStateException`，不消耗线程预算。

---

## 3. 核心功能特性

### 3.1 工厂方法与便利 API
- `ThreadPool.adaptive(...)`：自适应动态池（支持指定 `minIdleSize`、`normalMaxPoolSize`、`compensationMax`、`hardMaxPoolSize`、`controlReserve` 及 `BudgetGroup`）。
- `ThreadPool.fixed(name, size, queueCapacity)`：固定容量池，保持固定上限语义，不自动动态扩缩。
- **批量聚合与容量估算便利 API（V3 恢复保留）**：
  - `runAllAsync(Iterable<Func<T>>)` / `runAnyAsync(Iterable<Func<T>>)` 返回 `MultiTaskFuture<T, TS>`（暴露 `getFuture()` 与 `getSubFutures()`）：子任务通过当前池 `submitAsyncTask` 派发，底层使用 JDK 8 原生 `CompletableFuture.allOf` / `anyOf` 并通过非阻塞回调桥接到带正确 `targetPool` 的 `PoolCompletableFuture`，**Worker 内同步等待聚合 Future 自动触发 `Managed Blocking` 防饥饿**；空集合立即以 `null` 完成（规避 JDK 8 `anyOf(empty)` 永不完成问题），部分提交拒绝时自动取消已入队子 Future，聚合 Future `cancel(...)` 级联取消未完成子 Future，异常自动解包一层 `CompletionException`。`runAnyAsync` 遵循 JDK `anyOf` 首次完成语义（不等于首次成功）。
  - `newCompletionService()`：返回 `new ExecutorCompletionService<>(this)` 轻量包装；注意其 `take()` / `poll(timeout)` **不会自动触发 Managed Blocking**，若在池 Worker 内等待需显式包裹 `ThreadPool.managedBlock(BlockReason.DEPENDENCY, pool, () -> cs.take())`。
  - `ThreadPool.computeThreads(double cpuUtilization, long waitTime, long cpuTime)`：独立离线容量估算工具（不参与 `ResourceWatchman` 在线控制），公式 `max(CPU_THREADS, floor(CPU_THREADS * cpuUtilization * (1 + waitTime / cpuTime)))`；严格校验有限 `cpuUtilization ∈ [0, 1]`、`waitTime >= 0`、`cpuTime > 0`（非法参数经 `Extends.require` 抛 `ApplicationException`），溢出时安全夹紧至 `Integer.MAX_VALUE`。

### 3.2 多维运行标志 (RunFlag)
| 运行标志 | 功能描述 | 适用场景 |
| :--- | :--- | :--- |
| **`SINGLE`** | **唯一执行**：基于 `taskId`（提交时强制非空校验）互斥，重复提交直接跳过。 | 去重刷新、互斥后台任务。 |
| **`SERIAL`** | **串行分发**：按 `taskId` 使用单一 `SerialChain` 原子队列顺序执行，不阻塞物理线程；支持取消隔离（带 `hasCancelledNodes` 脏标记按需清理，消除 O(N²) 扫描）、完整 `RunFlag` 生命周期、`queue.remove/clear/shutdownNow` 链式失败回收（含正在时间轮重试中的队首）、以及瞬时满队列非阻塞 `WheelTimer` 有界接力重试；重试耗尽或池关闭时均离线终结用户回调，绝不阻塞时间轮或拖住后续串行节点。 | 有序会话消息、单 key 状态机。 |
| **`PRIORITY`** | **高优/控制通道**：提交时立刻通知 `ResourceWatchman`；在启用 `controlReserve > 0` 的池（如 Net 池）中准入独立控制保留槽并按 4:1 公平突发上限优先出队；底层 `CONTROL_WAKEUP` 唤醒标记通过 `AtomicBoolean` + Dekker 内存序严格合并至最多 1 个节点，杜绝纯控制洪峰下内部节点堆积与丢唤醒。 | RPC `COMPUTE_ARGS`、高优超时回调与紧急控制。 |
| **`THREAD_TRACE`** | **链路追踪**：经统一 `AsyncTrace` 核心跨 `ThreadPool`、`WheelTimer` 及 JDK 8 透明 Trace Agent 透传异步 `traceId`。 | 全链路排障。 |

> **V2/V3/V4 精简边界说明**：保持删除 `ThreadPoolQueueOfferMode`、`RunFlag.TRANSFER`、`RunFlag.INHERIT_FAST_THREAD_LOCALS`、`ThreadPool.completionReturnedValue()`、`patchCompletableFutureAsyncPool`、JDK `AsynchronousCompletionTask.fn` 反射与 `taskMap` 侧表以及 `fixedWithCompensation`；V4 进一步删除旧 facade `org.rx.core.ForkJoinPoolWrapper`（统一改用 `AsyncTraceAgent.installForkJoin()`）、`Constants.ADVICE_SHARE_FORK_JOIN_FUNC_INDEX` 与内部无效的 `runSerialAsync(..., boolean reuse)` 重载（公共 `runSerial`/`runSerialAsync` 签名及 5 项便利 API 全部保留）。原生 `CompletableFuture` 与 `parallelStream` 跨线程 Trace 透传由统一 `AsyncTrace` 与 JDK 8 ByteBuddy Agent 解决，绝不篡改默认执行器。

### 3.3 唯一有界入队语义、队列丢弃终结与自定义 Reject Handler
`ThreadPool.ThreadQueue` 基于 `LinkedTransferQueue + Semaphore`（可选 `ordinarySlots` + `controlQueue` 控制保留通道），采用**唯一内建有界入队策略**：

1. **普通外部生产者**：满队列时发送扩容信号并按 `app.threadPool.queueOfferTimeoutMillis`（默认 **`100` ms**；`0` 表示立即拒绝；负值自动钳位为 `0` 并告警）分片有界等待，超时仍满则触发拒绝路径。
2. **强制非阻塞调用方**（立即拒绝，绝不阻塞等待，且绝不调用自定义 `RejectHandler`）：
   - Netty `EventLoop` 线程
   - `WheelTimer.TimerWorkerThread` 线程
   - 任意 rxlib `PoolWorkerThread`（无论同池还是跨 Global/Net 池）
   - 显式调用 `tryExecute` / `trySubmit` / `tryRunAsync` 或 `Tasks.try*`
3. **队列真实丢弃与 `shutdownNow` Future 终结**：
   - `ThreadQueue.remove`、`clear` 与 `shutdownNow` 在锁外显式终结被丢弃的普通 `AsyncTaskRunnable`、`FutureTaskAdapter` 与 `SerialRunnable`（含 `SerialChain` 正在重试的节点），杜绝框架返回的 `Future` / `CompletableFuture` 永久 pending；`drainTo` 仅转移任务不误取消，`shutdownNow` 仍按 JDK 契约返回未执行任务列表。
4. **可选每池自定义 Reject Handler**：
   ```java
   pool.setRejectHandler((ThreadPool p, Runnable rejectedTask) -> {
       // 返回 true 表示已安全接管（例如转交备用降级执行器或落盘重试）；
       // 返回 false 或未设置（默认 null）时，原提交立即抛出 RejectedExecutionException。
       fallbackExecutor.execute(rejectedTask);
       return true;
   });
   ```
   **安全契约**：
   - 仅在普通外部生产者因**容量满载超时**被拒且池仍在运行、调用线程未中断、未处于重入 `RejectHandler` 内、且任务非 `SERIAL` 时触发。
   - `shutdown` / 中断 / `Worker` / `EventLoop` / `WheelTimer` / `try*` / `SERIAL` **一律不触发**，直接按既有拒绝语义快速失败。
   - 交出前自动剥离 `PoolCompletableFuture` / `FutureTaskAdapter` 的 `targetPool`（`detachTargetPool()`），防止外部接管后原池发生错误 `Managed Blocking` 补偿；`ExternalRejectedTask` 保证原 Future 终结、保留 `SINGLE` 与 `AsyncTrace` 上下文恢复、至多执行一次（即使错误实现的 handler 执行后返回 `false` 也不会二次运行）。

---

## 4. 统一 AsyncTrace 与 JDK 8 透明链路追踪 Agent

### 4.1 统一上下文核心（`org.rx.core.AsyncTrace`，无 Agent 依赖）
- 取代旧 `ThreadPool` 内散落的 `CTX_TRACE_ID` 逻辑，统一服务 `ThreadPool`、`WheelTimer` 与字节码 Agent：
  - **零分配空读与单层直存**：无 Trace 时直接返回 `null`（不创建集合）；单层 Trace 直接保存不可变 `String`，嵌套时才升格 `ArrayDeque`；子线程继承只读快照 `Tuple(top, 0)`，杜绝父子共享可变栈。
  - **精确上下文与 MDC 恢复**：`attach(captured)` / `restore(scope)` 在 `finally` 中严格恢复执行线程原有的完整栈与 `ThreadPool.onTraceIdChanged`（MDC）状态，而非无条件 `clearTrace()`；修复旧 `endTrace()` 通知 MDC 时误传已弹出 `tid` 的缺陷；同 `traceId` 快速路径返回 `Scope.NOOP` 零分配。
  - **无 Trace 严格隔离**：明确区分“未捕获 Trace (`null`)”与“无需传播”——无 Trace 注册的回调若由带 Trace 的线程同步完成，执行期可见 `null`（不错误继承完成者 Trace），退出后精确恢复完成者 Trace。

### 4.2 JDK 8 ByteBuddy 透明 Agent（`org.rx.core.AsyncTraceAgent`）
- **仅面向 JDK 8**：通过 `Instrumentation.appendToBootstrapClassLoaderSearch` 将零外部依赖的 `org.rx.core.trace.AsyncTraceBridge` 注入 Bootstrap ClassLoader，隔离应用与 JDK 类加载器，绝不污染 `System.getProperties()`，亦不篡改 `CompletableFuture.asyncPool` / `ForkJoinPool.commonPool` 或用户指定执行器。
- **CompletableFuture Agent（默认随 Trace 自动启用：`app.trace.asyncPropagation: true`）**：
  - 精准插桩 JDK 8 全部 15 个内部 `*Stage` 汇流方法（覆盖全部 43 个 public/`CompletionStage` 重载），在回调注册边界包装用户函数接口并附带防重复标记 `TracedCallback`；保持 `null` 参数 `NullPointerException`、异常、取消、顺序与执行器语义 100% 不变。
- **ForkJoin / `parallelStream` Agent（默认按需开启：`app.trace.forkJoinAsyncPropagation: false`）**：
  - 精准插桩 JDK 8 `ForkJoinPool.externalPush` 与 `ForkJoinTask.{fork, doExec, reinitialize, cancel}`（5 个方法），使用 16 分片弱身份表（`StripedWeakIdentityMap`）并在 `doExec()` 入口原子弹出（`removeAndGet`），保持 `ForkJoinTask` 原对象身份不变（删除旧 `ForkJoinTask.adapt` 替换），`CountedCompleter` / `parallelStream` 执行完即刻零残留，彻底解决与 `LoggingAgent`（`Sys.transformedFlags` bit=2）的标志位冲突（CF 用 bit=4，ForkJoin 用 bit=8）。
- **可控部署与优雅降级**：支持运行期随 `RWebConfig.enableTrace(...)` / `RxConfig` 动态 attach，亦支持 JVM 启动参数 `-javaagent:rxlib-<ver>.jar[=cf|forkjoin|all]`；安装前验证 JDK 8 与方法匹配数（CF=15、FJ=5），失败时自动降级回 rxlib 原生 `ThreadPool`/`WheelTimer` 传播并记录 `last*Error()`，绝不阻断业务启动。

---

## 5. 关键配置（`rx.yml` -> `app.threadPool` & `app.trace`）

```yaml
app:
  trace:
    asyncPropagation: true           # JDK 8 CompletableFuture 透明异步 Trace（随 traceName/enableTrace 启用）
    forkJoinAsyncPropagation: false  # JDK 8 ForkJoinPool / parallelStream 透明异步 Trace（按需开启）
  threadPool:
    initSize: 0                # <=0 默认按 minIdleSize 起步
    minIdleSize: 1
    maxPoolSize: 1000          # 自定义池默认硬上限
    keepAliveSeconds: 60
    queueCapacity: 0           # <=0 自动计算有界容量
    queueOfferTimeoutMillis: 100  # 默认 100ms 有界等待；0 = 立即拒绝；<0 钳位为 0
    serialQueueCapacity: 4096
    serialQueueHardLimit: 100000
    # Adaptive V2/V3 参数
    targetCpu: 70
    growthFactor: 0.5
    maxGrowthStep: 8
    minWorkerCpuRatio: 0.01
    activeSamplingMillis: 200
    idleSamplingMillis: 3000
    shrinkIdleSeconds: 60
    resizeCooldownMillis: 200
    managedBlocking: true
    effectiveCpuCores: 0       # <=0 自动取 CPU 核数
    globalMaxThreads: 0        # <=0 自动取 max(24, C * 24)
    globalNormalMax: 0         # <=0 自动取 max(4, C * 4)
    globalCompensationMax: 0   # <=0 自动取 max(4, C * 4)
    netNormalMax: 0            # <=0 自动取 max(8, C * 8)
    netCompensationMax: 0      # <=0 自动取 max(8, C * 8)
    netQueueCapacity: 0        # <=0 自动取 max(1024, C * 256)
    netControlReserve: 16
```

1 vCPU / 768 MiB 基线默认预算：Global（`minIdle=1, normalMax=4, compMax=4, hardMax=8`）+ Net（`minIdle=1, normalMax=8, compMax=8, hardMax=16, queueCap=1024, controlReserve=16`），共享总预算上限 `24`；多核环境按 `effectiveCpuCores` 线性扩展。`maxPoolSize` 默认 `1000`，只在它小于上面算出的 `hardMax` 时才把 Global/Net 的硬上限压下来；1 核时 `8` 和 `16` 都小于 `1000`，这项不生效。

---

## 6. 定时任务调度（WheelTimer V2/V3）

`Tasks.timer()` 复用单一 `HashedWheelTimer` 实例，支持按任务路由目标执行器：
- **通用定时**：`Tasks.setTimeout(...)` / `Tasks.schedulePeriod(...)` 路由至 `Tasks.pool()`（Global）。
- **网络定时**：`Sockets.setTimeout(...)` / `Sockets.schedulePeriod(...)` 路由至 `Sockets.scheduler()`（Net）。
- **高优控制定时（`Sockets.setPriorityTimeout` / `WheelTimer.setPriorityTimeout`）**：以 `RunFlag.PRIORITY` 派发至目标池控制保留通道，支持 `Consumer<Throwable> onFinalFailure` 兜底回调；NTP 超时、RPC `COMPUTE_ARGS` 超时、UDP 打洞状态机与 TCP 断线重连均已迁移至此路径，并在饱和耗尽时将内部 O(1) 清理与用户回调终结分离（直投有界离线终结器 `Tasks.dispatchFinalization`），彻底杜绝阻塞同步回调卡死时间轮线程或被 Global 满队列饿死。
- **一次性任务瞬时饱和重试**：遇到目标池瞬时饱和拒绝（非 shutdown）时，执行有界指数退避重试（默认最多 4 次，25ms 起步、上限 200ms、总预算 600ms），耗尽后触发 `onFinalFailure` 并显式失败 Future；若目标池已关闭则立即失败。
- **内部直接超时信号**：`WheelTimer.setDirectTimeout(...)` 保持包内私有（package-private），仅供核心框架内部严格 O(1) 非阻塞信号使用。

---

## 7. 监控指标

`DiagnosticMetrics` 开启后，线程池与时间轮输出以下核心指标（按 `pool=<name>` 区分 `GLOBAL` / `NET` / 自定义池）：

| 指标 | 含义 |
| :--- | :--- |
| `rx.thread_pool.core.count` / `size.count` / `largest.count` | 当前 corePoolSize（与 JDK maximumPoolSize 同步）、池大小、历史峰值 |
| `rx.thread_pool.normal_target.count` / `compensation_target.count` | 常规目标线程数 / Managed Blocking 补偿目标线程数 |
| `rx.thread_pool.live.count` / `starting.count` / `active.count` | 存活 / 启动中 / 执行中 Worker 数（受 `BudgetGroup.activePermits` 5 态硬预算约束） |
| `rx.thread_pool.blocked.dependency.count` / `blocked.io.count` / `blocked.resource.count` | 受管阻塞计数（按依赖 / I/O / 资源分类） |
| `rx.thread_pool.worker.cpu_ratio` / `queue.age.millis` | Worker CPU Time EWMA 占比 / 队首等待时长（自动跳过控制唤醒标记） |
| `rx.thread_pool.queue.count` / `queue.control.count` / `queue.capacity` / `queue.remaining` | 总队列深度 / 控制保留通道深度 / 容量 / 剩余槽位 |
| `rx.thread_pool.demand.growth.count` / `compensation.growth.count` / `shrink.count` | 需求扩容 / 依赖补偿扩容 / 空闲缩容累计次数 |
| `rx.thread_pool.worker.start_fail.count` / `managed_block.count` | 线程启动失败（如 OOME / 许可回收重试失败）次数 / 受管阻塞进入次数 |
| `rx.thread_pool.finalizer.dropped.count` | 有界离线终结器（`Tasks.dispatchFinalization`）满载丢弃计数（正常应为 `0`） |
| `rx.thread_pool.task.rejected.count` / `queue.offer.*` / `serial.*` / `single.skip.count` | 拒绝、有界等待耗时、非阻塞/重入绕过、SERIAL 接力重试与容量统计、SINGLE 跳过统计 |
| `rx.thread_pool.resize.count` / `cpu_load.invalid.count` | 扩缩容明细事件（带 `action`/`reason`/`before`/`after`）/ 无效 CPU 采样次数 |
| `rx.wheel_timer.active.count` / `holder.count` / `periodic.count` / `pending.count` / `rejected.count` / `retry.count` | 时间轮活跃数、拒绝数与一次性任务饱和重试次数 |

> **高性能网络运行必看指标**：除上述线程池指标外，生产环境必须同时监控 **JVM 堆外内存（Direct Memory）与 Netty `PooledByteBufAllocator` 指标**（`usedDirectMemory`、`usedHeapMemory`、线程栈 RSS、直接缓冲区池化碎片）、活跃连接数、吞吐量、P99/P999 延迟、EventLoop 调度延迟、有界离线终结器丢弃率以及 RPC 过载拒绝率。
