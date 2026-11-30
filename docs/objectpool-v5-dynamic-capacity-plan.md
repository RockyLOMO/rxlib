# V5 补充计划：ObjectPool 动态准入容量与资源成本控制

- 状态：已实施（JDK 8 编译、41 类单测/集成回归与同 JAR 交替 A/B 实测通过；真实 Linux 1 vCPU / 768 MiB 整机容器验收与 `rss-21` 合并待独立环境/按需执行）。
- 基准：master `3e36052f6500f1a58084f599f39cf80ce62ced87`；Pool 源码基线仍为 V4 `d890e85`。
- 主计划：[V5 Pool 资源感知与生命周期加固](pool-v5-resource-pressure-hardening-plan.md)。
- **本补充计划覆盖主计划 §7 中“动态 targetSize 作为预热总量目标”的定义及相关 Phase 4/5 容量语义。** 主计划其他 R6 修复、Finalizer 精简、ResourceWatchman 合并、Registry 硬上限、网络所有权与性能验收要求继续有效。实施时以本补充计划的 capacity 模型为准。
- 环境：严格 JDK 8；master 开发，rss-21 按既有规则 merge master；RSS Server 1 vCPU / 768 MiB 整机（含 OS）验收。
- 目标：统一 ThreadPool、ObjectPool、NetObjectPool 的动态容量语义；按需创建，避免资源空闲时无意义预热或过度扩容；不增加线程、每池采样器或热路径复杂度。

## 1. 现状与调整理由

### 1.1 ThreadPool

当前动态扩缩容主要通过调整 corePoolSize（实现中 normal/compensation target 合成，并同步约束 JDK maximumPoolSize）控制允许的 worker 数，不是将 maxPoolSize 无限抬高。已有 CPU、任务需求、Managed Blocking、增长步长、每池硬上限和共享线程预算。

RxConfig.ThreadPoolConfig：minIdleSize 默认 1、maxPoolSize 默认 1000、growthFactor 默认 0.5、maxGrowthStep 默认 8；Global 正常/补偿默认分别 max(4, cores*4)，Net 分别 max(8, cores*8)。启用 Managed Blocking 的 1 核默认单池硬上限分别为 8、16，还受共享全局线程预算约束；不能将两池上限之和视为实际并发线程数。

保留现有 CPU 调度公式、Global/Net 外部 shutdown/shutdownNow 保护和五项便利 API（runAllAsync、runAnyAsync、MultiTaskFuture、newCompletionService、computeThreads）。不以 ObjectPool 的需求公式替换 ThreadPool 的算法。

### 1.2 ObjectPool

基线 ObjectPool.java：
- L785–817：构造时应用 Config；maxPoolSize 由 Math.max(minIdle, maxPool) 得到，存在 minIdle 反向抬高硬上限的问题。
- L1157–1181：borrowedCount + waitingBorrowers 的周期峰值/历史平均需求，经 demandFactor 计算 targetSize，再 insureTargetSize(targetSize) 主动填充。
- L1359–1375：reserveSlot 使用 CAS 约束 totalCount，但仅以固定 maxPoolSize 为界。
- L1590–1685：无空闲时，只要未达 maxPoolSize 就尝试创建，未受动态准入容量控制。
- 默认 minIdleSize=0、maxPoolSize=10、demandFactor=2.0、validationPeriod=30s、idleTimeout=600s。

现有设计已经能按需求调整实际对象数，但没有类似 ThreadPool corePoolSize 的动态准入窗口；预热 target 增长可能直接产生许多不需要的对象。V5 改为 capacity（允许创建的资源总数）动态变化，实际对象由真实借用需求和少量预热决定。

## 2. 容量模型与不变式

| 概念 | ThreadPool | ObjectPool / NetObjectPool |
|---|---|---|
| 最低常态目标 | minIdleSize | minIdleSize（最小空闲预热意图，非绝对资源下限） |
| 当前动态准入窗口 | corePoolSize / appliedCoreTarget | capacity（新增，只读观察值） |
| 安全硬上限 | hardMaxPoolSize + 共享预算 | maxPoolSize + 可选共享预算 |
| 实际存量 | poolSize / worker permits | size() / totalCount（含预留创建槽） |
| 需求目标 | normal/compensation target | desiredCapacity（临时计算，不另设独立调度状态） |
| 扩容步长 | growthStep | 内部动态计算的 capacity 增量 |

```text
0 <= effectiveMinIdle <= capacity <= maxPoolSize
0 <= reserved/created resource count
正常稳定配置下：每次新建必须使 totalCount <= capacity <= maxPoolSize
缩容 / 手动降 cap 时：已有 totalCount 可以暂时 > capacity 或新 maxPoolSize；
                       禁止继续新建，逐步回收 idle，借出的正常资源不强制关闭。
```

- minIdleSize 保留原空闲资源语义，默认 0；正常压力下允许维持少量空闲，严重压力/容量预算不足可暂时降至 0。不能把 minIdleSize 误作最小总存量或强制下限。
- maxPoolSize 为业务明确配置的硬上限，默认 10；保持原 setter，资源压力和需求控制器绝不自动提升该值。业务确需更大上限时显式配置或手动调整，不提供无上限模式。
- capacity 为动态准入容量，可小于 maxPoolSize，初始值建议 minIdleSize（minIdle=0 时允许为 0，首个真实 borrow 触发增长）。正常情况下空闲回落至 minIdleSize 附近，高压力可进一步降低；不强制保留已不需要的资源。
- size() 保留原计数契约，区分已建、in-flight reserved、idle、borrowed；capacity 不是已建数，也不是每轮要主动创建的数量。
- 不增加另一个持久动态 target/max，不将 growthStep 当作 capacity；desiredCapacity 是临时计算结果，growthStep 只限制当前允许增加多少 capacity。
- NetObjectPool 直接复用 ObjectPool 的 capacity、状态机、Lease、reserveSlot、维护与指标，不另维护一套容量。

### 示例（仅示意）

| 阶段 | 实际需求 | capacity | 实际对象 | maxPoolSize |
|---|---:|---:|---:|---:|
| 初始 | 0 | 2 | 2 | 128 |
| 需求增长 | 6 | 8 | 6 | 128 |
| 高负载 | 45 | 64 | 45 | 128 |
| 需求下降 | 8 | 32 | 20 | 128 |
| 恢复空闲 | 0 | 2 | 2 | 128 |

初始 minIdleSize=2。示意中 capacity=64 不代表创建 64 个对象，45 个真实需求只需要相应资源及允许的少量 idle；实际数在缩容期间可以暂时超过 capacity。无业务需求时即使内存完全空闲也不能扩大 capacity。

## 3. 动态容量算法（需求驱动、快扩慢缩）

### 3.1 扩容

保留已有 borrowedCount、waitingBorrowers、周期峰值和历史均值统计，复用现有维护周期，不新增每池 Watchman。

候选计算：

```text
B = borrowedCount
W = 未满足的实际借用请求数（包含尚未计入 waitingBorrowers 的当前请求，禁止重复计数）
D = max(B + W, 本周期需求峰值, 有限历史需求)
F = demandFactor * pressureScale
desiredCapacity = min(maxPoolSize, max(effectiveMinIdle, ceil(D * F)))
growth = min(max(0, desiredCapacity - capacity), dynamicGrowthStep, budgetAllowedGrowth)
newCapacity = capacity + growth
```

这是候选控制式，不要求精确复刻 ThreadPool 的 CPU 公式。对正在借出的资源与真实等待者做保护：压力允许时至少能服务真实需求，不因预热系数减小而无限等待；严重压力可禁止新建，但不得阻止已有 idle 的复用和正常归还。结合 B + effectiveMinIdle 计算合理的空闲预热空间，最终一律 clamp 到硬上限/预算。

- 只有空闲不足、真实借用需求未满足且 capacity 成为瓶颈时，才触发快速扩容；历史峰值仅辅助平滑，不单独在无需求时抬高 capacity。
- capacity=0 的首个 borrow 必须可以尝试从 0 增长到至少 1（压力/预算允许时），不能等 30s validation tick。并发请求信号要覆盖尚未进入 Condition 的调用者；不能依赖 waitingBorrowers 已经入等待状态才触发。
- capacity 先增长，只提供创建资格。实际资源由 borrow 按需创建，或在允许范围内补 minIdleSize；**删除 insureTargetSize() 主动填满容量的语义和无用旧方法**。
- growthStep 采用内部受控动态步长（可参考现有容量、真实缺口与压力，低负载最少 1，高负载逐级增长），首版不新增必填公开配置。候选增长因子/单步上限需压测，不直接套用线程数量参数。
- 单次增长步长与单位时间/并发创建约束是不同概念。并发 borrow 不得通过重复 CAS 连续无节制增长到硬上限；采用轻量合并增长、短时间窗口或已有控制信号节流，不因控制窗口令首个请求等待维护周期。限制实际 in-flight create、预热批次、失败重试，避免一次性拨号/内存分配风暴。
- 容量增长不预留全部内存或全局连接数；真实创建前再次检查资源压力与共享预算。已有容量余量也不能绕过严重压力的创建闸门。

### 3.2 缩容

- 根据当前需求和近期峰值下降、持续空闲、ResourcePressure 增高逐步降低 capacity，普通低需求使用滞回/连续样本和 idleTimeout，避免瞬间抖动。
- 降低 capacity 后立即禁止超出新窗口的创建；先销毁安全可退休的多余 idle，或按既有 idleTimeout/回收批次逐步 trim；borrow/recycle 不得因超 cap 而误杀正在使用的资源。
- 正常情况下向 minIdleSize 回落；严重内存压力可临时降低有效 minIdle 及 capacity。压力恢复后先由真实需求驱动增长，不因压力解除立即填满旧峰值容量。
- 可选 closeObjectOnLeak / RETIRE_LEAKED 保留，独立于容量缩减；按 generation CAS 退休泄漏资源，默认 false。不能把正常长借用误判为缩容对象。

## 4. 硬上限与并发正确性

### 4.1 配置上下限

- ObjectPool.Config 与 setter 校验 maxPoolSize>=1、0<=minIdleSize<=maxPoolSize，负值和矛盾配置必须明确拒绝或明确 clamp（首选构造/设置 min 时拒绝不合法值，不静默抬高 max）。手动降低 max 到 min 以下时需定义并原子应用一致的 min/cap，或拒绝并要求调用方先调整 min。
- 删除构造时 Math.max(minIdle, maxPool) 对显式硬上限的反向抬高；RPC/UDP 调用方类似 Math.max(min, max) 的配置归一化一并核查，不能在上层绕过用户 cap。
- 同样审计 ThreadPool minIdle/init/normal/compensation/max/global budget 的配置冲突与乘法/加法溢出；硬上限不被最小值反向抬高。用户自建 ThreadPool 保留原正常关闭能力。超大显式配置是否允许由业务与预算决定，不人为规定所有对象池相同绝对数量。
- ObjectPool 可设置很大的 max（例如小对象 10000），不代表会增长到该数；真正昂贵资源的 cap 必须依据业务/压测，不能仅因内存空闲而无界增长。所有算术安全 clamp，防止 int/long 溢出、NaN 和无限系数。

### 4.2 单一资源准入路径

reserveSlot 成为所有真实创建的唯一容量/压力/预算准入点；doCreate、doCreateIdle、insureMinIdle、维护补池与按需借用全部走同一约束。借用路径中原 size<maxPoolSize 判断同步迁移到 capacity/增长触发，不能仅改维护逻辑。

- 保证并发 reserve、capacity 缩减、setMaxPoolSize、close 之间的线性化；不能只读 volatile capacity 后 CAS totalCount 并宣称绝不会越界，因为缩容可在两步间发生。优先复用轻量锁或打包原子状态，在创建/配置调整慢路径实现，评估 rollback/recheck 的清晰契约。
- 创建槽先预留后工厂执行，工厂/网络等待不持有容量或 registry 锁；创建失败、重复对象、异常、迟到、关闭、发布竞态均释放一次本地及可选共享预算。
- 对缩容前已合法预留的 in-flight 资源明确接纳规则：允许完成但不得再发新槽，或发布前退休多余资源；不能漏计或重复销毁。关闭/代次失效时不得发布。
- 压力闸门/预算恢复、capacity 增长、归还、关闭时唤醒等待者，遵守原 borrow deadline；无新资源时不能忙轮询或无限等待，不影响 Netty EventLoop/WheelTimer 非阻塞约束。
- 保留低分配 Lease/raw 语义与已知 raw ABA 边界；普通 idle hit/recycle 不增加共享预算获取、对象大小扫描或系统资源采样。

## 5. 资源压力与对象大小识别

### 5.1 默认不要求识别对象大小

沿用已确认的 ResourceWatchman / ResourcePressure 分层：
- CpuWatchman 直接重命名迁移为 ResourceWatchman，不兼容旧类/方法，不保留 facade；一个控制线程，复用 CPU 采样、唤醒与已有 ThreadPool 调度。
- ResourcePressure 提供统一只读缓存接口，按独立周期采样 CPU、Heap、容器内存；网络层可贡献 Direct Memory/连接/FD 信息，core 无 net/Netty 依赖。
- ObjectPool 用需求 + 内存压力；NetObjectPool 用同一 capacity 机制加 CPU 预热限制、网络创建耗时/失败退避及可选共享资源预算；不根据网卡空闲带宽直接扩容。
- 默认通过小批量按需创建、后续压力反馈、硬上限与 in-flight 限制适配不同资源大小。不要在 borrow/recycle 热路径计算大小。缓存未知/过期时退回保守需求策略及硬预算，不视为内存完全空闲。

### 5.2 对象大小识别能力与局限

| 方法 | 识别范围 | 决策 |
|---|---|---|
| JDK Instrumentation.getObjectSize | 对象浅大小，非完整 retained size | 可用于诊断，不进入默认控制器、不强制 Agent |
| JOL / 对象图遍历 | 布局及可达对象的近似大小，含共享引用口径问题 | 仅离线/测试 |
| 反射递归遍历 | 近似对象图，成本高且难准确归属 | 不实现 |
| 批量创建前后内存差 | 特定环境的平均成本估计，受 GC/JIT/allocator/其他分配干扰 | Benchmark 辅助 |
| 业务提供估计 | 可反映已知 buffer 或连接等典型成本 | 可选低成本配置 |

例如持有 1MiB byte[] 的包装对象，其 shallow size 并不包含数组；Netty direct buffer、Socket 内核缓冲区、Channel pipeline、FEC/加密状态、动态流量缓存更无法由 getObjectSize 单独估计。共享资源不能在每个对象上重复计费。不新增第三方依赖、不引入自动 retained-size 分析器。

### 5.3 可选 estimatedObjectBytes（候选 API）

```java
// ObjectPool.Config candidate; optional, default unknown
estimatedObjectBytes = 0L;
```

0 表示未知，使用默认压力反馈；正数表示业务提供的单资源估算值，负数非法。估算参数不是精确内存计费，也不自动提高 maxPoolSize。先验证是否值得实现；不能为该可选能力引入复杂通用内存管理器。

如果存在可信的资源池可分配内存预算，则按估算成本限制真实新建：

```text
estimatedAdditionalObjects = floor(availablePoolBudgetBytes / estimatedObjectBytes)
allowedGrowth = min(demandGap, hardMaxGap, growthStep, estimatedAdditionalObjects)
```

注意区分允许容量和实际对象：仅提高 capacity 不意味着内存已经分配。真正创建前进行共享预算 reserve，创建失败/销毁完成按实际所有权 release；多个池不能各自重复使用同一份可用内存。若没有可信共享字节预算，只把估算用于诊断或保守的扩容辅助，不将其伪装成严格内存上限。

不使用全部系统空余内存作为 pool 预算；容器 768 MiB 含 OS/JVM/线程栈/direct/socket 等，保留安全余量。不根据 heap 的 freeMemory 单独估算整机可用空间，不强制 System.gc。对象实际成本随生命周期变化，压力反馈与硬上限仍必须存在。

## 6. NetObjectPool 与多池预算

- 单池 capacity 和 maxPoolSize 继承 ObjectPool；额外资源预算属于网络业务分组（RPC clients、UDP leases、TCP warm ready/in-flight 等），不同资源成本不强行同权。
- V5 已确认 UDP key cap=64（可配置）严格限制已发布 + 在途 key；达到上限且无空闲可淘汰池时返回 null，走非池化 SlowPath，绝不强制销毁活跃 Session。每池默认 max=32，因此仅池内理论上限 2048，不等同实际连接数或整个进程 FD 上限。
- 共享计数/创建预算优先在资源创建/销毁路径实施，避免普通借用增加全局锁/CAS。若需要覆盖非池化路径，必须覆盖其完整生命周期；预算默认值由真实低资源压测决定。
- 维护 TCP WarmPool 专用一次性交付队列与已有全局预算（64 ready / 8 in-flight 基准），不为对齐 capacity 语义强行迁移到 ObjectPool。
- 保留 R6 Registry 锁外创建、关闭代次、网络成功/取消所有权、非阻塞借用与真实 idle timeout 修复；不重构协议业务。

## 7. Finalizer 与其他不变项

本轮不重新增加复杂 Finalizer 保障。沿用 V5：删除 FinalizationPermit 与预留准入，保留固定 0..2 懒加载 daemon、有限队列、有限非阻塞重试、限频日志；内部清理与用户通知分离。极端所有执行线程永久阻塞时不追求绝对通知交付，但不允许内部资源或 SERIAL 链永久卡死。Global/Net 公共 shutdown 已有保护，不新增兼容机制。

TransportCore V4 稳态 TCP 回环吞吐约 -8.1% 属仓库 ADR 记录，先同机同 JDK8 交替 A/B 复测，核对预热/Trace/JIT/GC/CPU 调度，不将变化归因到未经验证的代码。保留纯 TCP TransportCore 及删除旧 TCP 类的既有决定。

## 8. 实施顺序

本补充与 V5 主计划协调，不重复实施：

- [x] Phase A（V5 Phase 0）：确认实际源码和所有 maxPoolSize/minIdle/target/insureTargetSize 调用点、测试及基准，确定容量 API 与计数语义。
- [x] Phase B（V5 Phase 1–3）：按主计划先完成 R6 网络生命周期、Registry hard cap 与 Finalizer 精简，防止错误所有权影响容量统计。
- [x] Phase C（V5 Phase 4）：ResourceWatchman / ResourcePressure 合并，旧 API 直接删除；配置上下限校验；ObjectPool capacity 初始化、reserveSlot、按需增长、缓慢缩容、移除全量预热 `insureTargetSize()`。
- [x] Phase D（V5 Phase 5）：NetObjectPool 复用 capacity，增加共享 `ResourceBudget`（含 `Socks5UpstreamPoolManager.udpLeaseBudget()`），实现可选 `estimatedObjectBytes` 保守上限；未引入独立采样器。
- [x] Phase E（V5 Phase 6，开发机 JDK 8 实测已完成；真实 Linux 1 vCPU / 768 MiB 整机容器验收与 `rss-21` 合并待独立环境/按需执行）：完整 JDK8 41 类测试通过（444 passed / 2 skipped / 0 failed）、同 JAR 交替 A/B 与 1-vCPU 低堆受限基准通过，已更新 `docs/reference` 与 `.memory` ADR。

## 9. 测试与验收

| 类别 | 必测场景 |
|---|---|
| 上下限 | min=0/max=1，min>max，超大数值，显式 cap 降低，最大容量 10000+ 且无需求时不增长 |
| 动态增长 | 首次 borrow 不等待维护周期；单线程/多线程突发需求；连续增长受控；capacity 增长不主动填满 |
| 缩容 | 持续低负载/严重压力；idle 逐步回收；在借资源不误关；归还后恢复容量 |
| 并发 | reserve 与 cap 调整、close、factory failure、重复对象、迟到、在途创建、预算归还 |
| 压力 | 低/中/高/严重、未知/过期、短暂峰值、恢复滞回；无压力无需求不扩容 |
| 成本 | 默认未知不依赖 Agent；估算值有效性；共享预算不重复计费；实际 native/socket 成本独立观测 |
| 网络 | 多 key 上限、慢拨号、失败退避、非池化 fallback、EventLoop/timer 不阻塞、TCP warm 专用队列不退化 |
| ThreadPool | 原正常/补偿/全局硬预算及 CPU 调度；共享池 shutdown 拒绝；自建池正常关闭；五项便利 API |
| 性能 | ObjectPool raw/Lease TPS、B/op、borrow P95/P99、首次扩容延迟、真实创建次数和内存峰值；TransportCore A/B |

重点验证压力反馈本身不增加 hot path 开销：普通 idle hit 不读系统文件、不遍历对象图、不分配快照、不获取共享内存/连接预算；只在新建、增长、维护、必要 trim 时读取缓存。对比 V4，分别测无压力稳定负载、突发扩容、长时间空闲、内存压力及恢复，记录 CPU/RSS/heap/direct/FD、GC、线程数、资源实际创建/销毁和等待时延。JDK8 实际运行测试使用 -DskipTests=false -Dmaven.test.skip=false；不以 SNAPSHOT 发布成功替代测试。

## 10. 边界与待定参数

本次是根据对话与固定基线源码制定的补充计划，不是实现。capacity 初始值、增长步长/冷却、压力阈值、采样周期、共享预算及 estimatedObjectBytes 的最终 API 均需实测决定；本文示例不是生产默认配置。没有独立运行 Java8 编译、测试或性能压测。硬上限、按需创建、capacity 与实际对象数量分离、旧 Watchman 无兼容层为已明确的设计方向。
