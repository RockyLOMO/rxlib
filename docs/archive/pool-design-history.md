# Pool V2–V5 历史设计与 Review 索引

本索引归档已经被后续版本替代的计划，不把旧方案作为当前实施要求。完整历史原文均固定在提交 [c5d62dc](https://github.com/RockyLOMO/rxlib/commit/c5d62dcfa79318e7a477284461ecf65c108e06bc)，可从 Git 历史恢复，不丢失原始设计、源码定位、测试与风险记录。

当前入口：[ThreadPool 参考](../reference/ThreadPool.md)；[ObjectPool 参考](../reference/ObjectPool.md)；[R7 待修复](../plan/20261130-pool-r7-review.md)；[Thread/Timer ADR](../../.ai-agents/thread_and_timer.md)、[Memory/Pool ADR](../../.ai-agents/memory_and_pool.md)。V5 合并计划已收进这两份参考和 R7，全文在 [`ec80efa1`](https://github.com/RockyLOMO/rxlib/blob/ec80efa19eb37e05e94f3b7dad0f2675d1d02338/docs/pool-v5-resource-pressure-hardening-plan.md)。

| 历史原文（固定 SHA） | 主要决策及现行归属 |
|---|---|
| [2026-11-28 ThreadPool/ObjectPool Review](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/docs/threadpool-objectpool-review-20261128.md) | 初始死锁、队列许可、租约 ABA、维护拒绝与缩容审查；历史风险以最新 R7/实际源码为准 |
| [Adaptive ThreadPool V2](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/docs/adaptive-threadpool-v2-plan.md) | Global/Net 双池、CPU+需求、共享预算、快扩慢缩、Managed Blocking；保留于当前 ThreadPool 参考 |
| [V2 精简与正确性加固](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/docs/threadpool-objectpool-v2-hardening-plan.md) | 删除旧提交模式、有限等待和拒绝策略；保留关键不变式，后续恢复可选泄漏强退 |
| [V3 AsyncTrace](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/docs/threadpool-objectpool-v3-asynctrace-plan.md) | JDK8 CF/ForkJoin Trace、五个便利 API 保留；以参考文档和 ADR 为准 |
| [V4 ObjectPool/NetObjectPool](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/docs/objectpool-netobjectpool-v4-refactor-plan.md) | 通用 Lease、薄网络层、可选强退、Transport Core 统一、TCP WarmPool 专用队列；Finalizer 预留机制已由 V5 删除 |
| [V5 动态准入容量补充原文](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/docs/objectpool-v5-dynamic-capacity-plan.md) | capacity、按需创建、硬上限、资源成本估算；已完整合并至 V5 §7 与测试矩阵 |
| [V5 主计划合并前原文](https://github.com/RockyLOMO/rxlib/blob/c5d62dcfa79318e7a477284461ecf65c108e06bc/docs/pool-v5-resource-pressure-hardening-plan.md) | 保留原 R6 修复与设计上下文；旧 targetSize 预热语义已废弃 |
| [V5 合并计划删除前全文](https://github.com/RockyLOMO/rxlib/blob/ec80efa19eb37e05e94f3b7dad0f2675d1d02338/docs/pool-v5-resource-pressure-hardening-plan.md) | 已收进 ThreadPool / ObjectPool 参考；未关闭项在 R7 |

## 当前有效原则

- Global/Net 双共享池，外部 shutdown 禁止；用户自建池正常关闭；保留五项便利 API。
- ResourceWatchman 统一采样、ResourcePressure 只读接口；旧 CpuWatchman 不保留兼容层。
- ObjectPool 动态 capacity 与实际资源数分离，maxPoolSize 硬上限；NetObjectPool 复用通用池；TCP WarmPool 保留专用一次性交付队列。
- RETIRE_LEAKED 可选、默认 false；Finalizer 固定有界、无预留许可证，内部状态终结与用户通知分离。
- 当前未闭环风险、真实 Linux 1 vCPU / 768 MiB 整机验收归口 R7；不得因历史计划标记已实施而宣称所有竞态已验证。
