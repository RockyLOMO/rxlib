# 资源池与内存管理演进

<details>
<summary><b>[2026-04-13] ObjectPool adaptive refill</b></summary>

> **原始文件**: objectpool_adaptive_refill_71749666.plan.md
> **创建日期**: 2026-04-13

---
name: ObjectPool adaptive refill
overview: 为 ObjectPool 的 RefillTask（insureMinSize）增加基于最近 1 分钟 borrow 频率的自适应预热机制，使 pool 在高负载时主动补充更多空闲对象，低负载时回退到 minSize。
todos:
  - id: add-fields
    content: 新增 borrowAccumulator (LongAdder), borrowSamples (long[12]), sampleIndex, demandFactor 字段及 setter
    status: completed
  - id: borrow-increment
    content: 在 borrow() 成功路径增加 borrowAccumulator.increment()
    status: completed
  - id: refactor-insure
    content: 将 insureMinSize() 重构为 insureTargetSize(int target)，保留 insureMinSize() 兼容调用
    status: completed
  - id: validnow-sampling
    content: 在 validNow() 末尾增加滑动窗口采样逻辑，计算动态 targetSize 并调用 insureTargetSize()
    status: completed
  - id: unit-test
    content: 编写 ObjectPoolAdaptiveRefillTest 覆盖基线、自适应预热、负载回落、边界场景
    status: completed
isProject: false
---

# ObjectPool 自适应补充（Adaptive Refill）

## 现状分析

当前 [ObjectPool.java](rxlib/src/main/java/org/rx/core/ObjectPool.java) 的补充逻辑非常简单：

```137:147:rxlib/src/main/java/org/rx/core/ObjectPool.java
    void insureMinSize() {
        while (size() < minSize) {
            IdentityWrapper<T> w = doCreate();
            if (w != null) {
                recycle(w);
            } else {
                break;
            }
        }
    }
```

`validNow()` 周期性调用 `insureMinSize()`，只保证池中对象数不低于 `minSize`。无法感知实际负载，导致：
- 高负载时：borrow 频繁触发 `doCreate()`（慢路径），增加延迟
- 低负载时：已经正确（维持 minSize 即可）

## 设计方案

### 核心思路：滑动窗口采样 + 动态目标水位

```mermaid
flowchart LR
    borrow["borrow() 成功"] -->|"increment"| adder["LongAdder"]
    validNow["validNow() 周期触发"] -->|"sumThenReset"| bucket["borrowSamples 环形数组"]
    bucket -->|"sum all"| rate["borrowRate / period"]
    rate -->|"* demandFactor"| target["targetSize"]
    target -->|"max(minSize, min(maxSize, target))"| refill["insureTargetSize()"]
```

### 1. 新增字段（ObjectPool 类内）

| 字段 | 类型 | 说明 |
|---|---|---|

- `borrowAccumulator` (`LongAdder`) -- 热路径计数器，borrow 成功时 increment，零竞争
- `borrowSamples` (`long[]`, 大小 `SAMPLE_COUNT = 12`) -- 环形缓冲区，每次 `validNow()` 写入一个采样值
- `sampleIndex` (`int`) -- 当前写入位置
- `demandFactor` (`double`, 默认 `2.0`, getter/setter) -- 预热系数，表示预热多少个 validationPeriod 周期的需求量

常量 `SAMPLE_COUNT = 12`，默认 `validationPeriod = 5s`，窗口约覆盖 60 秒。

### 2. borrow() 热路径改动（最小化）

在 `borrow()` 方法成功返回前（第 294 行 `return wrapper.instance` 之前），增加一行：

```java
borrowAccumulator.increment();
return wrapper.instance;
```

`LongAdder.increment()` 在热路径上接近零开销（striped cells，无 CAS 竞争）。

### 3. validNow() 采样与动态目标

在 `validNow()` 末尾（当前第 178 行 `insureMinSize()` 处）替换为：

```java
// 采样：将本周期累积的 borrow 次数写入环形缓冲区
borrowSamples[sampleIndex] = borrowAccumulator.sumThenReset();
sampleIndex = (sampleIndex + 1) % SAMPLE_COUNT;

// 计算最近窗口内总 borrow 数
long totalBorrows = 0;
for (long s : borrowSamples) {
    totalBorrows += s;
}

// 动态目标 = max(minSize, min(maxSize, ceil(avgPerPeriod * demandFactor)))
double avgPerPeriod = (double) totalBorrows / SAMPLE_COUNT;
int targetSize = Math.max(minSize, Math.min(maxSize,
        (int) Math.ceil(avgPerPeriod * demandFactor)));

insureTargetSize(targetSize);
```

### 4. insureMinSize() 重构为 insureTargetSize(int target)

```java
void insureTargetSize(int target) {
    while (size() < target) {
        IdentityWrapper<T> w = doCreate();
        if (w != null) {
            recycle(w);
        } else {
            break;
        }
    }
}
```

保留 `insureMinSize()` 作为兼容方法，内部调用 `insureTargetSize(minSize)`。构造函数中的初始预热仍调用 `insureMinSize()`。

### 5. demandFactor 的 setter

```java
public void setDemandFactor(double demandFactor) {
    this.demandFactor = Math.max(0, demandFactor);
}
```

`demandFactor = 0` 时退化为纯 `minSize` 行为（关闭自适应）。

### 6. toString() 增加可观测性

在 `@ToString` 覆盖范围内，`borrowSamples` 和 `sampleIndex` 默认会被 Lombok 包含，`validNow()` 的注释掉的 log 行可以取消注释或在 debug 级别打印 `targetSize`。

## 行为示例

假设 `minSize=2, maxSize=20, validationPeriod=5s, demandFactor=2.0`：

- **低负载**：过去 1 分钟 borrow 12 次 -> avgPerPeriod = 1.0 -> target = ceil(1.0 * 2.0) = 2 -> 等于 minSize，无额外预热
- **中等负载**：过去 1 分钟 borrow 120 次 -> avgPerPeriod = 10.0 -> target = ceil(10.0 * 2.0) = 20 -> 达到 maxSize 上限
- **突发负载**：某 5s 内 borrow 50 次 -> 下一周期 avgPerPeriod 迅速上升 -> 自动预热更多对象
- **负载回落**：borrow 减少 -> 旧采样被覆盖 -> target 自然下降 -> 超出 target 的空闲对象由 `idleTimeout` 机制淘汰

## 不影响的部分

- `doCreate()`, `doRetire()`, `doPoll()`, `recycle()` 逻辑完全不变
- `idleTimeout` 淘汰机制继续生效（负载下降时自然回收多余对象）
- `leakDetectionThreshold` 不受影响
- 构造函数签名不变，新字段有合理默认值

## 测试计划

编写 `ObjectPoolAdaptiveRefillTest`：
1. **基线测试**：`demandFactor=0`，验证行为与原来一致（只保持 minSize）
2. **自适应预热测试**：短时间内高频 borrow/recycle，手动触发 `validNow()`，验证 `size()` 上升到合理值
3. **负载回落测试**：停止 borrow，多次触发 `validNow()`，验证 targetSize 回落到 minSize（超出部分由 idleTimeout 淘汰）
4. **边界测试**：验证 target 不超过 maxSize，不低于 minSize


</details>


<details>
<summary><b>[2026-05-04] ObjectPool 修改验证与后续计划</b></summary>

> **原始文件**: ObjectPool-review-plan.md (来自 docs/plan)
> **创建日期**: 2026-05-04

# ObjectPool 修改验证与后续计划

## 背景

用户要求验证 `ObjectPool` 的修改，并更新本计划文档。

本次采用 **高性能模式（Netty 底层网络编程）**。当前项目强制基线仍为 Java 8，验证重点放在对象池状态机、并发归还、创建失败退避、资源释放、可观测性，以及对网络池化场景的影响。

## 当前结论

`rxlib/src/main/java/org/rx/core/ObjectPool.java` 当前实现已经覆盖上一轮 review 中的主要修复点：

- `ObjectConf` 状态机包含 `IDLE / BORROWED / RETIRED / VALIDATING`。
- `recycle()` 先通过 `BORROWED -> VALIDATING` CAS 获取归还所有权，只有 CAS 成功线程才执行 `validateHandler` 与 `passivateHandler`。
- `validNow()` 校验 idle 对象前先切到 `VALIDATING` 并从 shared idle 队列摘除，避免 borrow 与后台 validate 并发作用同一对象。
- `borrow()` 在 `createHandler` 持续失败或 duplicate 创建失败时调用 `backoffCreateFailure()`，避免 borrowTimeout 内 tight loop。
- `doCreate()` 与 `doCreateIdle()` 的 duplicate object 分支会释放预占 slot，并调用 `tryClose(wrapper)`。
- `demandFactor` 已是 `volatile double`，满足 setter 与后台 `validNow()` 并发可见性。
- `lookupKey FastThreadLocal` 在查找后通过 `finally` 清空，降低长生命周期线程强引用保留风险。
- `threadLocalCache` 只作为 L1 hint，归还对象仍进入 shared idle，borrow 命中 hint 后仍需 `IDLE -> BORROWED` CAS。
- `closeObjectOnLeak=false` 为默认值，泄漏检测默认只记录指标，不强制关闭 borrowed 对象。
- 诊断指标已包含 `active.count`、`target.total.count`，并保留兼容旧名 `target.count`。
- 支持 `setName(String)` 给对象池添加诊断 tag，便于多池实例区分。

本轮复核确认过一个 P1 问题：`doCreateIdle()` 遇到 duplicate object 时只回滚计数并返回 `null`，没有记录失败冷却状态。该问题会让 `validNow()`、`insureTargetSize()`、`insureMinIdle()` 与 `triggerMinIdleMaintain()` 后续再次触发 idle 创建，导致同一个错误 `createHandler` 在短时间内被多次调用。

当前已完成修复：idle 预热/维护创建路径新增 100ms 失败冷却。`doCreateIdle()` 的 duplicate、validate failed、异常路径会设置冷却；`insureMinIdle()`、`insureTargetSize()`、`triggerMinIdleMaintain()` 在冷却期内跳过补建；idle 创建成功后清除冷却。borrow 直接创建路径仍使用原有 `backoffCreateFailure()`，避免把借用热路径和后台 idle 维护冷却强耦合。

## 已核对文件

- `rxlib/src/main/java/org/rx/core/ObjectPool.java`
- `rxlib/src/test/java/org/rx/core/ObjectPoolTest.java`
- `rxlib/src/test/java/org/rx/net/socks/Socks5SessionPoolTest.java`
- `docs/reference/ObjectPool.md`

## 已验证命令

### ObjectPool 单元测试

```powershell
mvn -pl rxlib -Dtest=ObjectPoolTest test
```

结果：

- `Tests run: 34`
- `Failures: 0`
- `Errors: 0`
- `Skipped: 0`
- `BUILD SUCCESS`

说明：

- 测试日志中出现的 `Object has already in this pool` 与 `doCreate error` WARN 是用例主动覆盖 duplicate object 与 create failure 分支，属于预期日志。
- 修复后完整 `ObjectPoolTest` 已稳定通过本轮回归。

### duplicate idle 单用例复核

```powershell
mvn -pl rxlib -Dtest=ObjectPoolTest#testDuplicateIdleCreatedObjectIsClosedAndRetiredByValidation test
```

结果：

- `Tests run: 1`
- `Failures: 0`
- `Errors: 0`
- `Skipped: 0`
- `BUILD SUCCESS`

结论：

- P1 duplicate idle 维护路径反复补建问题已修复。
- 该用例修复前单独运行失败，修复后单独运行通过。

### Socks5 session pool 回归

```powershell
mvn -pl rxlib -Dtest=Socks5SessionPoolTest test
```

结果：

- `Tests run: 4`
- `Failures: 0`
- `Errors: 0`
- `Skipped: 0`
- `BUILD SUCCESS`

说明：

- 该用例覆盖网络侧 session pool 使用路径，可作为 ObjectPool 修改后对 SOCKS 池化场景的轻量回归。

## 当前测试覆盖

`ObjectPoolTest` 当前已覆盖：

- 基础 borrow / recycle / validate 生命周期。
- 创建失败后恢复。
- 创建持续失败退避：`testCreateHandlerContinuousFailureBackoff()`。
- duplicate borrowed 创建拒绝与关闭：`testDuplicateCreatedObjectIsClosedOrRejectedCleanly()`。
- duplicate idle 创建关闭并在 validate 后 retire：`testDuplicateIdleCreatedObjectIsClosedAndRetiredByValidation()`。
- shared idle 与 ThreadLocal hint 可见性。
- stale ThreadLocal cache 不借出 retired 对象。
- close / dispose 唤醒等待 borrower。
- leak detection 默认不关闭 borrowed 对象。
- borrow / recycle / validNow / close race 压力 smoke：`testStressBorrowRecycleValidateAndCloseRace()`。

## 风险评估

### 并发与状态机

当前 `recycle()` 的状态所有权已经收紧，重复 recycle 或并发 recycle 只有一个线程能进入 `VALIDATING` 并执行 handler。该修复降低了重复 passivate、重复释放 ByteBuf / Channel 关联资源、重复清理 UDP lease 的风险。

仍需继续关注：

- handler 内部不得阻塞 EventLoop。
- handler 内部不得执行不可重入的重复释放逻辑。
- 若池对象封装 Netty `ByteBuf`，必须由调用方保证引用计数成对释放。

### 创建失败退避

`backoffCreateFailure()` 当前使用 `LockSupport.parkNanos()` 做 1ms 到 100ms 的退避，并在检测到中断后抛出 `InterruptedException`。这能避免 `createHandler` 持续失败时 CPU tight loop。

仍需继续关注：

- 连续失败时 WARN 日志可能较多，生产环境应结合日志采样或指标告警。
- 如果 `createHandler` 失败原因来自远端不可达，应通过池外熔断或上游摘除处理，不能只依赖对象池退避。

### duplicate object 语义

当前 duplicate 分支会关闭 `createHandler` 返回的重复对象。这是对错误 `createHandler` 的防御，但如果 `createHandler` 违规返回仍被业务持有的池内对象，关闭动作可能影响正在使用的对象。

结论：

- 保持当前防御逻辑。
- 文档必须明确：`createHandler` 必须返回全新对象，不得返回已在池内或仍被业务持有的对象。

新增确认问题：

- 修复前：`doCreateIdle()` 的 duplicate 分支没有设置失败冷却。
- 修复前：`insureTargetSize()` 收到 `null` 会退出当前 while，但不会阻止后续 `validNow()` 或 `triggerMinIdleMaintain()` 再次进入。
- 修复前：`doRetire()` 在非 disposing 场景会触发 `triggerMinIdleMaintain()`，当 duplicate 分支关闭了已有 idle 对象后，validate retire 会进一步放大补建重试。
- 影响：不会直接借出重复对象，但会造成短时间重复创建、重复 WARN、额外 close 调用和 CPU/日志噪声。

已完成修复：

- 增加 `volatile long idleCreateBackoffUntilNanos`。
- 增加 `IDLE_CREATE_FAILURE_BACKOFF_NANOS = 100ms`。
- `doCreateIdle()` 发生 duplicate、异常或 validate failed 返回 `null` 前记录短暂冷却。
- `insureMinIdle()`、`insureTargetSize()`、`triggerMinIdleMaintain()` 在冷却期内直接跳过补建。
- idle 创建成功后清除冷却。
- `borrow()` 的直接创建路径继续使用现有 `backoffCreateFailure()`，不要把 borrow 热路径和后台 idle 维护冷却强耦合。

### ThreadLocal hint

当前 L1 ThreadLocal 只是 hint，不再隐藏 idle 对象，功能正确性已通过测试覆盖。

剩余风险：

- Netty EventLoop 等长生命周期线程可能短期保留 retired `ObjectConf` 引用，直到下一次 borrow 清理或线程结束。
- 当前测试已覆盖 stale hint 不会被借出，后续压测可继续观察内存保留。

### 泄漏检测

默认 `closeObjectOnLeak=false` 是更安全的方向，避免后台扫描关闭仍被业务持有的 borrowed 对象。

如果显式开启 `closeObjectOnLeak=true`：

- 这是破坏性强制回收。
- RPC / Socks / UDP 调用方必须能承受连接、session 或租约被后台关闭。

## 可观测性要求

生产或压测环境建议至少监控：

- 堆外内存占用，特别是 Netty direct memory。
- 池总数：`rx.object_pool.size.count`。
- 空闲数：`rx.object_pool.idle.count`。
- 活跃数估算：`rx.object_pool.active.count`。
- 等待借用线程数：`rx.object_pool.waiting.count`。
- borrow timeout 次数：`rx.object_pool.borrow.timeout.count`。
- 创建与销毁次数：`created.count`、`retired.count`。
- 动态目标总容量：`rx.object_pool.target.total.count`。
- 连接数、吞吐、平均延迟、P99 / P999 延迟。
- 泄漏告警与 close-on-leak 次数。

## 后续建议

1. 对 RPC pool、Socks session pool、UDP lease pool 分别做长时间压测，观察 direct memory、连接数、timeout、retired 与 P99 延迟。
2. 将 Remoting pool 模式纳入稳定 CI 回归；如仍有冷启动 1s 时序抖动，应增加预热或放宽测试超时。
3. 将 `doRetire(wrapper, action)` 的 magic int 替换为 Java 8 兼容的 `static final int` 常量，降低后续日志和指标误分类风险。
4. 如生产日志中 create failure WARN 过密，再增加日志采样或按池名聚合告警。

## 结论

本轮 P1 问题已修复：duplicate idle 创建失败现在会触发 idle 维护路径冷却，不再在短时间内被 `validNow()`、`insureMinIdle()` 或异步维护任务反复补建。

当前验证结论：`ObjectPoolTest` 与 `Socks5SessionPoolTest` 均通过。下一阶段可以进入 RPC / Socks / UDP 真实场景压测与 CI 稳定性回归。


</details>

---

<details>
<summary><b>[2026-11-28] ObjectPool 状态机、租约、自适应并发采样与生命周期全面加固（OP-01 ~ OP-12）</b></summary>

> **原始审查文档**: `docs/threadpool-objectpool-review-20261128.md`
> **落盘日期**: 2026-11-28

### 核心架构演进

1. **重复实例零破坏保护与 `CREATING` 阶段（OP-01 / OP-08）**：
   - 新增 `ObjectConf.CREATING = 4`，`doCreate` / `doCreateIdle` 先校验非 null 并经 `conf.putIfAbsent` 原子注册再执行生命周期回调；
   - 发现重复实例时严禁对原在用/空闲对象执行 `activate`/`validate`/`passivate`/`close`，仅释放预留槽、告警与冷却；
   - `doRetire(ObjectConf<T>, int)` 以精确 `conf.remove(c.wrapper, c)` 作为全局唯一退休/扣减容量/关闭回调所有权凭证，配合 `disposing` Dekker 双边检查彻底消除关闭竞态，并用常量替代 magic int（OP-11）；删除无读使用方的 `liveHead`/`scanCursor`/`liveLock` 双向循环链表。
2. **代次化原子状态机与可选 `Lease<T>` 句柄（OP-02 / OP-06）**：
   - `ObjectConf` 使用单 `AtomicLong stateAndGen` 打包 `(generation << 3) | state`，每次进入 `BORROWED` 递增 `generation`；
   - 新增 `borrowLease()` 与 `ObjectPool.Lease<T> implements AutoCloseable`（幂等 `close()`/`recycle()`/`discard()`，精确代次保护防 ABA，支持跨线程归还），保留旧 `borrow()`/`recycle(T)` 零额外分配接口；
   - `closeObjectOnLeak=true` 扫描双读 `stateAndGen` + `borrowTime`，使用带代次 CAS 原子推进到 `RETIRED`，防止误杀已归还并重新借出的新代次对象。
3. **时间戳语义分离与独占校验顺序（OP-03）**：
   - 拆分 `createTime`、`idleSinceTime`、`borrowTime`、`stateTime`；`validNow()` 健康检查放回空闲时 `refreshIdleSince = false` 不刷新 `idleSinceTime`；
   - `validNow()` 先 CAS 切入 `VALIDATING` 并 `removeSharedIdle` 取得独占权，再按 `maxLifetime`（优先于 `minIdleSize`）-> `idleTimeout` -> `overCapacity` -> `validateHandler` 顺序精确判定。
4. **基于并发需求峰值的自适应预热（OP-04）**：
   - 新增与 `BORROWED` 状态迁移严格配对的 `borrowedCount` 与 `periodPeakDemand` / `peakDemandSamples[12]`，以 `borrowed + waiting` 峰值驱动“快扩慢缩”（有并发用 `ceil`，无并发回落用 `floor`），消除高频串行借还导致的池容量膨胀；保留 `borrowSamples` 用于借用次数监控。
5. **去实例级 ThreadLocal 泄漏、非阻塞维护、纳秒预算与动态缩容（OP-05 / OP-07 / OP-09 / OP-10 / OP-12）**：
   - 移除 `threadLocalCache`，共享 LIFO 栈提供热点局部性；`lookupKey` 改为全 JVM 共享的 `static final FastThreadLocal<IdentityWrapper<Object>>`；
   - `triggerMinIdleMaintain()` 改用 `Tasks.tryExecute()` 非阻塞提交，拒绝/异常立即复位 `minIdleMaintaining` 并记 `rx.object_pool.maintain.rejected.count`，绝不影响已成功的 `borrow()`；
   - `borrowTimeout` 全程使用单调 `deadlineNanos` 纳秒预算；
   - `setMaxPoolSize` 扩容即时唤醒等待者，缩容主动 `trimExcessIdle()` 并在 `recycle()` 时自然退休超容归还对象。

</details>

---


<details>
<summary><b>[2026-11-29] ObjectPool V2 状态机可见性、线性化借出、Lease 迁移与精简加固（OP-01 ~ OP-07）</b></summary>

> **设计文档**: `docs/threadpool-objectpool-v2-hardening-plan.md`
> **落盘日期**: 2026-11-29
> **基线分支**: `master`（strict JDK 8, OpenJDK 1.8.0_504）

### 核心架构演进

1. **OP-01（元数据发布前 happens-before 可见性）**：
   - `ObjectConf` 新增独占中间态 `ACQUIRING = 5`；所有进入 `IDLE` / `BORROWED` 的状态发布（`CREATING/VALIDATING -> IDLE`、`CREATING -> BORROWED`、`IDLE -> ACQUIRING -> BORROWED`）均在发布 CAS 之前写入 `idleSinceTime` / `borrowTime` / `t` / `stateTime`，杜绝并发 `validNow()` 扫描读到旧时间戳导致误回收或误报泄漏，且热路径零额外对象分配。
2. **OP-02 / OP-06（借出线性化、中断退出与超时边界）**：
   - `borrowConf()` 在 `validateHandler` 返回后重新校验 `disposing` / `isClosed()` / `conf.get(c.wrapper) == c` / 精确 `stateAndGen` 及剩余 `deadlineNanos`：池关闭则立即退休并拒绝交出；超时但对象健康则经 `recycleLease` 干净归还空闲并抛出 `TimeoutException`；校验回调捕获中断并抛出非受检异常或返回 `false` 时立即退休对象并退出循环，杜绝在借对象遗失与超时前空转。
   - 新增 `ObjectPool.currentBorrowRemainingMillis()` 向同步连接/握手回调（如 `Socks5UpstreamPoolManager` UDP associate）暴露剩余超时预算。
3. **OP-03 / OP-05（构造期固定维护池与合并有界重试）**：
   - 删除运行时 `setMaintainExecutor` 切换；`maintainExecutor` 与周期校验句柄 `future` 改为 `final`（新增构造重载接受 `maintainExecutor`，默认 `Tasks.pool()`；RPC / SOCKS5 池构造时直接传入 `Sockets.scheduler()`）。
   - `triggerMinIdleMaintain()` 饱和拒绝后改用单一合并 `minIdleRetryFuture` 在 `Tasks.timer` 上做有界退避重试（最多 4 次，实际补建始终在 `maintainExecutor` 执行），并在 `dispose()` 时显式取消，消除残留定时任务与标志卡死。
4. **OP-04 / OP-07（高风险网络池 Lease 迁移与删除破坏性强制关闭）**：
   - `RpcTransportClientPoolImpl` 与 `Socks5UpstreamPoolManager.UdpLeasePool` 迁移至 `pool.borrowLease()`，基于 `IdentityWrapper` 追踪在借租约并在归还/异常路径调用 `lease.recycle()` / `lease.discard()`。
   - 删除破坏性 `closeObjectOnLeak` / `setCloseObjectOnLeak` 强制关闭策略，保留 `OBJECT_POOL_LEAK` 指标与 30s 限频告警，异常资源由调用方通过 `Lease.discard()` 显式销毁。

### JDK 8 验证与热路径基准

- **单元测试**：`ObjectPoolHardeningTest`、`ObjectPoolTest`、`ObjectPoolRecycleOwnershipTest` 全部通过（覆盖 OP-01~07 全部确定性场景），关联网络回归 `RemotingTest`、`Socks5SessionPoolTest`、`Socks5ClientIntegrationTest`、`SocksProxyServerIntegrationTest` 全部通过。
- **JDK 8 热路径基准（200,000 次借还）**：`borrowLease()` + `close()` 耗时 `94.4 ms`（**2.12M ops/s**），`borrow()` + `recycle()` 耗时 `87.4 ms`（**2.29M ops/s**），`ACQUIRING` 状态与 `Lease` 封装仅约 35 ns/op 开销。
- **监控建议**：联动观测 `rx.object_pool.*`（`size`/`idle`/`borrowed`/`waiting`/`borrow.timeout`/`maintain.rejected`/`OBJECT_POOL_LEAK`）与 **JVM 堆外内存（Direct Memory）及 Netty `PooledByteBufAllocator` 占用**、连接与 Channel 生命周期指标。

</details>

---

<details>
<summary><b>[2026-11-29] ObjectPool V3 真实租约凭证防 ABA 与借用截止时间全链路收敛（R4-OP-01 ~ R4-OP-03）</b></summary>

> **设计文档**: `docs/threadpool-objectpool-v3-asynctrace-plan.md`
> **落盘日期**: 2026-11-29
> **基线分支**: `master`（strict JDK 8, OpenJDK 1.8.0_504）

### 核心架构演进

1. **R4-OP-01（移除 identity-map 伪迁移，改为每借用真实租约凭证防 ABA）**：
   - `RpcTransportClientPool` 新增 `ClientLease`（`client()` / `recycle()` / `discard()` / `close()`）与 `borrowLease()`，`RpcTransportClientPoolImpl` 删除 `borrowedLeases` 身份映射表及裸对象回退；`Remoting` 全请求/Facade/Ping 生命周期持有并归还精确的 `ClientLease`，彻底消除“A 借用 gen1 -> 归还 -> B 借用 gen2 -> A 迟到重复归还误摘除 B”的 ABA 风险。
   - `Socks5UpstreamPoolManager.UdpLeasePool` 删除 `activeLeases` 身份映射表，新增幂等 `BorrowedLease`（`AtomicBoolean released` 直接封装 `ObjectPool.Lease<Socks5UdpLease>`，无裸回退）；`SocksUdpUpstream.SessionHolder` 持有 `BorrowedLease` 贯穿异步会话生命周期与关闭回调（同时修复 `tryExecute` 拒绝路径的租约丢弃闭环）。
2. **R4-OP-02（精确三态剩余 deadline 传递与底层建连收敛）**：
   - `ObjectPool.currentBorrowRemainingMillis()` 精确区分三态：`-1L`（未设置借用超时）、`0L`（预算已耗尽，禁止回退默认完整连接超时）、`>= 1L`（剩余纳秒向上取整 `(remainingNanos + 999_999L) / 1_000_000L`）。
   - `TransportClient` 新增带超时的 `connect(ep, timeoutMs)` 与 `connectLocal(addr, timeoutMs)`；`RpcTransportClientPoolImpl` 与 `Socks5UpstreamPoolManager` 工厂均在 `remaining == 0L` 时快速失败、在 `remaining > 0L` 时以 `min(configured, remaining)` 约束连接/握手并在超时/异常时立即关闭/取消迟到完成的底层连接。
3. **R4-OP-03（并发关闭、中断标记保留与维护重试取消回归）**：
   - 补充并发 `borrowLease()` 与 `close()` 竞争零残留、校验/归还路径中断标记保留及 `minIdle` 重试取消确定性回归测试。

### JDK 8 验证与热路径基准

- **单测与集成**：`ObjectPoolHardeningTest`（含 R4-OP-02/03）、`ObjectPoolRecycleOwnershipTest`、`RpcLeaseAbaAndDualSaturationTest`（RPC `ClientLease` 跨代 ABA 与紧借用 deadline）、`SocksUdpLeasePoolAbaTest`（SOCKS `UdpLeasePool.BorrowedLease` 跨代 ABA）及全量 `Remoting` / `Socks5` 回归 **100% 通过**。
- **JDK 8 热路径基准（2,000,000 次借还）**：`borrow()` + `recycle()` **`2.34M ops/s`**，`borrowLease()` + `close()` **`2.46M ops/s`**（相对 V2 无回退）。
- **监控建议**：持续联动观测 `rx.object_pool.*` 与 **JVM 堆外内存（Direct Memory）及 Netty `PooledByteBufAllocator` 占用**、活跃连接/Channel 数量、借用超时率及 `discard` 销毁速率。

</details>

---
