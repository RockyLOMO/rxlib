# ObjectPool 参考文档

`ObjectPool<T>` 是一个基于并发需求自适应扩缩容和低锁/代次 CAS 状态机设计的对象池组件，专为高性能、高并发场景（如网络连接、昂贵对象复用）设计。它完全兼容项目的高性能模式（Netty 底层网络编程），提供精细的生命周期管理、租约安全保护与严格的内存泄漏观测。

## 1. 核心特性：基于并发需求峰值的自适应扩缩容 (Adaptive Refill)

`ObjectPool` 根据真实的**在借并发数 + 等待借用数（`borrowed + waiting`）**动态计算并调节池总容量目标，既能在高并发突发时快速预热，又能避免低并发高频串行借还导致的对象池过度膨胀。

### 工作原理
1. **滑动窗口并发峰值采样**：每次进入 `BORROWED` 或加入等待队列时，无锁更新本周期的并发峰值 `periodPeakDemand`。后台周期巡检 `validNow()`（由 `validationPeriod` 控制）将峰值写入大小为 12 (`SAMPLE_COUNT`) 的环形缓冲区 `peakDemandSamples`（同时保留 `borrowSamples` 用于借用次数监控）。
2. **快扩慢缩目标容量**：
   - `effectiveDemand = max(peakInPeriod, avgPeakDemand)`
   - 有并发活动时（`peakInPeriod > 0`）按 `ceil(effectiveDemand * demandFactor)` 快速预热；无并发活动回落期按 `floor(effectiveDemand * demandFactor)` 平滑收缩；结果夹紧在 `[minIdleSize, maxPoolSize]`。
   - `demandFactor` 默认值为 `2.0`，设为 `0` 可关闭自适应预热（仅维持 `minIdleSize`）。
3. **动态容量的即时响应**：
   - `setMaxPoolSize` 扩容会立即唤醒等待中的 `borrow()` 线程并按需补充 `minIdleSize`；
   - `setMaxPoolSize` 缩容会立即淘汰多余空闲对象，且正在借用中的超额对象在 `recycle()` 归还时自然退休退出。

## 2. 高性能与并发安全设计

*   **代次化原子状态机与发布前元数据可见性 (`AtomicLong stateAndGen`)**：
    内部 `ObjectConf` 使用单 `AtomicLong` 打包 `(generation << 3) | state`（`IDLE`, `BORROWED`, `RETIRED`, `VALIDATING`, `CREATING`, `ACQUIRING`），每次进入 `BORROWED` 自动递增代次 `generation`，从根源上消除跨代次 ABA 问题。
    所有发布为 `IDLE` / `BORROWED` 的迁移均先独占状态（`CREATING` / `VALIDATING` / `ACQUIRING`）并**在发布 CAS 之前写入 `idleSinceTime` / `borrowTime` / `t` / `stateTime`**，通过 happens-before 保证并发扫描器（`validNow()`）绝不读到旧时间戳导致误回收或误报泄漏（零额外分配）。
*   **统一租约接口 `ObjectPool.Lease<T>` (`borrowLease()`) 与两层收口（V4）**：
    `ObjectPool.Lease<T>` 为公共接口（池化路径返回轻量 `PoolLease<T>` 零额外包装，非池化共享连接路径提供 `ObjectPool.Lease.unpooled(T, Consumer<T>)`），支持幂等 `close()` / `recycle()` / `discard()` 与跨线程安全归还，旧代次句柄的延迟归还或关闭不会破坏新借用者。`Config` 支持可选 `releaseObserver`（归还/丢弃终结通知，仅做轻量计数/活跃时间戳更新）。
    网络层通过薄组合组件 **`org.rx.net.NetObjectPool<T>`** 统一复用 `ObjectPool`：`RpcTransportClientPool`（直接暴露 `ObjectPool.Lease<TransportClient> borrowLease()`，删除 `ClientLease`、`NonTransportClientPool` 及旧裸接口）与 `Socks5UpstreamPoolManager.UdpLeasePool`（直接暴露 `ObjectPool.Lease<Socks5UdpLease> borrowLease()`，删除 `BorrowedLease`、`borrowedLeases` 及旧裸接口）彻底消除重复封装，实现跨代次 ABA 免疫。裸 `borrow()` / `recycle(T)` 仅保留给低分配同步调用方（不提供跨代次 ABA 保护）。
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
*   `rx.object_pool.size.count`：池总大小
*   `rx.object_pool.idle.count`：共享空闲数
*   `rx.object_pool.borrowed.count`：精确在借数（与 `BORROWED` 状态严格配对）
*   `rx.object_pool.active.count`：当前活跃数（含 `BORROWED`/`VALIDATING`/`CREATING`/`ACQUIRING`）
*   `rx.object_pool.waiting.count`：等待借用线程数
*   `rx.object_pool.borrow.window.count`：滑动窗口内借用次数
*   `rx.object_pool.peak_demand.count`：本周期并发需求峰值
*   `rx.object_pool.target.total.count`（兼容保留 `rx.object_pool.target.count`）：动态目标总容量
*   `rx.object_pool.created.count` / `rx.object_pool.retired.count` / `rx.object_pool.retired.leaked.count`：创建、总销毁与泄漏强退次数（对应公开 getter：`waitingSize()`、`createdCount()`、`retiredCount()`、`leakedRetiredCount()`、`borrowTimeoutCount()`、`maintainRejectedCount()`）
*   `rx.object_pool.borrow.timeout.count`：借用超时次数
*   `rx.object_pool.maintain.rejected.count`：后台 `minIdle` 维护非阻塞提交拒绝次数
*   `OBJECT_POOL_LEAK`：泄漏检测命中次数（默认仅观测与限频告警；开启 `closeObjectOnLeak=true` 时同步强退并计 `rx.object_pool.retired.leaked.count`）

可通过 `Config.name(String)` / `setName(String)` 配置池名称，指标 tag 包含 `pool=<identity>`、`handler=<createHandler>` 和可选 `name=<poolName>`。

> **两层分层边界**：`ObjectPool<T>` 位于 `org.rx.core` 保持零网络/Netty 依赖；网络池化请优先使用 `org.rx.net.NetObjectPool<T>`（组合 `ObjectPool`，默认 `Sockets.scheduler()`，内置单截止时间异步建连桥接 `awaitAsync`/`asyncFactory` 与 EventLoop/WheelTimer 阻塞防护）。
> **高性能网络运行必看指标**：在 RPC / SOCKS5 / UDP 租约池化场景下，需将上述对象池指标与 **JVM 堆外内存（Direct Memory）及 Netty `PooledByteBufAllocator` 占用**、活跃连接/Channel 数、借用超时率、`retired.leaked` 计数与 `discard` 销毁速率联动监控，及时定位连接泄漏或底层缓冲区滞留。
