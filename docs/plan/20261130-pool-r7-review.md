# V5 Pool R7 Review 与精简加固计划（2026-11-30）

- 审查基准：[c5d62dc](https://github.com/RockyLOMO/rxlib/commit/c5d62dcfa79318e7a477284461ecf65c108e06bc)（up thread v5），对比 V5 计划提交 26b8a46。
- 本轮静态审查：最新提交涉及 38 个文件（以 Git compare 为准），重点检查 ObjectPool、ResourcePressure、ResourceWatchman、ThreadPool、Tasks、NetObjectPool、Socks5UpstreamPoolManager 及网络资源生命周期。
- 目标：保留 V5 架构，仅收尾预算正确性、采样有效性和异常边界；优先低 CPU、低分配、低内存、稳定性。JDK8 master，rss-21 按既有规则 merge master；真实 Linux 1 vCPU / 768 MiB 整机仍需验收。
- 本次仅文档，不代表问题已经修复；R7 风险基于静态代码路径，未独立复现竞态。源码链接固定于审查 SHA。

## 1. V5 完成情况与不变项

| 内容 | 结论 |
|---|---|
| CpuWatchman -> ResourceWatchman | 已迁移，无旧兼容 facade |
| ResourcePressure | 已实现只读统一资源快照，独立指标时间戳；综合有效期仍需修正 |
| ObjectPool | 动态 capacity 与实际对象数分离，删除 insureTargetSize 全量预热，min/max 校验 |
| 动态扩容 | 默认 demandFactor=2，step=clamp(1,8,ceil(max(1,capacity)*0.5))；HIGH/UNKNOWN 减半；20ms 突发合并，单池在途 2..8 |
| estimatedObjectBytes | 已实现，内存预算仅近似，见 R7-01 |
| NetObjectPool | 复用 capacity，新增共享总量/在途预算与创建指标 |
| UDP Registry | 默认 key cap=64，已发布+在途占位，锁外创建，关闭代次，全部活跃时非池化 SlowPath；默认池内共享 lease 256 / in-flight 16 |
| 网络所有权 | 成功/取消分离、单所有者清理、deadline 改进；保留既有行为 |
| 非阻塞借用 | tryBorrowLease 已新增，仍有退休路径边界 |
| idleTimeout | 删除 10s 下限；远端 idle hint 校验已接入 |
| Lease | isValid/isRetired；保留 closeObjectOnLeak 默认 false 与 generation-safe RETIRE_LEAKED |
| Finalizer | 删除许可证/接纳期预留；固定 0..2 daemon、1024 队列、256 pending retry、10 次重试 |
| ThreadPool | 保持 Global/Net 共享预算、CPU+需求、Managed Blocking、禁止外部 shutdown；五项便利 API 保留 |
| TransportCore | 仓库记录 10 轮 A/B；保留原安全、传输和专用 TCP WarmPool 架构 |

一个 Watchman、一份只读资源接口、各 Pool 独立决策；没有需求不扩容；动态容量不可抬高硬上限。Finalizer 不恢复许可证，也不为极端永久阻塞增加线程。

## 2. R7-01 [P1] estimatedObjectBytes 重复使用快照预算

位置：[ObjectPool.reserveSlot L1740–1773](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/core/ObjectPool.java#L1740-L1773)，canAttemptCreateNow L1163–1214。

现状 remaining = budgetBytes - inFlight * estimatedObjectBytes。budgetBytes 是全局快照，inFlight 是单池计数。A/B/C 三池均读到 100 MiB 可用预算时，理论上可能重复使用至 300 MiB（仍受各自数量 cap 等约束）。单池创建结束 inFlight 下降而采样未刷新时也可重复使用同一份余额；乘法需防溢出。

建议：优先将 estimatedObjectBytes 明确降为辅助判断/保守提示，不把 availablePoolBudgetBytes 命名或文档描述为严格可分配字节额度。不新增复杂全局内存计费系统；保留硬上限、压力反馈、数量及并发创建预算。若未来确有严格字节预算需求，必须共享预留、覆盖采样间隔及创建/销毁生命周期，明确与真实 heap/direct/native 的口径。当前不默认实施该扩展。

测试：同快照两个以上池并发、单池连续快速创建、大估算值溢出、未知/过期样本。验证不会将估算值宣传为严格内存保证，真实硬约束仍有效。

## 3. R7-02 [P1] 共享在途预算满时借用可能忙循环

位置：[ObjectPool.canAttemptCreateNow L1163–1214](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/core/ObjectPool.java#L1163-L1214)、pollSharedIdleNanos L1334–1376；[NetObjectPool.ResourceBudget L109–148](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/net/NetObjectPool.java#L109-L148)。

remainingAllowance 只看总资源数；tryAcquireCreate 还检查共享 in-flight 上限。例：总量 cap=256、已用32、在途 cap=16、当前在途16。reserveSlot 失败后进入 pollSharedIdleNanos，canAttemptCreateNow 仍返回 true，立即回到 borrowConf，再反复尝试创建，可能消耗单核 CPU 直到共享创建完成或 deadline。

建议统一 AdmissionBudget 的可创建快检语义（总量 AND 在途），真正 reserve 仍以原子准入为准；快检与 reserve 之间的竞争失败须有有限等待/退避。跨池共享额度恢复可复用已有低成本有界等待或信号，不引入每池控制线程，不在 EventLoop/WheelTimer 等待。避免高频全局广播。

测试：不同池共享 in-flight=1，慢 factory 持有额度，另一池等待；断言 CPU/尝试次数有界、释放后继续、超时/关闭及时、无资源或许可泄漏；并测总量耗尽和配置变更。

## 4. R7-03 [P1] 紧急 ThreadPool 信号可能长期饿死内存采样

位置：[ResourceWatchman.runControlCycle L781–792](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/core/ResourceWatchman.java#L781-L792)。

sampleResourceMetricsIfDue 仅在 !anyUrgentSignal 时运行（首次 heap sample 例外）。持续需求信号时，内存采样可被长期延迟，恰在扩容压力最大时丢失资源信息，回退 UNKNOWN 也不能等价于可靠安全水位。

建议保留快速 CPU/Managed Blocking 优先，增加最大推迟期限；到期必须执行至少必要的内存采样，慢 OS 文件采样可分批/错峰，若实测阻塞控制线程则复用既有执行器单次在途刷新，禁止无限积压和新增专用线程。具体期限按采样成本实测。

测试：连续 urgent signal 跨过 memory stale 窗口，确认 heap/container 采样仍可推进，ThreadPool 响应延迟不过度增加，慢 provider 无任务堆积。

## 5. R7-04 [P1] Linux cgroup 路径与层级限制不完整

位置：[ResourceWatchman L249–270](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/core/ResourceWatchman.java#L249-L270)、containerLimitBytes/containerUsedBytes。

当前固定探测 /sys/fs/cgroup/memory.max、memory.current 和 v1 /sys/fs/cgroup/memory/memory.limit_in_bytes、memory.usage_in_bytes。独立 cgroup namespace 中可能正确；systemd、嵌套 cgroup、非独立 namespace 中不一定是当前进程实际路径，可能读取宿主或上级指标而遗漏进程实际限制。

建议启动时解析 /proc/self/cgroup 与 /proc/self/mountinfo，匹配 v1 memory controller/v2 mount root，定位实际进程 cgroup，考虑有限父级约束及对应 usage，计算最紧压力/余量，不把不同层级 limit 和 usage 任意拼接。路径缓存，低频刷新限额与用量；不可用/异常标记 UNKNOWN，不把宿主余量当容器余量。无 Linux 文件时正常降级。保持低开销、无第三方依赖。

测试：v1/v2、systemd slice、嵌套 mount root、父级有限/子级无限、路径不可读、Windows fallback；真实受限 Linux 容器核对 cgroup 数值与实际限制。

## 6. R7-05 [P1] 综合内存有效期可被其他新样本掩盖

位置：ResourcePressure.Snapshot.isMemoryFresh/effectivePoolBudgetBytes；[ResourceWatchman.publishSnapshot L1019–1090](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/core/ResourceWatchman.java#L1019-L1090)。

memSampleNanos 取 container/heap/direct 等时间戳最大值，cached*Valid 只表示此前采样成功；新 heap 样本可能掩盖过期 container 样本。availablePoolBudgetBytes 实际来自 container 或 heap/direct，不能由另一个指标的新时间戳续期。

建议先按指标各自有效期过滤，再计算综合压力；预算来源与时间戳独立，过期则未知或切换可信来源。限制值和用量都需有效；不可用不伪造空闲。连续高压力样本确认只计实际相关新样本，不因其他指标刷新重复计数旧样本。不要新增复杂层次。

测试：新 heap + 旧 container、预算来源切换、单项失效/恢复、CPU 快速刷新不续期内存、滞回；确认过期预算不能继续被使用。

## 7. R7-06 [P1] SERIAL 极端失败分支仍可能留无主链

位置：[ThreadPool.advanceSerialChainBoundedOnTimer L3070–3087](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/core/ThreadPool.java#L3070-L3087)。

后继提交失败且目标池/Timer 无法继续调度时，pendingCount--，只有 queue.isEmpty 才将 running=false；若仍有排队任务，可能留下 running=true 但无执行/重试所有者的链。这主要是自建池关闭、Timer 关闭或重试提交失败等边界，不是正常 Global/Net 运行路径。

建议只修复链推进/终止所有权，不恢复 FinalizationPermit、不增加 Finalizer 线程。确认不存在正在执行的同 ID 任务后，有界推进到合法后继或终止剩余无主节点；每次 timer 工作量有界，避免递归无界、批量用户回调和重复推进。极端通知失败仍可按 V5 约定记录，但内部链、资源不得永久悬挂。

测试：多后继、跨池 SERIAL、目标自建池关闭、timer retry 失败、三重饱和、取消节点批次、恢复后同 ID 再提交；无并行越序、无残留 chain。保留已确认的极端通知交付边界。

## 8. R7-07 [P2] tryBorrowLease 非阻塞契约不完整

位置：[ObjectPool.tryBorrowLease L2096–2148](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/core/ObjectPool.java#L2096-L2148)、doRetire L1692–1728、NetObjectPool.tryBorrowLease。

idleLock.tryLock 避免入口阻塞，但发现过期或无效资源时同步 doRetire，可能再次加锁、执行 destroyHandler、唤醒与提交维护；循环可能扫描多个无效资源。仅保证 validate/activate 快速不足以保证 EventLoop-safe。

建议明确契约：普通 tryBorrowLease 是 idle-only、不等待资源、不创建，但回调及退休路径仍可能阻塞。确需 IO-safe 路径时，采用有限扫描/快速 miss，退役对象安全移交现有维护执行器，明确所有权、拒绝时清理和队列界限，不让失效对象重新被借用。也可禁止 IO 线程调用直到具备完整契约。无需新线程。

测试：慢 destroyHandler、idleLock 竞争、多个过期对象、维护拒绝、关闭竞态，确认 IO 延迟和资源所有权。

## 9. R7-08 [P2] 网络创建反馈目前只观测

位置：[NetObjectPool L195–220](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/rxlib/src/main/java/org/rx/net/NetObjectPool.java#L195-L220)。

createLatencyEwmaMillis、consecutiveCreateFailures、createFailureCount 已采集，但未直接控制共享拨号预算。暂不引入复杂自适应控制器。保留现有在途 cap 和失败退避，观察真实慢上游、失败、恢复期间的拨号频率与借用延迟；有稳定证据再采用简单限速/退避反馈。并发 EWMA 只作近似观测，不宣称精确统计。

## 10. 性能与测试证据（仓库 ADR，非独立复测）

| 指标 | V4 | V5 |
|---|---:|---:|
| ObjectPool raw（5轮 A/B 中位数） | 2.46M ops/s, 0 B/op | 2.47M ops/s, 0 B/op |
| ObjectPool lease | 2.43M ops/s | 2.39M ops/s |
| tryBorrowLease | — | 3.24M ops/s |
| 首次 capacity 0->1 | — | P50 12.6us / P95 40.1us / P99 99.1us |
| TCP 264B 回环（10轮 A/B 中位数） | 7870 req/s | 7687.5 req/s（-2.3%） |
| TCP P50 | 113us | 120.5us |
| TCP P95 | 194.6us | 194.2us |
| TCP P99 | 258.6us | 252.6us |
| TCP direct / GC | 12MiB / 0 | 12MiB / 0 |

当前 raw 热路径零分配方向正确。TCP 本次 V4/V5 中位数差异低于原 5% 调查阈值，分布重叠，P95/P99 基本稳定；不能证明之前 V3->V4 的 -8.1% 全为调度波动。暂不重构 TransportCore。

ADR 自报 JDK 8 test-compile 通过；Core 222/222，独立 Agent 7+4/11，Network 211 passed / 2 pre-existing skipped / 0 failed。Windows 1-vCPU 受限堆测试不代替真实 Linux 768MiB 整机。审查时 [Actions 46379189677](https://github.com/RockyLOMO/rxlib/actions/runs/46379189677) SNAPSHOT 发布成功，非完整测试证明。

## 11. 实施顺序、影响与回滚

1. R7-02：先消除共享在途预算空转；确定性并发测试。
2. R7-03/04/05：采样不饥饿、真实 cgroup、来源有效期，保持单 Watchman 与原 ThreadPool 调度。
3. R7-01：明确估算软约束，不重复宣称硬字节预算；避免额外全局计费复杂度。
4. R7-06：修复 SERIAL 无主链，不增加 Finalizer 保障层。
5. R7-07：明确非阻塞契约、必要时有界退休移交；R7-08 暂观测。
6. JDK8 全量编译与相关测试、原 raw/Lease 与 TCP A/B、真实 Linux 1 vCPU / 768MiB 低资源验收。不得用发布 CI 替代测试。

涉及文件见各项定位；不引入新旧 API 兼容 facade、不改变公开业务协议、安全策略及五项便利 API；若调整 tryBorrowLease 契约须更新 reference。性能敏感普通借还不查询 OS、不计算对象图、不增加共享预算 CAS；修改集中在真实创建、维护、失败和采样慢路径。风险：采样延迟、预算饥饿、退休任务拒绝、SERIAL 越序/泄漏，须逐项验证。

后续代码小步独立 commit，失败按原因修复；回滚单个加固 commit 并重新验证原 V5 行为，不回滚到更早架构或恢复旧许可机制。此次只提交文档，未运行 Java 测试、竞态复现或容器实测；所有新阈值、精确实现仍待验证。
