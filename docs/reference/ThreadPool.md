# ThreadPool 线程池组件（Adaptive ThreadPool V2 精简加固版）

## 1. 核心架构：Global + Net 双动态业务池

`rxlib` V2 移除了旧版静态 `replicas` 多副本 + P2C 随机分发，以及分散在 `TcpServer` / `DefaultTcpClient` / `TransportClient` / `TransportServer` 中的独立静态 RPC 池，统一收口为 **Global + Net 两个默认自适应动态业务线程池**，共享统一的整机/进程线程硬预算（`CpuWatchman.SHARED_BUDGET`）：

| 线程池入口 | 名称 | 默认职责 | 控制保留通道 |
| :--- | :--- | :--- | :--- |
| `Tasks.pool()` / `Tasks.executor()` | `GLOBAL` | 通用业务异步任务、非网络定时回调、事件分发（`EventPublisher`）、GeoIP / 数据库异步刷盘等 | 无（`controlReserve = 0`） |
| `Sockets.scheduler()` / `Sockets.executor()` | `NET` | TCP/Transport/RPC 服务端调用与客户端事件回调、`COMPUTE_ARGS`、SOCKS5/Shadowsocks/UDP/RRP/DNS/Rendezvous/Nameserver 异步任务及网络定时器（`Sockets.setTimeout` / `Sockets.setPriorityTimeout` / `Sockets.schedulePeriod`） | 有（默认 `netControlReserve = 16`，保护 `RunFlag.PRIORITY` 控制任务免受普通流量洪峰阻塞） |

- **I/O 与专属池隔离**：Netty `EventLoop`、`WheelTimer` 单线程时间轮、`HttpServer.ownedBusinessExecutor`、`HttpTunnelClient.clientExecutor`、`ShadowsocksServer.SHARED_CRYPTO_GROUP` 及用户自定义的 `RpcServerConfig.executor` 均保持隔离。
- **共享池防误关闭**：`Tasks.pool()` 与 `Sockets.scheduler()` 标记为 `sharedManaged = true`，外部直接调用 `shutdown()` / `shutdownNow()` 仅打印告警并忽略；`Tasks.executor()` / `Sockets.executor()` 返回非持有包装器（已移除未使用的 `Tasks.shutdown()` / `Tasks.shutdownNow()`）。

---

## 2. 自适应扩缩容模型（CpuWatchman V2）

`CpuWatchman` 使用单一独立守护控制线程（`℞Threads-watchman`，优先级 `NORM_PRIORITY + 1`）配合 `LockSupport.parkNanos` / `unpark` 合并唤醒，取代旧版 800ms 固定轮询：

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
- **真实 Worker 生命周期硬许可证（`BudgetGroup.activePermits`）**：
  - `PoolThreadFactory.newThread()` 创建物理线程前必须获取真实 `workerPermit`（同时约束池硬上限与 `BudgetGroup` 全局硬上限），直至线程 `start()` 失败或 `run()` 真正退出时精确释放一次；已 `shutdown()` 但仍有存活线程的池持续计入总预算，避免关闭过渡期超发 OS 线程。
  - `SHARED_BUDGET` 在总上限 `>= 2` 时为无控制保留通道的 `GLOBAL` 池保底至少 1 个线程许可，防止持续网络洪峰长期饿死 Global。
  - JDK `super.maximumPoolSize` 与 `corePoolSize` 严格同步，禁止绕过 `CpuWatchman` 偷偷派生 Non-Core 线程。
- **慢缩容**：持续无队列积压且无依赖阻塞超过 `shrinkIdleSeconds`（默认 `60s`）后，按步长 `1` 缓慢降低 `normalTarget`，实际线程空闲满 `keepAliveSeconds` 后自然回收。

### 2.3 Managed Blocking 依赖补偿与防死锁
- `ThreadPool.beforeManagedBlock(BlockReason, targetPool)` / `afterManagedBlock(token)` / `managedBlock(...)` 为 rxlib `PoolWorkerThread` 提供零分配受管阻塞登记（非 Worker 线程直接返回 `0` 零开销，嵌套调用仅外层计数一次）。
- **已接入点**：`FutureTaskAdapter` / `PoolCompletableFuture` / `SerialFuture` 的 `get`/`join`（已完成 fast-path 跳过）、`Tasks.await` / `awaitQuietly`、`ResetEventWait.waitOne`、`ObjectPool` 借用等待（`BlockReason.RESOURCE`，不触发依赖补偿）、`DefaultTcpClient.connect`、`TransportClient.awaitReady`、`Remoting.awaitComputedArgs`。
- **精准补偿**：仅当目标池存在可执行积压（`queued > idle + starting`）且存在 `DEPENDENCY` 阻塞（本池或跨池 `incomingDependencyWaiters`）时，在 `compensationMax` 与全局硬预算内立即增加 `compensationTarget`（不受 CPU 水位阻塞）；`BlockReason.RESOURCE` 与锁竞争绝不触发依赖补偿。
- **快速失败**：同 Future 自等待与 `SERIAL` 同 `taskId` 后继自等待直接抛 `IllegalStateException`，不消耗线程预算。

---

## 3. 核心功能特性

### 3.1 工厂方法与隔离语义
- `ThreadPool.adaptive(...)`：自适应动态池（支持指定 `minIdleSize`、`normalMaxPoolSize`、`compensationMax`、`hardMaxPoolSize`、`controlReserve` 及 `BudgetGroup`）。
- `ThreadPool.fixed(name, size, queueCapacity)`：固定容量池，保持固定上限语义，不自动动态扩缩。

### 3.2 多维运行标志 (RunFlag)
| 运行标志 | 功能描述 | 适用场景 |
| :--- | :--- | :--- |
| **`SINGLE`** | **唯一执行**：基于 `taskId`（提交时强制非空校验）互斥，重复提交直接跳过。 | 去重刷新、互斥后台任务。 |
| **`SERIAL`** | **串行分发**：按 `taskId` 使用单一 `SerialChain` 原子队列顺序执行，不阻塞物理线程；支持取消隔离（带 `hasCancelledNodes` 脏标记按需清理，消除 O(N²) 扫描）、完整 `RunFlag` 生命周期、`queue.remove/clear/shutdownNow` 链式失败回收以及瞬时满队列非阻塞 `WheelTimer` 有界接力重试。 | 有序会话消息、单 key 状态机。 |
| **`PRIORITY`** | **高优/控制通道**：提交时立刻通知 `CpuWatchman`；在启用 `controlReserve > 0` 的池（如 Net 池）中准入独立控制保留槽并按 4:1 公平突发上限优先出队；底层 `CONTROL_WAKEUP` 唤醒标记通过 `AtomicBoolean` + Dekker 内存序严格合并至最多 1 个节点，杜绝纯控制洪峰下内部节点堆积与丢唤醒。 | RPC `COMPUTE_ARGS`、高优超时回调与紧急控制。 |
| **`THREAD_TRACE`** | **链路追踪**：跨 `ThreadPool` 与 `WheelTimer` 透传异步 `traceId`。 | 全链路排障。 |

> **V2 精简说明**：已移除 `ThreadPoolQueueOfferMode`（`BLOCK` / `CALLER_RUNS` / `TIMEOUT_REJECT`）、`RunFlag.TRANSFER`、`RunFlag.INHERIT_FAST_THREAD_LOCALS`、`ThreadPool.completionReturnedValue()`、`patchCompletableFutureAsyncPool`（`sun.misc.Unsafe` 全局补丁）、JDK `CompletableFuture.AsynchronousCompletionTask.fn` 私有反射与 `taskMap` 侧表，以及 `MultiTaskFuture` / `runAnyAsync` / `runAllAsync` / `newCompletionService` / `computeThreads` / `fixedWithCompensation`。如需跨线程传递业务上下文或链路结果，请显式传参或使用 `CompletableFuture.thenApplyAsync(..., executor)`。

### 3.3 唯一有界入队语义与自定义 Reject Handler
`ThreadPool.ThreadQueue` 基于 `LinkedTransferQueue + Semaphore`（可选 `ordinarySlots` + `controlQueue` 控制保留通道），采用**唯一内建有界入队策略**：

1. **普通外部生产者**：满队列时发送扩容信号并按 `app.threadPool.queueOfferTimeoutMillis`（默认 **`100` ms**；`0` 表示立即拒绝；负值自动钳位为 `0` 并告警）分片有界等待，超时仍满则触发拒绝路径。
2. **强制非阻塞调用方**（立即拒绝，绝不阻塞等待，且绝不调用自定义 `RejectHandler`）：
   - Netty `EventLoop` 线程
   - `WheelTimer.TimerWorkerThread` 线程
   - 任意 rxlib `PoolWorkerThread`（无论同池还是跨 Global/Net 池）
   - 显式调用 `tryExecute` / `trySubmit` / `tryRunAsync` 或 `Tasks.try*`
3. **可选每池自定义 Reject Handler**：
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
   - 传给 handler 的 `rejectedTask` 经过一次性幂等封装（`ExternalRejectedTask`）：执行时完整驱动原 `Future` / `CompletableFuture` 终结，保留 `SINGLE` 互斥释放与 `THREAD_TRACE` 上下文恢复，至多执行一次，且绝不污染原池的 `activeWorkerCount` / `runningWorkers` 统计。

---

## 4. 关键配置（`rx.yml` -> `app.threadPool`）

```yaml
app:
  threadPool:
    initSize: 0                # <=0 默认按 minIdleSize 起步
    minIdleSize: 1
    maxPoolSize: 1000          # 自定义池默认硬上限
    keepAliveSeconds: 60
    queueCapacity: 0           # <=0 自动计算有界容量
    queueOfferTimeoutMillis: 100  # 默认 100ms 有界等待；0 = 立即拒绝；<0 钳位为 0
    serialQueueCapacity: 4096
    serialQueueHardLimit: 100000
    # Adaptive V2 参数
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

1 vCPU / 768 MiB 基线默认预算：Global（`minIdle=1, normalMax=4, compMax=4, hardMax=8`）+ Net（`minIdle=1, normalMax=8, compMax=8, hardMax=16, queueCap=1024, controlReserve=16`），共享总预算上限 `24`；多核环境按 `effectiveCpuCores` 线性扩展。

---

## 5. 定时任务调度（WheelTimer V2）

`Tasks.timer()` 复用单一 `HashedWheelTimer` 实例，支持按任务路由目标执行器：
- **通用定时**：`Tasks.setTimeout(...)` / `Tasks.schedulePeriod(...)` 路由至 `Tasks.pool()`（Global）。
- **网络定时**：`Sockets.setTimeout(...)` / `Sockets.schedulePeriod(...)` 路由至 `Sockets.scheduler()`（Net）。
- **高优控制定时（`Sockets.setPriorityTimeout` / `WheelTimer.setPriorityTimeout`）**：以 `RunFlag.PRIORITY` 派发至目标池控制保留通道，支持 `Consumer<Throwable> onFinalFailure` 兜底回调；NTP 超时、RPC `COMPUTE_ARGS` 超时、UDP 打洞状态机与 TCP 断线重连均已迁移至此路径，彻底杜绝阻塞同步回调卡死时间轮线程。
- **一次性任务瞬时饱和重试**：遇到目标池瞬时饱和拒绝（非 shutdown）时，执行有界指数退避重试（默认最多 4 次，25ms 起步、上限 200ms、总预算 600ms），耗尽后触发 `onFinalFailure` 并显式失败 Future；若目标池已关闭则立即失败。
- **内部直接超时信号**：`WheelTimer.setDirectTimeout(...)` 已收窄为包内私有（package-private），仅供核心框架内部严格 O(1) 非阻塞信号使用，不再对外暴露。

---

## 6. 监控指标

`DiagnosticMetrics` 开启后，线程池与时间轮输出以下核心指标（按 `pool=<name>` 区分 `GLOBAL` / `NET` / 自定义池）：

| 指标 | 含义 |
| :--- | :--- |
| `rx.thread_pool.core.count` / `size.count` / `largest.count` | 当前 corePoolSize（与 JDK maximumPoolSize 同步）、池大小、历史峰值 |
| `rx.thread_pool.normal_target.count` / `compensation_target.count` | 常规目标线程数 / Managed Blocking 补偿目标线程数 |
| `rx.thread_pool.live.count` / `starting.count` / `active.count` | 存活 / 启动中 / 执行中 Worker 数（受 `BudgetGroup.activePermits` 硬预算约束） |
| `rx.thread_pool.blocked.dependency.count` / `blocked.io.count` / `blocked.resource.count` | 受管阻塞计数（按依赖 / I/O / 资源分类） |
| `rx.thread_pool.worker.cpu_ratio` / `queue.age.millis` | Worker CPU Time EWMA 占比 / 队首等待时长（自动跳过控制唤醒标记） |
| `rx.thread_pool.queue.count` / `queue.control.count` / `queue.capacity` / `queue.remaining` | 总队列深度 / 控制保留通道深度 / 容量 / 剩余槽位 |
| `rx.thread_pool.demand.growth.count` / `compensation.growth.count` / `shrink.count` | 需求扩容 / 依赖补偿扩容 / 空闲缩容累计次数 |
| `rx.thread_pool.worker.start_fail.count` / `managed_block.count` | 线程启动失败（如 OOME）次数 / 受管阻塞进入次数 |
| `rx.thread_pool.task.rejected.count` / `queue.offer.*` / `serial.*` / `single.skip.count` | 拒绝、有界等待耗时、非阻塞/重入绕过、SERIAL 接力重试与容量统计、SINGLE 跳过统计 |
| `rx.thread_pool.resize.count` / `cpu_load.invalid.count` | 扩缩容明细事件（带 `action`/`reason`/`before`/`after`）/ 无效 CPU 采样次数 |
| `rx.wheel_timer.active.count` / `holder.count` / `periodic.count` / `pending.count` / `rejected.count` / `retry.count` | 时间轮活跃数、拒绝数与一次性任务饱和重试次数 |

> **高性能网络运行必看指标**：除上述线程池指标外，生产环境必须同时监控 **JVM 堆外内存（Direct Memory）与 Netty `PooledByteBufAllocator` 指标**（`usedDirectMemory`、`usedHeapMemory`、线程栈 RSS、直接缓冲区池化碎片）、活跃连接数、吞吐量、P99/P999 延迟、EventLoop 调度延迟以及 RPC 过载拒绝率。
