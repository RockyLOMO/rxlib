# ThreadPool / ObjectPool V3 Review 修复与 AsyncTrace（JDK 8）计划

- 状态：已在 `master`（OpenJDK `1.8.0_504`）完成 Stages 1–7 全部代码实施、JDK 8 单元/独立 JVM Agent/网络回归及 A/B 性能基准验证并更新 Reference 与 ADR（待独立 1 vCPU / 768 MiB 真机 RSS Server 压测验收）。
- Review 基准：master `bdb09105302d1d64ae02a2fba25459be6697961e`（up threadpool）。
- 前置：[V2 架构计划](adaptive-threadpool-v2-plan.md)、[V2 精简加固计划](threadpool-objectpool-v2-hardening-plan.md)、[ThreadPool ADR](../.memory/thread_and_timer.md)、[ObjectPool ADR](../.memory/memory_and_pool.md)。
- 保持 Global + Net 两个默认动态业务池、严格 Java 8、有限提交等待、低分配、低锁竞争；RSS Server 按 1 vCPU / 768 MiB 整机（含 OS）验收。
- AsyncTrace 本阶段仅面向 JDK 8，暂不适配其他 JDK 的 Agent 拦截点；不改变仓库 master -> rss-21 合并纪律。

## 1. 最终 API 决策（以最新用户确认为准）

以下五项已经在 bdb0910 中删除，必须全部恢复，覆盖 V2 的删除建议。恢复原签名与使用方式，不回滚其他精简。

| API | 决策 |
|---|---|
| runAllAsync | 恢复并保留 |
| runAnyAsync | 恢复并保留 |
| MultiTaskFuture | 恢复并保留 |
| newCompletionService | 恢复并保留 |
| computeThreads | 恢复并保留 |
| BLOCK / TRANSFER / CALLER_RUNS / queueOfferMode | 保持删除，无兼容层 |
| completionReturnedValue | 保持删除 |
| INHERIT_FAST_THREAD_LOCALS | 保持删除 |
| ObjectPool.setMaintainExecutor | 保持删除，构造时指定 |
| patchCompletableFutureAsyncPool / Unsafe 全局替换 | 不恢复；以 AsyncTrace 解决原始需求 |
| Reject Handler / Managed Blocking / SINGLE / SERIAL / PRIORITY / Lease / THREAD_TRACE | 保留 |

从 `5be460b4675c3790c13502542abd995a92c679ad` 的 ThreadPool.java L60–64、L2009–2013、L2569–2571、L2808–2822 恢复五项签名：

```java
public static class MultiTaskFuture<T, TS> { /* 原 future / subFutures 及 getter */ }
public <T> MultiTaskFuture<T, T> runAnyAsync(Iterable<Func<T>> tasks)
public <T> MultiTaskFuture<Void, T> runAllAsync(Iterable<Func<T>> tasks)
public <T> CompletionService<T> newCompletionService()
public static int computeThreads(double cpuUtilization, long waitTime, long cpuTime)
```

- allOf/anyOf 使用 JDK 8 原生组合，子任务使用当前池 submitAsyncTask；保留原 Future 和子 Future 访问方式、anyOf 首次完成（不等于首次成功）。明确空集合、异常、部分拒绝、取消的契约，不能重复执行已经接纳的任务。
- 聚合 Future 等待应纳入 Managed Blocking：可将原生组合结果非阻塞桥接到带正确 targetPool 的 PoolCompletableFuture，保留取消及异常语义；避免额外等待线程。未知/跨池目标保守处理。
- newCompletionService 保持一行 JDK ExecutorCompletionService 包装；其 take()/poll(timeout) 不自动保证 Managed Blocking，文档明确，验证 Worker 内等待场景，必要时用现有 managedBlock 显式等待，不增加复杂默认 wrapper。
- computeThreads 是独立容量估算工具，不参与新版在线控制决策。保留原公式和签名，明确参数合法范围（cpuTime > 0、waitTime >= 0、有限 cpuUtilization 0..1），避免除零及 int 溢出；有意改变无效参数行为时记录。
- 五项恢复须补原 API 兼容测试和聚合等待防饥饿测试；不恢复旧全局 patch、反射和队列策略。

## 2. 第四轮 Review 概览

主要改进已落地：controlWakeupPending 合并标记；删除旧队列模式与 FTL/CF 私有反射；默认 100ms 有限容量等待；BiPredicate Reject Handler；JDK core/max 同步；真实 Worker permit；CPU valid epoch/Probe 节流/R 过期；SERIAL 取消脏标记、关闭拒绝、队列移除及重试；ObjectPool ACQUIRING、最终交付校验、构造期维护池、退避、删除自动强制泄漏回收。

仓库 ADR 自报 JDK 8 核心 205/205，网络 250 passed / 2 skipped（另 DNS 4 例通过、6 例 Windows UDP 端口分配失败），短任务约 309k -> 475.7k TPS，首次需求唤醒 P95 2.18 -> 1.85ms，补偿 P95 2.09 -> 1.24ms，控制洪峰 peakRawBackingNodes=1，ObjectPool Lease 2.12M ops/s / raw 2.29M ops/s。以上为仓库记录，非独立复测；精确 SHA 的 Actions run 46240309080 在审查时尚在运行，SNAPSHOT workflow 仍跳过测试。不代表所有并发场景通过或 768 MiB 真机已验收。

## 3. ThreadPool / WheelTimer 剩余问题

### R4-TP-01 [P0] SERIAL 失败兜底仍在时间轮触发用户代码

位置：ThreadPool.java L1498–1513、L2830–2870；WheelTimer.java L264–278。

scheduleSerialContinuationRetry 使用 direct timer；取消时 advanceOnce，关闭/重试耗尽时 failSerialContinuationOffTimer。目标为 Global 或 Global 兜底拒绝时直接 failAndAdvance，先 completeExceptionally（可能同步运行用户 continuation），再推进串行链。时间轮可能被阻塞或批量推进后继。onFinalFailure 也同步执行在 failBeforeSubmit 所在线程。

修复：时间轮仅做有界内部状态通知，不完成含任意同步回调的用户 Future，不执行复杂链推进。明确有界的终结容量和所有权；不可简单换到另一个普通饱和队列，更不可使用无界新线程池。取消、关闭和最终失败均按协议终结。

测试：Global SERIAL 后继重试耗尽；Net/Global 同时满；失败回调阻塞 latch，其他 timer 仍推进；取消后继和多个关闭池后继的链完整终结。

### R4-TP-02 [P0] 双池饱和时网络关键超时仍可静默失去推进

位置：NtpClient.java L230–245、PeerUdpPuncher.java L459–470/L673–684、Remoting.java L234–253、AbstractTcpReconnectClient.java L149–174。

NTP timeout、UDP punch deadline/settle、RPC COMPUTE_ARGS timeout 先 Net priority，再 Global；两边拒绝只 log.warn，pendingRequests/bestPathFuture/computedPromise/context 可持续未终结（除非外部响应或清理）。重连失败与 linger cleanup 的 fallback 又可能直接在时间轮执行复杂逻辑。

修复：请求接纳时明确终结责任、截止状态和有界通知容量；内部状态清理与可能运行用户 continuation 的对外完成分离。保留关键任务的准入/执行保障；priority queue 不是执行保证。禁止把复杂序列化、BeanMapper、用户 callback 转移到 EventLoop。与 TP-01 统一解决，不新增第三个默认通用业务池。若必须使用专用基础设施，明确固定有界资源及成本。

测试：两个池 worker 和 queue 持续饱和直至重试耗尽，NTP pending、UDP session/pair、RPC context、reconnect 均有明确终结；故意阻塞用户回调，监测时间轮与 EventLoop 延迟。

### R4-TP-03 [P1] Worker permit 释放竞态及异常泄漏

位置：ThreadPool.java L124–137、L2147–2233。

PoolThreadFactory 先拿 permit，再 super.newThread/onWorkerAllocated；异常无完整回滚。reclaimUnstartedWorkers 读取 NEW 再释放，检查和 start 不原子，可能误释放将启动/已启动线程的 permit。JDK addWorker 分配线程后可能因竞争不启动；不能以 NEW 持续时间证明永远不启动。

修复：ALLOCATED/STARTING/STARTED/RECLAIMED 单次状态协议，start/reclaim 原子协调，已回收不得启动或必须重新取得许可；factory/start 失败回滚，退出一次释放。JDK 内部锁与预算锁避免互锁。检查继承的 setThreadFactory/setCorePoolSize 等公开入口（目前仅明确禁用 setMaximumPoolSize/setRejectedExecutionHandler），不能替换 factory 绕过许可。关闭未退出仍计入实际预算。全局公平保底不能依赖 Global 已经 lazy 初始化；共享 cap 极小时定义预留及首次启动语义。

测试：申请后 factory 抛错、分配后暂停跨过 grace、并发 start/reclaim、shutdown、cap=2/3 双池；许可数与真实存活/在途一致。

### R4-TP-04 [P1] 普通 Future 被移除/关闭后可能永久 pending

位置：ThreadPool.java L852–985、L3039–3045、L3085–3109。

remove/clear/shutdownNow 的显式终结主要针对 SerialRunnable，普通 AsyncTaskRunnable/FutureTaskAdapter 可能不终结。JDK shutdownNow 返回未执行任务本身符合规范，但 rxlib runAsync 私有包装无法由调用方直接找回原 Future；须明确并改善契约。

修复：区分 JDK 内部撤回、转移 drainTo 与真实丢弃；真正丢弃时明确取消/异常终结框架 Future，保留 shutdownNow 返回任务列表。锁外触发用户 callback。SERIAL 正在 timer retry 的队首也要覆盖；graceful shutdown 可明确失败已接纳后继，不允许长期 pending。

### R4-TP-05 [P1] Reject Handler 接管后的目标池与生命周期

位置：ThreadPool.java L1518–1560、L2991–3045、L1247–1343。

ExternalRejectedTask 已保证至多一次执行、SINGLE/Trace；转交其他池后原 PoolFuture.targetPool 仍为原池，Managed Blocking 可能补偿错误对象。返回 true 的外部 handler 承担终结责任，外部 executor 若丢弃任务原池无法保证完成（契约边界）。

修复：保留 BiPredicate 和默认 null；明确接管包装的执行/取消责任，实际目标已知时正确关联，未知则保守处理。禁止入队后返回 false/throw，禁止递归提交原饱和池。普通 handler 不在 Worker/EventLoop/timer/try*/SERIAL/shutdown/interrupt 路径触发。不为支持罕见接管新增通用策略。补外包执行、异步接管、原 Future 完成、上下文恢复及错误目标补偿测试。

### R4-TP-06 [P2] 性能和反馈边界

- applyCoreTarget 预启动被许可拒绝时可能仍返回成功，逻辑目标/实际 worker 不一致，需验证后续信号能恢复，而非把 CPU reservation 误作真实启动。
- 检查 CPU 高负载、invalid sample 与 reservation 过期后的 Probe 公平性、Net/Global 最小保障、动态降低 cap。
- 合并控制唤醒已改善，继续测并发 take/poll/drainTo/clear 与 marker 重置，验证实际节点而非仅逻辑 size。
- 不再增加新算法；保留 CPU headroom + demand + dynamic step + managed blocking，控制线程采样/诊断限频。

## 4. ObjectPool 剩余问题

### R4-OP-01 [P0] identity map 的 Lease 迁移并未解决裸对象 ABA

位置：RpcTransportClientPoolImpl.java L22–95；Socks5UpstreamPoolManager.java UdpLeasePool L306–377。

现在 borrowLease 后把 Lease 放进 identity -> 当前 Lease 的 map，向调用方仍返回裸 TransportClient/Socks5UdpLease。场景：A 借用对象 X（gen1），归还；B 借用同 X（gen2）；A 的迟到重复 return(X) 会 remove 到 gen2 的 Lease，错误归还 B 正在使用的资源。没有 map 项时 fallback raw recycle/close 进一步绕开保护。增加 map/Lease 分配并未取得真正代次安全。

修复：让调用方持有**本次借用的 Lease/租约凭证**，在请求上下文或 UDP session 中随异步生命周期传递；return/discard 接收该凭证，不通过资源身份查找当前 Lease，不 fallback raw recycle/close。先梳理 RPC 与 SOCKS 所有借用、重连、close、回调及取消路径。保留公共 raw API 的既有契约（若外部必须用）；内部异步高风险路径真正迁移，或明确承认 raw 路径无法防 ABA。不要为了省一个包装改回错误归属。

测试：A 借->归还->B 同身份新代借用->A 迟到 return/discard，B 保持有效；close 与 borrow 登记竞态，无 map 残留、借用计数或资源泄漏。

### R4-OP-02 [P1] 剩余 deadline 传递仍不完整

位置：ObjectPool.java L317–326、L1209–1298；RpcTransportClientPoolImpl.java L26–44；Socks5UpstreamPoolManager.java L521 附近。

currentBorrowRemainingMillis 区分 -1（无 deadline）与 0（耗尽或不足 1ms）。SOCKS factory 只在 remaining > 0 时限时，0 反而回退完整连接 timeout；RPC factory 仍直接使用 config 连接时限。最终交付前校验已修复，但底层等待仍可超过 borrow 预算。

修复：-1 才使用默认；0 及时失败或按剩余纳秒向上取整的最小允许时间；RPC connect/connectLocal/握手共享同一 deadline，不能每层重新获得完整 timeout。失败时关闭刚创建的 SOCKS client/transport，验证异步迟到完成释放。同步不可抢占回调仍是明确限制，不新增每次借用的异步任务。

### R4-OP-03 [P2] 状态发布与维护退避进一步回归

ACQUIRING 和发布前 metadata 已解决主要问题。继续测试 close 与独占态发布 CAS、借出计数更新、验证成功后 interrupt flag、minIdle retry 登记/取消竞态、构造维护 timer 失败清理、长期验证饱和。维护 Executor 固定的方向保留；不恢复 closeObjectOnLeak，不重写整个 ObjectPool。

## 5. AsyncTrace（JDK 8）设计

### 5.1 目标及范围

业务原生 API 无需显式 Executor、traceId 或 lambda 包装；覆盖：

```java
list.stream().map(this::process).collect(Collectors.toList()); // 串行：原线程上下文
CompletableFuture.supplyAsync(this::query)
    .thenApplyAsync(this::process)
    .whenComplete((v, e) -> log.info("done"));
list.parallelStream().forEach(this::process);
```

普通同步 Stream 不插桩。CF 的 Trace 与执行器解耦：不修改 JDK asyncPool，不劫持 commonPool、不改变业务指定 executor、Future/CompletionStage 的行为。JDK 8 先实现 CF；parallelStream/ForkJoin JDK 8 作为独立第二阶段，未验证前不宣称全覆盖。其他 JDK Agent 适配暂不做。

### 5.2 统一上下文核心（不依赖 Agent）

建议独立 AsyncTrace（命名/包位置待实现），作为 ThreadPool、WheelTimer、Agent 共用内部能力。capture 当前不可变 traceId（必要时小型明确上下文字段）；attach 保存当前上下文栈及 MDC 对应状态；restore 在 finally 恢复**原上下文**，而不是无条件 clearTrace。

当前 ThreadPool.Task.runWithTrace/callWithTrace、非 poolManaged Task.call 直接 clearTrace，endTrace 通知 listener 时使用结束的 tid（ThreadPool.java L1118–1162、L1978–2005），需先修复并测试 nested scope、异常及 MDC 恢复。审计 InheritableThreadLocal：线程池新建 Worker 继承创建者上下文不能替代提交传播；避免空栈读取分配与可变栈共享。保持 RWebConfig.onTraceIdChanged 的 MDC 集成，不复制整个 MDC/Netty FTL map。

- 同 traceId 且上下文一致时快速路径；无 trace 的执行要区分真正无需传播与必须清除执行线程已有 trace 的回调，不能为了零分配让无 trace 注册的 callback 错继承完成者 trace。
- 优先只保存 String 引用；不引入通用全 ThreadLocal 复制、每元素 trace 包装或新业务池。
- 框架 Tasks/ThreadPool 在提交捕获；WheelTimer 在注册捕获，周期执行保持既定 trace；接管拒绝任务使用同一 scope。避免双重 attach/restore。

### 5.3 JDK 8 CompletableFuture Agent（先实施）

复用现有 ByteBuddy / ByteBuddyAgent，避免新依赖。设计优先插桩**回调注册边界**，而非 executor.execute：注册者与完成者可能为不同 trace。

- 静态 supplyAsync/runAsync（默认及显式 executor）。
- thenApply/thenAccept/thenRun/thenCompose（同步、Async、显式 executor 重载）。
- thenCombine/thenAcceptBoth/runAfterBoth、applyToEither/acceptEither/runAfterEither（所有 JDK8 重载）。
- handle/whenComplete（同步与 Async 重载）、exceptionally。
- 通过 Advice 替换 Function/BiFunction/Consumer/BiConsumer/Supplier/Runnable 的用户回调参数为 trace-aware wrapper；保持泛型擦除签名、参数 null 检查、异常、取消、执行顺序和 executor 选择语义。执行 wrapper 时 attach/restore；不要包装 CompletableFuture 对象本身、改变任务身份或反射读取私有 fn。
- JDK8 公共重载可能相互委托或调用共享内部方法。实现前针对实际 1.8.0_504 源码/javap 确定最小 hook 集合；用内部标记防重复包装，不能因重复注册覆盖原捕获。聚合 allOf/anyOf 不执行用户回调，无需单独传播。
- JDK bootstrap 类不能直接引用应用 ClassLoader 中的 rxlib/SLF4J 类。采用最小 bootstrap bridge（只依赖 JDK8 类型），由已加载 agent 注入 bootstrap search，应用侧注册明确回调；隔离 ClassLoader、避免递归初始化。不要借 System.getProperties 的空 key 放任意 Object 数组作为桥。
- Agent 安装方式：优先复用当前动态 attach 环境，提供明确启动 -javaagent 入口作为 JDK8 可控部署选项；只在 trace 自动传播启用时安装，幂等，检查匹配方法及实际 transformation 成功后才标记 ready。失败降级为 rxlib 原生传播，记录可观测状态，不阻止业务启动，不声称透明传播已成功。
- 配置建议 trace.asyncPropagation（候选默认 true 或随 traceName/启用 Trace 联动；先压测再确定）。关闭应跳过 Agent 或走廉价旁路，避免每次调用查询配置/反射。无需恢复 Tasks 中 Unsafe patch。

验收：在 trace A 注册未完成 Future 回调、trace B 完成，callback 得 A、完成线程随后仍 B；已完成 Future 同步回调；默认/显式 executor；无 trace 注册后由有 trace 线程完成；组合、compose、异常、取消、并发多链；线程复用无串线；Agent 未安装/失败/重复安装、默认 CF Executor 未改变。测试所有 JDK8 重载，不能只用一个 supplyAsync 示例。

### 5.4 JDK 8 ForkJoin / parallelStream（后续独立验证）

现有 ForkJoinPoolWrapper.transform 仅拦截 externalPush、用 ForkJoinTask.adapt(task::invoke) 改变任务身份；内部 worker fork 子任务可能绕过 externalPush；与 LoggingAgent 使用同一个 transformedFlags bit=2，可能互相跳过。当前 Sys 未发现生产启动自动 transform 路径。

建议不复用替换任务对象的方法。候选最小 hook：JDK8 ForkJoinPool 外部提交、ForkJoinTask.fork（内部工作队列）捕获，以及 doExec/invoke 相关实际执行边界 attach/restore；保持原任务身份/取消/join/work stealing/异常语义。需用实际 JDK8 源码和测试验证 root 直接执行、CountedCompleter/parallel stream 的子任务、直接 compute 路径、invokeAll、重复提交/reinitialize、跨池和嵌套并行。候选 hook 不是已证明完备的实现。

若必须维护 task->trace，采用有界生命周期、弱身份关联或等价轻量机制，处理完成、取消、异常、任务复用，不能强引用全局所有 ForkJoinTask；压测并行拆分成本。若无法保证透明且低成本，暂保留该阶段为实验性，不影响 CF Agent。修复 Agent flag 冲突、成功后置位、失败重试与 bootstrap bridge；不改变 LoggingAgent/NtpClock 功能。

### 5.5 性能与风险

CF 回调包装会产生对象，不能承诺全路径零分配；尽量仅在必要注册边界分配一次。禁用模式/无 Trace 热路径测实际成本；对有 Trace/无 Trace、串行/parallelStream、短 CF chain、大量独立 stage、不同 executor 做 A/B。记录分配 bytes/op、GC、TPS、P95/P99、启动时间、类转换、CPU/RSS。目标尽量无 Trace 时无显著回退，有 Trace 成本可控（门槛由 baseline 确认）；不要为了透明传播而修改调度器或引入 OTel 全套依赖。

## 6. 实施顺序和测试

1. P0：修复 TP-01/02、OP-01，确定性复现双池饱和和 ABA；先保障关键完成，不增加无界 fallback。
2. P1：许可生命周期 TP-03、普通 Future 终结 TP-04、Reject Handler 归属 TP-05、网络 deadline OP-02；保持精简架构。
3. 恢复全部五个便利 API，补 aggregate Managed Blocking、原签名及边界测试；不回滚其他删除。
4. AsyncTrace 核心，统一 ThreadPool/WheelTimer/Trace ID/MDC scope，修复嵌套恢复。
5. JDK8 CF Agent；逐个回调边界、bootstrap bridge、启停/失败降级、无感知验收。
6. JDK8 ForkJoin/parallelStream 实验及覆盖证明；只在完整回归后启用。
7. 完整测试/性能/文档，更新 reference 及 ADR（实际验证后记录）。暂不为其他 JDK 增加 Agent 适配。

必须使用 JDK 8 实际编译及运行测试（-DskipTests=false -Dmaven.test.skip=false）。重点 AdaptiveThreadPoolV2Test、CpuWatchmanResizeTest、ThreadPoolRejectHandlerTest、ThreadPoolHardeningTest、ThreadPoolWheelTimerRegressionTest、ThreadPoolTraceIdTest、WheelTimerTraceIdTest、ObjectPoolHardeningTest、ObjectPoolRecycleOwnershipTest、ThreadPoolTest、TasksCompatibilityTest。新增 AsyncTraceTest、CompletableFutureTraceAgentTest、ForkJoinTraceAgentTest（Agent 测试独立 JVM 防止全局插桩污染其他测试），RPC/SOCKS Lease ABA 与双池饱和集成测试。网络回归 Remoting、NTP、Rendezvous、TCP Transport、Socks5、DNS（修复测试端口分配环境问题后重跑）。必须保留新旧性能基准数据，不能只写通过；真实单核低内存 RSS Server 独立验收。其他 JDK Agent 适配不在本轮范围；分支合并按 AGENTS 另行执行。

## 7. 本次审查边界

基于固定 SHA 的源码、差异及仓库 ADR，未在本次独立运行 Java 8 测试、Agent 或 Benchmark。JDK8 原生源码在线读取未成功，具体 ByteBuddy hook 必须以实际目标 JDK 源码/字节码验证；本文不宣称已验证全部拦截点。仅修改计划，其他参数/类名/实现细节为待验证建议。
