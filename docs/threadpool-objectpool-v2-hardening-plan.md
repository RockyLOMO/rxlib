# ThreadPool / ObjectPool V2 精简与正确性加固计划

- 状态：已在 `master`（JDK 8）完成 Phase 0 ~ Phase 6 实施与验证（详见 `.memory/thread_and_timer.md` 与 `.memory/memory_and_pool.md` ADR；`rss-21` 合并与 JDK 21 回归待提交确认后执行）。
- 基准：master `5be460b4675c3790c13502542abd995a92c679ad`（up threadpool）。
- 前置文档：[Adaptive ThreadPool V2](adaptive-threadpool-v2-plan.md)、[第一轮 Review](threadpool-objectpool-review-20261128.md)。
- 本文汇总第三轮 Review 及后续精简讨论；最新确认：删除 BLOCK、TRANSFER、CALLER_RUNS、队列策略枚举、SERIAL 隐式前驱结果及 ObjectPool 维护池运行时切换；唯一内建策略为有限等待/超时拒绝，增加可选自定义 Reject Handler。相关决策覆盖前置文档中的兼容保留建议。
- 目标：保留 Global + Net 双动态业务池，优先修复正确性、减少分支与反射、降低监控开销；不增加新的通用业务池。
- 严格 Java 8，Netty EventLoop 不执行阻塞用户任务，RSS Server 1 vCPU / 768 MiB 整机内存（含 OS）；遵守 [AGENTS](../AGENTS.md)。

## 1. 取舍结论

### 1.1 已明确决定删除（不兼容旧 API）

- 删除 ThreadPoolQueueOfferMode.BLOCK（无限等待队列容量），删除 blockUntilSlot 及配置默认/解析回退/测试/文档中的 BLOCK。
- 删除 RunFlag.TRANSFER（等待消费者领取任务），删除 LinkedTransferQueue.tryTransfer 的内部循环及 allowTransfer 分支。不保留 Deprecated 枚举、兼容入口或静默转成 NONE。
- 保持其余 RunFlag 数值不变（留下 bit 空位），不要顺手重新编号。
- 删除 CALLER_RUNS 内建策略及任意用户任务内联 fallback；删除 ThreadPoolQueueOfferMode 整个枚举、queueOfferMode 配置和系统属性。只保留 queueOfferTimeoutMillis，默认暂定 100ms。
- 删除 completionReturnedValue 及 SERIAL 隐式前驱结果传递；SERIAL 只负责同 ID 顺序执行，结果由 Future 显式表达。
- 删除 ObjectPool.setMaintainExecutor 运行时切换；构造时指定可选维护 executor，默认 Global，网络资源池使用 Net。
- 新增每个池独立的可选 Reject Handler（见 §2.2），默认 null，null/false 抛出拒绝异常。
- 旧队列策略配置不再受支持；更新配置、系统属性示例和文档，不保留策略兼容层，禁止静默恢复无限阻塞。

### 1.2 建议删除（基于仓库使用情况，实施前核对外部调用方）

GitHub 默认分支代码搜索为辅助证据，不等于全量编译依赖审计；静态 import、别名、反射、其他仓库和发布包调用方可能未被索引。表中“未发现生产使用”指未在本次搜索中发现独立于实现的有效生产调用。不得据此声称外部用户一定没有使用。

| 功能 | 实际观察 | 建议 / 替代 | 优先级 |
|---|---|---|---|
| INHERIT_FAST_THREAD_LOCALS | 实现及测试；未发现生产启用 | 删除整份 InternalThreadLocalMap 复制、私有字段/构造器反射、parent/oldThreadLocalMap 等状态；保留 Trace ID 传递 | 高 |
| patchCompletableFutureAsyncPool | 默认 false；Tasks/RxConfig/配置及测试 | 删除 Unsafe 修改 JDK 全局 asyncPool/ASYNC_POOL、启动延迟 patch timer、专用指标和配置；使用显式 executor | 高 |
| JDK CompletableFuture 内部 fn 反射 | ThreadPool.readCompletionTask / ASYNC_COMPLETION_FN_FIELDS / taskMap | 删除对 AsynchronousCompletionTask 私有字段的挖掘；框架任务显式封装 metadata；普通 JDK async runnable 按普通任务调度 | 高 |
| ObjectPool.closeObjectOnLeak | 默认 false；仅实现与测试 | 建议删除自动强制回收借用中对象，保留泄漏检测/指标/限频日志；显式 Lease.discard 和 pool.close 是不同契约 | 高 |
| runAnyAsync / runAllAsync / MultiTaskFuture | 实现、测试 | 可用 CompletableFuture.anyOf/allOf + 显式持有子 Future；建议删除薄包装 | 中 |
| newCompletionService | 实现、测试 | new ExecutorCompletionService<>(executor) | 低 |
| computeThreads | 实现、测试 | 新 CpuWatchman 算法已取代其调度用途；外部如需理论公式自行计算 | 低 |
| fixedWithCompensation | 新增 API，仅发现定义和文档 | 暂不作为默认公开能力；若确无需求，删除并由 adaptive factory 统一表达；保留普通 fixed | 低 |
| Tasks.shutdown / shutdownNow 非拥有型空操作 | 全局包装实际不关闭共享池 | 可删除这两个误导性便利入口（先核对调用方）；ExecutorService 接口及共享池所有权保护仍保留 | 低 |

其他低价值便利 API（runAny/runAll、重复包装、未用内部参数等）仅在确证无调用或替代语义一致后精简；不把方法数量下降本身作为验收目标。本节其余建议是待核对的拟议范围，不是用户已逐项明确批准的破坏性变更；实施时先检查使用并单独记录取舍。若存在合理生产需求，保留最小实现。

### 1.3 必须保留的能力

| 能力 | 原因 |
|---|---|
| SINGLE | 防重复执行，与 SERIAL 不同；Constants.TASK_SINGLE_FLAG 是公共入口，不能仅凭直接引用少删除 |
| SERIAL | ConfigResourceBinding.drainReloads 等实际使用；保留同 ID 顺序、取消及异常隔离，不保留隐式前驱结果 |
| PRIORITY / 网络控制保障 | Remoting COMPUTE_ARGS、TcpServer 事件调度实际使用；可以重构内部 lane，但不能移除关键任务推进能力 |
| THREAD_TRACE / traceId | 配置可自动启用，属于核心诊断能力；不随 FTL 复制一起删除 |
| Future.get/join + Managed Blocking | 防线程饥饿核心能力；Future 不是队列容量控制 |
| fixed / adaptive、外部 Executor | 用户明确隔离和固定线程池用途 |
| Tasks.executor / Sockets.executor 非拥有型包装 | 第三方库不得关闭共享池 |
| 普通/网络定时任务、必要超时信号 | RPC、重连、NTP、资源维护需要；DirectTimeout 必须受约束 |
| ObjectPool Lease、generation、并发需求估算、验证、激活/钝化、超时、maxLifetime | 生命周期正确性、资源管理及性能核心 |
| CONTINUE_FLAG / Extends.circuitContinue | 现有 Extends 和 WheelTimer 使用，不列入本轮删除 |
| 独立 Netty EventLoop、诊断与控制线程 | 不与阻塞业务混用 |

## 2. 队列提交语义精简

### 2.1 默认行为

```yaml
app:
  threadPool:
    queueOfferTimeoutMillis: 100
```

100ms 为初始压测值，非实测最优。0 = 满载立即拒绝；正值 = 普通外部生产者最多等待队列容量指定毫秒数，负值应明确拒绝配置或校验为 0，不代表无限等待。TIMEOUT_REJECT 是唯一内建行为，不再需要对应枚举或配置项。

- 正常可用 Worker / 队列容量：非阻塞正常提交。
- 队列满：发出即时需求扩容信号，普通外部生产者可有限等待；到期明确 RejectedExecutionException。
- 任意 PoolWorkerThread、Netty EventLoop、WheelTimer、显式 tryExecute/trySubmit/tryRunAsync：满载立即拒绝，不等待、不内联任意业务。跨池 Worker 也不例外；移除当前跨池 TIMEOUT_REJECT 等容量路径（拟议简化）。
- Future.get(timeout)/join 等是已经接纳任务的结果等待，独立于提交超时；禁止将提交超时说成任务整体 deadline。
- 任务拒绝必须让调用方得到异常/false/失败 Future，不能静默丢任务。中断须保持 interrupt 标志并明确失败；关闭必须唤醒或及时终止容量等待。
- 删除整个 ThreadPoolQueueOfferMode 枚举、queueOfferMode 字段/解析/策略专用指标；只保留 queueOfferTimeoutMillis 与通用拒绝指标。超载的特殊处理由可选 Reject Handler 提供，不恢复内建 CallerRuns。
- 不保留 BLOCK/TRANSFER 旧方法兼容；删除枚举常量不等于删除 BlockingQueue 接口标准方法。ThreadQueue 的 put/take/offer(timeout) 等必须符合契约或明确限定为内部接口，不允许绕过许可/容量。

### 2.2 自定义 Reject Handler（已确认）

建议直接使用 Java 8 标准接口，避免 Boolean 装箱及自定义三参数函数类型：

```java
private volatile BiPredicate<ThreadPool, Runnable> rejectHandler;

// API 命名示意：每个 ThreadPool 独立配置，null 表示默认拒绝。
public void setRejectHandler(BiPredicate<ThreadPool, Runnable> handler) {
    this.rejectHandler = handler;
}
```

在普通外部提交因容量不足且有限等待结束后，调用一次当前 handler。示意逻辑（不包含完整生命周期、异常及所有权处理）：

```java
BiPredicate<ThreadPool, Runnable> handler = rejectHandler;
if (handler != null && handler.test(this, rejectedTask)) {
    return; // 已接管
}
throw new RejectedExecutionException("ThreadPool " + poolName + " rejected task");
```

| Handler 结果 | 契约 |
|---|---|
| null / false | 没有接管；框架清理队列许可、metadata，按 API 契约抛拒绝异常或异常完成 Future |
| true | 已接管；外部负责至多执行一次、取消或明确异常终结原任务，不允许静默丢弃 |
| 抛异常 | 未接管时由框架清理并传播；handler 不得先执行/接纳任务又返回 false 或抛异常 |

实现约束：

- 传递真正待执行的框架任务包装（保留原 Future、必要 Trace 及执行元数据），而不是重新包装原始用户 lambda 导致原 Future 永不完成。接管决定前不得先将 Future 标为 rejected；接管成功后框架不得再次执行或异常完成同一个任务。
- handler 由调用者线程同步执行，且不持有队列锁、预算锁、SERIAL map.compute、资源池锁。有限等待只限制队列容量等待时间，不能保证任意 handler 的执行时间；禁止阻塞型 handler，避免递归提交到同一个饱和池（应有重入保护）。
- 默认仅对普通外部线程的普通任务容量拒绝调用 handler；PoolWorkerThread、Netty EventLoop、WheelTimer、显式 try* 非阻塞路径直接拒绝，不调自定义代码。shutdown、interrupt、非法参数及内部调度失败不进入普通满载 handler。共享 Global/Net 默认 handler=null。
- SERIAL 不能任意外包执行破坏同 ID 顺序或 advance exactly once；默认 SERIAL 接纳/内部 continuation 不调用普通外部 handler，按专用接纳/推进契约失败终结或使用有界保留调度。若将来支持 SERIAL 接管，先证明原链的生命周期与顺序完整。
- 外部可自行选择备用 executor 或同步处理，但不由框架维护 CallerRuns 策略。若直接运行任务或转移到其他 executor，必须明确包装器支持的上下文、Future targetPool/Managed Blocking 归属和实际执行完成协议；不允许绕过 ThreadPool 内部生命周期导致错误预算或卡链。必要时限制可接管的包装类型，而非宣称任意 Runnable.run 都安全。
- 统一拒绝出口，区分任务最终拒绝与已接管；tryExecute/trySubmit/tryRunAsync 保持各自非阻塞失败契约；日志限频。测试 null/false/true/handler 异常、接管任务原 Future、恰好一次、重入、关闭/中断、关键线程 bypass、SERIAL 不被外包等场景。

### 2.3 建议减少 Non-Core 扩容路径

目前 queue.offer(false) + tryReserveNonCoreExpansion + JDK reject fallback 另有一套独立预算，绕过 CPU 决策，且存在 shutdown 后重入队竞态。建议优先删除该特殊快速路径，而不是再为它增加一套独立 CPU/补偿算法。

统一由提交事件唤醒 CpuWatchman；通过 setCorePoolSize/prestartCoreThread 启动消费者，即使现有任务不结束也能生效。必须保证队列满且被拒绝的尝试仍能发出需求信号，普通外部生产者在有限等待内可受益。不能为了删除 Non-Core 路径把所有提交改成在控制线程排队或阻塞。JDK core 首次启动、自动替换退出 Worker、预启动均遵守实际线程预算；不使用 JDK 私有 addWorker 反射。

若压测证明保留 Non-Core 有显著价值，所有扩容入口必须统一 CPU/线程/补偿预算、启动/失败释放和生命周期复查；不得保留旁路。SERIAL continuation 需要独立明确接纳契约，不可简单删除 CallerRuns 后让已经接纳的后继在普通满载时静默丢失；可使用有界保留准入/调度信号，避免另外一条无界隐藏队列。

## 3. 第三轮 Review — ThreadPool P0 / P1

### TP-01 [P0] control wakeup 标记无界增长

位置：ThreadPool.java L366–383、L750–780、L784–863。

每次 controlQueue.offer(r) 都 super.offer(CONTROL_WAKEUP)。直接从 controlQueue 消费时不移除 marker；纯控制持续积压时，fairness 判断允许一直取控制任务，普通链上的 marker 可能随已完成任务数增长，且不计入任务 permit/size。隐藏内存增长和之后集中清理会伤害 768 MiB 基线。

修复：采用有界、可合并且不丢唤醒的控制通知，或统一有界队列结构（不默认重写整个队列）；marker 不能随历史提交次数增长。审计 peek/iterator/remove/poll/take/drainTo/clear、JDK shutdown/purge、ordinary/control 双许可。控制任务优先和公平预算仍保留。区分真正的关键响应和普通 PRIORITY 用户事件，保留准入不等于保证有 Worker 执行。

验收：持续纯控制洪峰且至少一个 control 待执行，累计任务数远大于队列容量，内部实际节点/内存保持有界；生产消费竞态无丢唤醒；混合流量普通任务不饥饿；并发 shutdown 无 permit 泄漏。

### TP-02 [P0] DirectTimeout 可阻塞整个时间轮

位置：WheelTimer.java L183–199、L780–792；NtpClient.java L230；Remoting 的 COMPUTE_ARGS timeout。

CompletableFuture.completeExceptionally 会同步触发非 async 用户 continuation；不能认定完成 Future 一定是 O(1)。新增 direct API 允许任意 Action 在时间轮执行。ObjectPool direct backoff 还调用 tryExecute，当前可能触发锁/线程启动。

修复：仅对可证明轻量的内部状态更新/唤醒使用 direct；缩小 API 暴露，禁止任意用户代码、阻塞日志、复杂序列化、锁等待和线程创建。将可能执行用户 continuation 的完成动作交给有界且可推进的调度机制；单独保证内部 deadline 状态，不把用户回调隔离寄托于普通队列永不饱和。不要强制将所有 callback 改成异步而破坏公共 Future 语义；明确线程归属，保证时间轮不被调用方拖住。Netty EventLoop 同样审计 complete/tryFailure。

验收：NTP Future 注册故意阻塞的同步回调；其他 timer 的超时、心跳和 ObjectPool 维护信号仍准时推进。重试耗尽须有明确失败/清理，不能只让无人观察的 TimerFuture 异常结束。

### TP-03 [P1] Non-Core 绕过 CPU/普通/补偿预算

位置：CpuWatchman.java L255–274；ThreadPool.java L477–502。

目前只检查 pool/global hard footprint；CPU 已饱和仍可能创建 Non-Core。优先按 §2.3 删除旁路；如保留，统一预算、区分依赖补偿和普通任务，不能以队列满为绕过 CPU 水位理由。

验收：CPU 100% 纯计算 + 满队列 + EventLoop/Worker 提交，不因普通任务突破常规目标和 CPU 限制；明确 DEPENDENCY 且有预算时仍可推进。

### TP-04 [P1] Probe 重复消费 CPU 预留、无效采样释放预算

位置：CpuWatchman.java L498–529、L610–619、L669–690。

低置信度 +1 probe 分支记录 reservation，但不扣已有 reservation；无效采样仍递增 epoch 并可释放预留。Global/Net 可能重复探测同一份 CPU headroom。

修复：有效采样 epoch 与采样尝试 epoch 分离；只用新鲜有效反馈吸收真实启动的 CPU 预留。普通扩容及 Probe 共用预算，未知负载全局限频+1（必要时公平轮转），采样失效不能永久卡死预算也不能无限重试；明确过期/失败的有界恢复。CPU 已知高负载不 Probe；显式依赖补偿使用独立硬预算。

验收：两个池同时积压、R 未知、CPU 过期/-1、恢复有效、线程启动失败；未验证的 CPU 预留不重复释放/使用。

### TP-05 [P1] 全局硬线程预算并非严格实际 Worker 上限

位置：CpuWatchman.java L58–66、L996–1040；ThreadPool.java L2155–2177、L2328–2330、L3124–3140。

初始 core/JDK 自动启动路径未统一准入；pendingNonCore -> starting -> live 是分开更新的计数；关闭但尚存活的线程被 group 移除；group 注册可能超过预算。footprint 是近似规划量，不是硬资源许可证。

修复：分离计划目标和真实 Worker 生命周期许可。所有创建（初始 core、补偿、预启动、JDK 替换 Worker）均先拥有许可，start 失败或真正退出才释放；转移不出现许可空窗。线程池关闭但线程未退出仍计入组预算；组注册/最低容量和配置降低时有明确校验/排空语义。预算保护范围明确为两个默认业务池及显式加入组的池，不宣称覆盖 OS/JVM 全部线程。避免在 JDK worker mainLock 下形成跨池锁顺序循环。保留 Net 核心保护并为 Global 提供最低可用容量。

验收：极小 shared cap、多池并发首次启动、shutdown 未退出、启动失败、重新注册、动态降低 cap；实际活线程 + 启动许可始终符合原有效上限（动态降低时停止新增并逐步回收）。

### TP-06 [P1] Worker CPU Ratio 过期或样本不可代表当前任务

位置：CpuWatchman.java L590–595、L775–872。

没有有效样本时 ratioConfident 可能一直 true，空闲恢复后复用旧 I/O 或 CPU 画像；跨任务累计 wall 时间在 samplingActive 变化时可能缺失，可能污染估计。

修复：区分 lastAttempt 与 lastValid；空闲、负载变换、支持性变化、有效样本覆盖不足时降置信度；无可信 R 时进入有限 Probe。清理旧采样基线；只统计执行区间并处理跨 epoch 和 Managed Blocking，避免把调度/锁/GC 等非 CPU 时间当 I/O。全局 CPU 节流保留；R 仅为启发式。

验收：I/O->空闲->CPU、CPU->I/O、长任务在升档前已启动、短任务切换、MXBean 不可用、锁竞争。采样开销必须量化，收益不足则退回低成本 CPU + demand + Managed Blocking。

### TP-07 [P1] CallerRuns / SERIAL 内联污染 Worker 状态

位置：ThreadPool.java L2826–2833、L2901–2910、L2973–2999。

同一 Worker 父任务内联子任务时重复 activeWorkers++，覆盖 taskStartNanos；子任务退出后 executing=false 而父任务仍运行。删除 CALLER_RUNS 及 SERIAL 任意用户任务内联 fallback。自定义 Reject Handler 默认不在 Worker 执行；仍需审计残余嵌套执行路径，若必须保留则按最外层 executionDepth 维护 Worker 状态、任务上下文分层管理。

验收：同池重入、连续 SERIAL、异常/拒绝、Trace、active/idle/epoch 及采样计数一致。

### TP-08 [P1] reject fallback 重新入队与 shutdown 竞态

位置：ThreadPool.java L315–328、L2104–2126。

tryOfferDirect 入队前检查，但缺少入队后 JDK 状态复查。shutdown 可能完成后才入队，无 Worker 消费。

修复：优先移除 fallback (§2.3)；如保留，重新入队后状态复查，必要时撤回并异常完成；开放池无消费者时必须启动或明示失败。清理 permit/metadata，不能执行两次。

### TP-09 [P1] SERIAL 关闭/移除/推进契约与长链扫描

位置：ThreadPool.java L866–982、L2626–2701、L2703–2801、L3138–3151。

- queue.remove/clear 只清理 metadata，不终结被删除 SERIAL 队首，后继不再调度。
- shutdown 后仍可向已存在的 serial chain 追加；shutdown graceful 对已接纳但未进入 JDK workQueue 的后继无明确保证。
- 每次提交 purgeCancelledQueuedNodes 全链扫描，同 ID 连续 N 次提交可能累计 O(N²)。
- CompletableFuture 派生 stage 或非框架等待不保证被感知；当前同 ID 自等待 fail-fast 只覆盖直接可识别 Future。
- shutdownNow 只显式结束 SerialRunnable，其他未启动 Future 可能一直 pending；需定义框架拥有任务结果与 JDK 返回未执行任务的契约。

修复：统一 serial node 接纳、取消、移除、完成和推进协议，推进 exactly once；区分 JDK 内部撤回、drainTo 转移、实际丢弃，不能误推进尚可能执行的任务。关闭后拒绝新接纳，已接纳后继必须按明确 graceful 或显式失败策略终结。清理只在取消脏标记/容量压力时发生；移除隐式前驱结果后简化 node/chain 状态。保留同 ID 互斥、提交顺序和真实循环依赖 fail-fast/有界等待；不承诺自动发现所有环。

已确认删除 completionReturnedValue()：SERIAL 不再隐式携带前驱返回值。调用方改用显式 Future，例如 runSerialAsync(() -> 100, id).thenApply(v -> v + 1)；thenApply 只是结果回调，并非第二个 SERIAL 任务，如需同 ID 串行约束，应显式提交第二个任务并避免在同 ID 前驱中同步等待后继。删除仅用于传值的 ThreadLocal 和 chain/node 状态，不能删除取消/完成/推进必需的状态。

验收：cancel/外部 complete/queue remove/clear/shutdownNow/shutdown/跨池 SERIAL、同 ID callback 等待、长链吞吐、所有已接纳 Future 最终完成或明确取消。避免锁内调用用户回调。

### TP-10 [P1] 持续饱和下关键任务推进与单次 timer 最终失败

前一轮一击丢失已改为有限重试；PeerUdpPuncher deadline/linger/settle 和 AbstractTcpReconnectClient 仍依赖普通网络 timer，重试耗尽时可能没有观察 Future 的调用者。PRIORITY 保留队列容量不等于有空闲 Worker。

修复：逐项核对超时、断开、重连、RPC COMPUTE_ARGS、资源释放及 rejected dispatch。任务可安全直接完成则采用受限内部信号；否则有界受保护执行容量、明确最终失败及清理策略。不能无界重试或创建新通用线程池。RPC 服务端 overload 已有返回路径，继续核对 client COMPUTE_ARGS 被拒绝及响应失败时是否及时终结；保留 ByteBuf retain/release。

## 4. 第三轮 Review — ObjectPool

### OP-01 [P1] 状态和生命周期元数据非原子发布

位置：ObjectPool.java L158–229、L680–728。

CAS 先发布 IDLE/BORROWED，再更新 idleSinceTime/borrowTime/t/stateTime。维护扫描可能拿到 IDLE 与旧时间戳，将刚归还的对象误回收。

修复：轻量中间状态或明确发布协议，先确保独占元数据更新，再发布可见状态；维护、归还、借用、关闭均遵守，避免为每次状态转换分配新对象。检查 queued 标记与真实 IDLE 状态、计数更新、generation 一致性。验收：确定性暂停 CAS/metadata 边界，维护并发扫描不误回收。

### OP-02 [P1] borrow/close 竞态及回调中断清理

位置：ObjectPool.java L1091–1149。

validateHandler 前 checkBorrowable，后直接返回；关闭可在验证中回收对象。若已取得 c 后验证抛 InterruptedException，专门 catch 路径还需确保借用资源不泄漏。

修复：定义借用最终交付与关闭的线性化点；验证完成后核对池状态、身份、generation、BORROWED，失败回收。明确强制 pool.close 可关闭已合法交付的资源，不承诺返回后永不被并发 close。检查异常、中断及计数恢复，不持池全局锁执行外部验证/创建。

### OP-03 [P1] setMaintainExecutor 与 close/并发切换竞态

位置：ObjectPool.java L413–424、L450–465。

构造已启动 Global 维护任务，之后切换 Net；dispose 取消旧 future 后仍可能创建新的周期任务，已关闭对象被定时器长期引用。

修复（已确认）：构造时传入维护执行器（默认 Global，RPC/SOCKS 显式 Net），例如 new ObjectPool<>(..., Sockets.scheduler())，maintainExecutor 为 final；周期 future 尽量 final，删除 setMaintainExecutor 运行时切换。所有首次维护/周期/补充/退避均按同一所有权，不关闭共享执行器。构造失败、dispose、回调正在执行时需正确取消并清理。

### OP-04 [P1] 旧 recycle(T) 无法防旧借用 ABA

Lease + generation 已经解决持有凭证的归还；旧 raw recycle(T) 不能知道调用者持有哪一代。优先迁移 RpcTransportClientPoolImpl / Socks5UpstreamPoolManager 等异步资源释放到 Lease，检查所有 borrow/recycle/异常关闭路径；Lease 只能一次 recycle/discard。

默认保留旧 raw API 供低分配同步且严格单次归还场景；它并未被本轮用户明确要求删除。若确认全量调用可迁移且分配成本合格，再独立评估删除，不宣称旧 API 已安全防 ABA。

### OP-05 [P1] minIdle 维护拒绝后的最终推进

位置：ObjectPool.java L777–840。

direct backoff 已改善 flag 卡住问题；Net/Global 持续饱和时 tryExecute 拒绝虽清 flag，仍可能要等下一次借用/周期才补充。

修复：合并单一有界退避重试，失败可观测；不得把实际资源创建/验证移到 timer。close 取消尚存的 retry 并释放标记，避免重复创建/无限重试。与 TP-02/TP-10 同一机制解决，不新增独立线程池。

### OP-06 [P2] borrowTimeout 不包含无法抢占的同步回调

位置：ObjectPool.java L1091–1161。同步 factory/activate/validate 可超过 deadline。明确超时契约；传剩余 deadline 给网络连接、握手、读取操作，最终交付前复查 deadline；超时资源妥善回收。不要为每次借用创建异步任务或独立 pool。

### OP-07 [P1 建议精简] 自动关闭泄漏资源

默认 closeObjectOnLeak=false，强制关闭正在使用的连接可能中断合法长操作；即使 generation 正确也不是安全的资源所有权交接。保留检测/指标；删除该可选强制关闭策略后保留显式 discard/close。真实长期泄漏由调用方生命周期修复，不以强制回收掩盖；不能删除 maxLifetime/idleTimeout 正常 idle 清理。

## 5. 性能与复杂度（P2）

- 热点路径保持 O(1)，不增加每任务监控对象、反射、全局锁/扫描；AtomicInteger/LongAdder 的竞争做实测，精确预算与近似统计分离。
- CpuWatchman 每轮分配 SnapshotItem/排序，可在注册/注销时更新快照；控制线程每次 signal 合并，避免提交洪峰让最高优先级 watchman 自旋占据单核。
- CopyOnWriteArrayList Worker 列表复制成本仅在压测证明必要时调整；优先简单结构，不重写执行器。
- 修正 first queued timestamp 缺失、控制 marker 影响 peek、普通/控制 queue age 指标；队列等待时间用于诊断与反馈，不为了指标增加每个任务对象。
- 按需 Worker CPU Time 采样、CPU/MXBean 读取和诊断指标不能推迟关键补偿；CPU 采样高开销时退避。拒绝/超载日志限频，避免 I/O 线程格式化热点。
- Net 优先但给 Global 保留最低资源预算，不能长期饥饿；持续高 CPU 时评估正常容量反馈降级（不强制打断运行任务）。
- 保留既定公式：growth=min(demand, CPU headroom / R, ceil(effectiveWorkers*0.5) capped at 8, normal/pool/global budget)。参数仍需实测；不再增加复杂负载分类机制。
- 去除未使用的 private helpers、重复 shutdown 包装和旧配置需以编译/搜索证据为准；scheduled executor 兼容控制路径仅在确认无使用后移除，不误删业务 WheelTimer。
- 最终代码规模应尽量下降，优先删除旁路而非用更多补丁维护少用特性。记录删减行数/反射点/策略数作为辅助指标，不牺牲正确性。

## 6. 实施顺序

- [x] Phase 0：基准测试；全量扫描实际调用方、配置和系统属性；补确定性复现 TP-01/02、OP-01/02；确认拟删除项及外部使用风险。
- [x] Phase 1（P0）：修复控制 lane 唤醒标记、DirectTimeout、关键 timer 最终失败/清理。保留 Net/Global 架构。
- [x] Phase 2（精简提交）：删除 BLOCK/TRANSFER/CALLER_RUNS 及策略枚举、配置，无兼容层；收敛为有限等待/立即拒绝，普通外部默认 100ms，Worker/I/O/timer 非阻塞；加入可选 BiPredicate<ThreadPool, Runnable> Reject Handler 及安全接管契约；SERIAL 已接纳后继正确终结。优先删除 Non-Core/reject fallback，统一即时扩容信号；修复 TP-03/07/08/09。
- [x] Phase 3（P1）：修复共享 CPU 探测预留、真实 Worker 生命周期许可证、R 置信度/过期、跨池依赖及关键响应；补 TP-04/05/06/10。
- [x] Phase 4（精简上下文）：删除已确认的 SERIAL 隐式传值；删除核对后确认无必要的 Unsafe 全局 patch、FTL map 继承、JDK CF 私有 fn 反射/side map 及薄包装；保留 Trace / Managed Blocking / 必需任务语义。
- [x] Phase 5（ObjectPool）：修复 OP-01/02/03/05，构造时指定维护 executor，迁移高风险调用到 Lease，评估删除 closeObjectOnLeak，明确 borrow deadline。
- [x] Phase 6：实际执行完整测试和性能压测，更新 docs/reference/ThreadPool.md、rx.yml、RxConfig 配置及 .memory/thread_and_timer.md、.memory/memory_and_pool.md ADR。仅在实际变更完成后追加 ADR；不把本文计划当作已实施事实。

每阶段单独提交、可回归；可并行修复 ObjectPool，但不得在关键完成路径未保护前放大全局拒绝范围。不要在修复过程中引入第三个默认业务池。

## 7. 测试及验收清单

当前基准 commit 的 GitHub Actions [46229174283](https://github.com/RockyLOMO/rxlib/actions/runs/46229174283) 仅 SNAPSHOT 发布成功；workflow 使用 `-Dmaven.test.skip=true -DskipTests=true`，未证明测试编译/执行成功。必须显式启用测试。

| 场景 | 验收 |
|---|---|
| 普通外部生产者满队列，timeout=0/100 | 立即拒绝/有界等待；中断/关闭不吞任务 |
| Worker/Netty/WheelTimer 满队列 | 立即非阻塞拒绝，不调用自定义 Handler、无用户内联；及时扩容信号 |
| Reject Handler null/false/true/抛异常 | 拒绝或接管契约正确，原 Future 可终结，无重复执行、许可泄漏、递归拒绝 |
| shutdown/interrupt/try*/SERIAL | 不误调用普通拒绝 Handler；保留生命周期和顺序 |
| 纯 control 长时间洪峰 | 实际内部节点数有界；无 permit 泄漏；普通公平性 |
| 阻塞 Future callback | timer/Netty 关键事件不受阻 |
| CPU 饱和且普通队列满 | 不绕过 CPU/常规线程预算 |
| CPU 无效/Probe/历史 Ratio | 跨池不重复预算，负载切换恢复 |
| 线程启动失败/关闭尚存活/初始启动 | 全局实际许可不突破，资源最终释放 |
| Queue 未满的嵌套等待/跨池等待 | 现有任务未结束即可启动新 Worker；硬上限可控 |
| SERIAL 同 key、删除、关闭、取消、异常 | 无永久卡链、无未终结 Future、顺序保持 |
| FTL/Unsafe/CF 反射删除 | Trace 传递及恢复正确，显式 executor 正常 |
| ObjectPool 并发 recycle/validate/close | 无误回收、无双重归还、无 stale generation |
| ObjectPool validate 中断/超时 | 无借用资源遗失、计数恢复 |
| ObjectPool 初始化及 close | 维护 executor 路由正确，无残留 timer |
| 网络过载 / reconnect / COMPUTE_ARGS | 有界失败、重连与清理推进，ByteBuf 无泄漏 |

重点测试类：AdaptiveThreadPoolV2Test、CpuWatchmanResizeTest、ThreadPoolHardeningTest、ThreadPoolQueueOfferModeTest、ThreadPoolQueueShutdownTest、ThreadPoolWheelTimerRegressionTest、ThreadPoolTraceIdTest、TasksCompatibilityTest、ObjectPoolHardeningTest。删除旧功能测试同时新增明确的新契约测试，不以删除失败用例代替修复。使用 latch/barrier、超时、mock clock/CPU provider 实现确定性测试。

必须运行 Java 8 master 测试：`-DskipTests=false -Dmaven.test.skip=false`；回归 RemotingTest、SocksProxyServerIntegrationTest、ShadowsocksServerIntegrationTest、Socks5ClientIntegrationTest、RrpIntegrationTest、DnsServerIntegrationTest 等网络测试。master 验证后 rss-21 仅 git merge master 接收，检查 merge-base --is-ancestor master rss-21，运行 JDK21 回归及部署构建。

性能：对比本次基准 5be460b 与精简加固版；同硬件/JDK/有效队列容量/线程上限、充分预热、多轮。1 vCPU / 768 MiB 整机为 RSS Server 必测，另测多核/RSS Client。纯 CPU、真实 I/O、混合任务、短任务吞吐、突发/长时间饱和。记录 TPS/网络吞吐、P95/P99、队列等待、首次扩容耗时、CPU/上下文切换、RSS/堆外/GC、峰值线程、拒绝/超时/清理、控制队列实际内存与采样开销。参照 V2 前置计划的候选阈值（有预算时首次扩容 P95 <=50ms、CPU 稳态吞吐降幅不超过 5%）；不是既有实测保证。100ms queue timeout/200ms feedback 等根据结果调整。

## 8. 最终原则

ThreadPool 负责有界任务调度、资源管理和依赖推进；Future 负责同步/异步结果；拒绝和有限背压负责过载；ObjectPool 负责清晰资源所有权。删除无限等待队列和罕用交接能力不等于删除必要的背压、Managed Blocking 或实际业务等待。真正的业务循环依赖、任意第三方不可见等待及资源耗尽仍不能保证自动解决。

本轮仅静态审查及计划，未运行 Java 8/JDK21 测试或 Benchmark；外部调用方未完整核实。明确用户决策：删除 BLOCK/TRANSFER/CALLER_RUNS 与策略枚举及配置，删除 completionReturnedValue、ObjectPool 运行时切换维护池；采用唯一内建有限等待/超时拒绝及可选自定义 Reject Handler。其余精简项仍是建议实施范围；具体 handler API 命名、接管包装及安全边界需实现和测试验证。
