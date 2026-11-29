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
*   **推荐租约句柄 `Lease<T>` (`borrowLease()`) 与零 ABA 凭证迁移（V3）**：
    提供 `try (ObjectPool.Lease<T> lease = pool.borrowLease())` 语义，支持幂等 `close()` / `recycle()` / `discard()` 与跨线程安全归还；旧代次句柄的延迟归还或关闭不会破坏新借用者。`RpcTransportClientPool`（`borrowLease() -> ClientLease` + `Remoting` 全请求路径持有）与 `Socks5UpstreamPoolManager.UdpLeasePool`（`borrowLease() -> BorrowedLease` + `SocksUdpUpstream.SessionHolder` 持有）均已彻底移除 `identity -> Lease` 映射表与裸对象回退，实现真正的跨代次 ABA 免疫。原有裸 `borrow()` / `recycle(T)` 仅保留供同步、单次严格归还的低分配调用方使用（裸路径无法防止延迟重复归还引起的 ABA）。
*   **共享 LIFO 空闲栈 + 全局静态 `lookupKey`**：
    采用共享 LIFO 双向链表保证热点对象局部性；归还查找键采用全 JVM 共享的 `static final FastThreadLocal<IdentityWrapper<Object>> lookupKey`，归还后立即清零引用。
*   **精确所有权、借出线性化与关闭竞态消除**：
    创建阶段先经 `CREATING` 状态通过 `conf.putIfAbsent` 原子注册再执行生命周期回调，配合 `disposing` Dekker 双边检查与 `conf.remove(c.wrapper, c)` 唯一退休所有权，确保每个已创建对象在并发 `close()` 下至多关闭一次且零残留。
    `borrowConf()` 在 `validateHandler` 返回后重新校验 `disposing` / `isClosed()` / `conf.get` / 精确 `stateAndGen` 及剩余超时预算，若校验期间发生池关闭、中断或超时，立即安全退休或归还对象，绝不交出已关闭对象或泄漏在借计数。
*   **重复实例保护**：
    若 `createHandler` 误返回已在池中的实例，仅释放预留槽、记录告警与冷却，绝不对原在用/空闲实例执行 `activate`/`validate`/`passivate`/`close`。
*   **构造时固定维护执行器与合并有界重试**：
    维护线程在构造时通过 `maintainExecutor` 参数确定（不可变 `final`，默认 `Tasks.pool()`；网络对象池传入 `Sockets.scheduler()`，已删除运行时 `setMaintainExecutor` 切换）。
    `triggerMinIdleMaintain()` 使用 `maintainExecutor.tryExecute(...)` 非阻塞提交；遇到目标池瞬时饱和拒绝时，通过单一合并 `minIdleRetryFuture` 在 `Tasks.timer` 上做有界退避重试（最多 4 次，实际创建/校验始终在 `maintainExecutor` 执行，绝不在时间轮线程执行），并在 `close()` 时取消残留重试定时任务。

## 3. 完善的生命周期管理

*   **独立语义时间戳**：
    拆分 `createTime`、`idleSinceTime`、`borrowTime` 与 `stateTime`。后台 `validNow()` 健康检查将健康对象放回空闲时**不刷新 `idleSinceTime`**，确保 `validationPeriod < idleTimeout` 时 `idleTimeout` 依然准确生效；`validNow()` 先 CAS 切入 `VALIDATING` 并摘离空闲链后再重判 `maxLifetime`（优先于 `minIdleSize`）与 `idleTimeout`。
*   **统一单调纳秒超时与精确剩余预算契约（V3）**：
    `borrowTimeout` 入口一次性计算 `deadlineNanos`，`doPollNanos` / `pollSharedIdleNanos` 全程纳秒推进，并通过 `ObjectPool.currentBorrowRemainingMillis()` 向同步创建/握手/校验回调暴露精确三态剩余预算：`-1L` 表示未设置借用超时（允许使用默认连接时限）、`0L` 表示预算已耗尽（工厂必须立即失败，绝不回退完整默认连接超时）、`>= 1L` 表示按剩余纳秒向上取整的最小允许毫秒数。`RpcTransportClientPoolImpl`（`TransportClient.connect/connectLocal(ep, timeoutMs)`）与 `Socks5UpstreamPoolManager` UDP associate 均已接入该精确契约，并在超时/异常时关闭或取消迟到完成的底层连接。若健康对象在校验返回时已超过 `deadlineNanos`，自动归还空闲队列并抛出 `TimeoutException`。
*   **内存泄漏观测 (Leak Detection)**：
    通过 `leakDetectionThreshold` 设定；扫描采用双读 `stateAndGen` + `borrowTime`，命中时上报 `OBJECT_POOL_LEAK` 指标并按 30s 限频输出告警日志。**V2 精简说明**：已移除破坏性 `closeObjectOnLeak` 强制关闭选项，避免后台误杀仍在执行合法长操作的在借连接；异常资源由调用方通过 `Lease.discard()` 显式销毁，正常老化由 `maxLifetime` / `idleTimeout` 负责。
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
*   `rx.object_pool.created.count` / `rx.object_pool.retired.count`：创建与销毁次数
*   `rx.object_pool.borrow.timeout.count`：借用超时次数
*   `rx.object_pool.maintain.rejected.count`：后台 `minIdle` 维护非阻塞提交拒绝次数
*   `OBJECT_POOL_LEAK`：泄漏检测命中次数（仅观测与限频告警，不强关在借对象）

可通过 `setName(String)` 配置池名称，指标 tag 包含 `pool=<identity>`、`handler=<createHandler>` 和可选 `name=<poolName>`。

> **高性能网络运行必看指标**：在 RPC / SOCKS5 / UDP 租约池化场景下，需将上述对象池指标与 **JVM 堆外内存（Direct Memory）及 Netty `PooledByteBufAllocator` 占用**、活跃连接/Channel 数、借用超时率与 `discard` 销毁速率联动监控，及时定位连接泄漏或底层缓冲区滞留。
