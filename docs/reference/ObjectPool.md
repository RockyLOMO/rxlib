# ObjectPool 参考文档

`ObjectPool<T>` 是一个基于并发需求自适应扩缩容和低锁/代次 CAS 状态机设计的对象池组件，专为高性能、高并发场景（如网络连接、昂贵对象复用）设计。它完全兼容项目的高性能模式（Netty 底层网络编程），提供精细的生命周期管理、租约安全保护与严格的内存泄漏观测。

## 1. 核心特性：基于动态准入窗口 `capacity` 的按需扩缩容（V5）

V5 将旧版 `insureTargetSize()` 主动填满预热替换为统一的**动态准入窗口 `capacity` 模型**（`0 <= effectiveMinIdle <= capacity <= maxPoolSize`），由真实借用需求与缓存资源压力共同驱动，避免无需求时预热膨胀或突发风暴一次性冲顶：

### 工作原理
1. **容量与存量分离**：
   - `minIdleSize`（默认 `0`）：正常压力下的空闲预热意图，非绝对存量下限；`HIGH`/`CRITICAL` 内存压力（或网络池 `cpuAwareWarmup` 下的高 CPU 压力）可将有效 `effectiveMinIdle` 临时降至 `0`。
   - `capacity()`（只读，初始为 `minIdleSize`）：允许创建的总准入窗口，**不等于已创建对象数，也不主动填满**。无业务需求时即使 `maxPoolSize=10000` 且内存充裕也保持 `0` 不增长。
   - `maxPoolSize`（默认 `10`）：硬上限，任何控制器绝不自动抬高。字段默认还有 `idleTimeout = 600000` ms、`validationPeriod = 30000` ms（setter 最低夹到 `250` ms）、`demandFactor = 2.0`。V5 构造与 `setMinIdleSize` 严格校验 `maxPoolSize >= 1`、`0 <= minIdleSize <= maxPoolSize`、`idleTimeout >= 0`（移除 10s 强制下限）、`estimatedObjectBytes >= 0` 及有限非负 `demandFactor`，彻底删除旧构造 `Math.max(minIdle, maxPool)` 反向抬高硬上限行为。
   - `estimatedObjectBytes` 对照的是快照里的 `availablePoolBudgetBytes`，不是跨池共享预留。多个池可以同时用同一份余额（R7-01，master `ec80efa1` 仍未改）。共享 `AdmissionBudget` 的在途上限满时，`canAttemptCreateNow()` 只看总量 `remainingAllowance()`，仍可能返回 true 并忙等（R7-02）。修复要求见 [R7 Review](../plan/20261130-pool-r7-review.md)。
2. **单一线性化准入路径 `reserveSlot(boolean forIdleWarmup)`**：
   - `doCreate`、`doCreateIdle`、`insureMinIdle` 与按需借用统一经 `capacityLock` 线性化校验 `totalCount`、`capacity`、`maxPoolSize`、共享缓存 `ResourcePressure.Snapshot`（零热路径 I/O 与分配）、每池并发 `inFlightCreates` 上限（`2..8`）、可选 `estimatedObjectBytes` 与可选 `AdmissionBudget`（仅慢创建/销毁路径计费，热路径空闲命中零额外锁/CAS）。
   - **首次借用即时增长**：`capacity == 0` 时的首个真实 `borrow`/`borrowLease` 立即按需增长至 `>= 1`（微秒级，不等待 30s `validationPeriod`）。
   - **突发合并节流与受控步长**：动态步长 `clamp(1, 8, ceil(max(1, capacity) * 0.5))`（高压力/未知减半），配合 20ms 突发合并窗口防止多线程瞬时将 `capacity` 冲顶 `maxPoolSize`。
3. **慢缩容与资源压力响应**：
   - `validNow()` 结合 `borrowed + max(waiting, pending)` 并发峰值、历史均值及 `ResourcePressure` 在持续低需求（`>= 2` 周期滞回，高压力 1 周期）下缓慢收窄 `capacity` 并淘汰多余空闲对象。
   - `CRITICAL` 内存压力禁止一切新建并逐步收窄 `capacity`，但**绝不阻塞已有空闲对象复用，也绝不误杀在借对象**；压力指标未知/过期（>15s）按保守因子 `0.50` 回退，不视为内存完全空闲。
   - `setMaxPoolSize` 原子夹紧 `minIdleSize` 与 `capacity`：扩容立即唤醒等待者；缩容立即禁止超限新建并淘汰多余空闲，在借对象归还时自然退休。

## 2. 高性能与并发安全设计

*   **代次化原子状态机与发布前元数据可见性 (`AtomicLong stateAndGen`)**：
    内部 `ObjectConf` 使用单 `AtomicLong` 打包 `(generation << 3) | state`（`IDLE`, `BORROWED`, `RETIRED`, `VALIDATING`, `CREATING`, `ACQUIRING`），每次进入 `BORROWED` 自动递增代次 `generation`，从根源上消除跨代次 ABA 问题。
    所有发布为 `IDLE` / `BORROWED` 的迁移均先独占状态（`CREATING` / `VALIDATING` / `ACQUIRING`）并**在发布 CAS 之前写入 `idleSinceTime` / `borrowTime` / `t` / `stateTime`**，通过 happens-before 保证并发扫描器（`validNow()`）绝不读到旧时间戳导致误回收或误报泄漏（零额外分配）。
*   **统一租约接口 `ObjectPool.Lease<T>`（`borrowLease()` / `tryBorrowLease()` / R6-08 状态可见性，V4/V5）**：
    `ObjectPool.Lease<T>` 为公共接口（池化路径返回轻量 `PoolLease<T>` 零额外包装，非池化路径提供 `Lease.unpooled(...)`），支持幂等 `close()` / `recycle()` / `discard()`，并在 V5 新增 **`isValid()`** 与 **`isRetired()`**（无需等调用方释放即可实时感知 `closeObjectOnLeak` 强退或池关闭，零额外字段）。
    V5 新增严格非阻塞 **`tryBorrowLease()`**（经 `idleLock.tryLock()` 仅尝试借出已有空闲对象，无空闲或锁竞争立即返回 `null`，绝不等待 `Condition` 或触发新建，供 I/O 线程在校验/激活非阻塞时安全复用）。
    网络层通过薄组合组件 **`org.rx.net.NetObjectPool<T>`** 统一复用 `ObjectPool`（支持共享 `ResourceBudget`、CPU 感知预热抑制、Netty Direct Memory 采样对接、创建耗时/失败反馈及内部/外部 EventLoop 非阻塞守卫）。裸 `borrow()` / `recycle(T)` 仅保留给低分配同步调用方（不提供跨代次 ABA 保护）。
*   **共享 LIFO 空闲栈 + 零分配 `DeadlineSlot` + 全局静态 `lookupKey`**：
    采用共享 LIFO 双向链表保证热点对象局部性；归还查找键采用全 JVM 共享的 `static final FastThreadLocal<IdentityWrapper<Object>> lookupKey`，归还后立即清零引用；借用截止时间上下文改用零分配可复用 `DeadlineSlot`（替代旧装箱 `FastThreadLocal<Long>`），嵌套 `borrow()` 严格取 `min(parentDeadline, ownDeadline)` 防止内层放大外层超时。
*   **精确所有权、借出线性化、统一销毁与关闭竞态消除**：
    创建阶段先经 `CREATING` 状态通过 `conf.putIfAbsent` 原子注册再执行生命周期回调，配合 `disposing` Dekker 双边检查与 `conf.remove(c.wrapper, c)` 唯一退休所有权，确保每个已创建对象在并发 `close()` 下至多销毁一次且零残留。
    支持显式 `destroyHandler`（默认 `Extends::tryClose`），销毁异常由池捕获并记录，绝不影响 `doRetire` 统计与容量回补；重复实例分支绝不销毁原存活实例。
    `borrowConf()` 在 `validateHandler` 返回后重新校验 `disposing` / `isClosed()` / `conf.get` / 精确 `stateAndGen` 及剩余超时预算，若校验期间发生池关闭、中断或超时，立即安全退休或归还对象，绝不交出已关闭对象或泄漏在借计数。
*   **重复实例保护**：
    若 `createHandler` 误返回已在池中的实例，仅释放预留槽、记录告警与冷却，绝不对原在用/空闲实例执行 `activate`/`validate`/`passivate`/`close`。
*   **原子化 `ObjectPool.Config<T>` 构造与合并有界维护重试（V4）**：
    提供 `ObjectPool.Config<T>` 与 `new ObjectPool<>(Config<T>)`：所有池参数（`minIdleSize`/`maxPoolSize`/`borrowTimeout`/`idleTimeout`/`maxLifetime`/`validationPeriod`/`demandFactor`/`leakDetectionThreshold`/`closeObjectOnLeak`/`destroyHandler`/`maintainExecutor`/`name`/`releaseObserver`）在启动 `insureMinIdle()` 预热与 `Tasks.timer` 周期调度**之前**一次性生效；若初始化阶段发生异常自动回滚取消定时任务并清理已建对象。现有多参构造函数统一委托给 `Config`。
    维护线程在构造时确定（默认 `Tasks.pool()`；`NetObjectPool` 默认 `Sockets.scheduler()`），`triggerMinIdleMaintain()` 使用 `maintainExecutor.tryExecute(...)` 非阻塞提交，瞬时饱和拒绝通过单一合并 `minIdleRetryFuture` 在 `Tasks.timer` 上做有界退避重试（最多 4 次，绝不在时间轮线程创建对象），并在 `close()` 时取消残留重试。

## 3. 完善的生命周期管理

*   **独立语义时间戳**：
    拆分 `createTime`、`idleSinceTime`、`borrowTime` 与 `stateTime`。后台 `validNow()` 健康检查将健康对象放回空闲时**不刷新 `idleSinceTime`**，确保 `validationPeriod < idleTimeout` 时 `idleTimeout` 依然准确生效；`validNow()` 先 CAS 切入 `VALIDATING` 并摘离空闲链后再重判 `maxLifetime`（优先于 `minIdleSize`）与 `idleTimeout`。
*   **统一单调纳秒超时与精确剩余预算契约（V3/V4）**：
    `borrowTimeout` 入口一次性计算 `deadlineNanos`（嵌套借用夹紧至 `min(parentDeadline, ownDeadline)`），`doPollNanos` / `pollSharedIdleNanos` 全程纳秒推进。提供静态助手 `ObjectPool.currentBorrowRemainingMillis()`（`-1L` 未设置、`0L` 已耗尽、`>= 1L` 向上取整剩余毫秒）、`ObjectPool.resolveBorrowTimeout(long defaultTimeoutMillis)`（统一拒绝 `<= 0` 默认值并在预算为 `0L` 时立即抛 `TimeoutException`）与 `ObjectPool.remainingMillis(long deadlineNanos)`。`NetObjectPool.awaitAsync(...)`、`RpcTransportClientPoolImpl` 与 `Socks5UpstreamPoolManager` 均已接入该契约，并在超时/异常时立即中止并关闭迟到完成的底层连接。
*   **内存泄漏观测与可选强制回收 (Leak Detection / `closeObjectOnLeak`)**：
    通过 `leakDetectionThreshold` 设定；扫描采用双读 `stateAndGen` + `borrowTime`，命中时上报 `OBJECT_POOL_LEAK` 指标并按 30s 限频输出告警日志。
    **V4 恢复可选强制回收（默认关闭 `closeObjectOnLeak = false`）**：显式开启 `Config.closeObjectOnLeak(true)` 或 `setCloseObjectOnLeak(true)` 时，`validNow()` 使用精确代次 CAS（`casStateForGen(expectedGen, BORROWED, RETIRED, false)`）**先夺取状态再执行 `doRetire(..., RETIRE_LEAKED)`**，防止误杀已归还并重借的新代次对象，并累加 `leakedRetiredCount()` 与 `rx.object_pool.retired.leaked.count`。
    > **风险提示**：`closeObjectOnLeak = true` 属于破坏性兜底策略，仅适用于短租约且调用方能容忍在借资源被后台关闭的池；对于长生命周期网络会话（如 `Socks5UpstreamPoolManager.UdpLeasePool`）必须保持 `closeObjectOnLeak = false` / `leakDetectionThreshold = 0`。
*   **生命周期回调 (Handlers)**：

```text
borrow 创建路径: create -> putIfAbsent(CREATING) -> activate -> BORROWED -> validate -> 线性化/deadline复查
预热/refill 路径: create -> putIfAbsent(CREATING) -> validate -> passivate -> IDLE
复用借出路径: IDLE -> ACQUIRING(写borrowTime/t) -> BORROWED(CAS, gen++) -> activate -> validate -> 线性化/deadline复查
归还路径: BORROWED -> VALIDATING -> validate -> passivate -> IDLE(写idleSinceTime) (或超容退休)
```

## 4. 可观测性 (Metrics)

`DiagnosticMetrics` 开启后，记录以下核心指标：
*   `rx.object_pool.size.count`：池总大小（含预留创建槽）
*   `rx.object_pool.capacity.count`（兼容同步写入 `rx.object_pool.target.total.count` / `rx.object_pool.target.count`）：当前动态准入窗口 `capacity()`
*   `rx.object_pool.idle.count`：共享空闲数
*   `rx.object_pool.borrowed.count`：精确在借数（与 `BORROWED` 状态严格配对）
*   `rx.object_pool.active.count`：当前活跃数（含 `BORROWED`/`VALIDATING`/`CREATING`/`ACQUIRING`）
*   `rx.object_pool.waiting.count`：等待借用线程数
*   `rx.object_pool.borrow.window.count`：滑动窗口内借用次数
*   `rx.object_pool.peak_demand.count`：本周期并发需求峰值
*   `rx.object_pool.created.count` / `rx.object_pool.retired.count` / `rx.object_pool.retired.leaked.count`：创建、总销毁与泄漏强退次数
*   `rx.object_pool.borrow.timeout.count` / `rx.object_pool.maintain.rejected.count`：借用超时与后台 `minIdle` 提交拒绝次数
*   `rx.object_pool.budget.rejected.count` / `rx.object_pool.pressure.suppressed.count`：V5 共享预算拒绝与资源压力抑制新建/预热次数（对应公开 getter：`capacity()`、`inFlightCreateCount()`、`waitingSize()`、`createdCount()`、`retiredCount()`、`leakedRetiredCount()`、`borrowTimeoutCount()`、`maintainRejectedCount()`、`budgetRejectedCount()`、`pressureSuppressedCount()`）
*   `OBJECT_POOL_LEAK`：泄漏检测命中次数（默认仅观测与限频告警；开启 `closeObjectOnLeak=true` 时同步强退并计 `rx.object_pool.retired.leaked.count`）

可通过 `Config.name(String)` / `setName(String)` 配置池名称，指标 tag 包含 `pool=<identity>`、`handler=<createHandler>` 和可选 `name=<poolName>`。

> **两层分层边界**：`ObjectPool<T>` 位于 `org.rx.core` 保持零网络/Netty 依赖；网络池化请优先使用 `org.rx.net.NetObjectPool<T>`（组合 `ObjectPool`，默认 `Sockets.scheduler()`，内置单截止时间异步建连桥接 `awaitAsync`/`asyncFactory` 与 EventLoop/WheelTimer 阻塞防护）。
> **高性能网络运行必看指标**：在 RPC / SOCKS5 / UDP 租约池化场景下，需将上述对象池指标与 **JVM 堆外内存（Direct Memory）及 Netty `PooledByteBufAllocator` 占用**、活跃连接/Channel 数、借用超时率、`retired.leaked` 计数与 `discard` 销毁速率联动监控，及时定位连接泄漏或底层缓冲区滞留。
