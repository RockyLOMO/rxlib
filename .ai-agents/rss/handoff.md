# RSS 交接

## 多上游分流、传输性能和 UDP 可靠性

- 目标见[实施计划](../../docs/plan/20261227-rss-transport-performance-and-udp-reliability-plan.md)。本轮用户将 rx-linux ↔ vps247 公网测量和混载合计限制为一次 600 秒。构建和回归串行，避免本机 CPU 饱和。
- 基线为 master `d6b419005`，RPC 前为 `4c241a50d`。原临时制品已找到，分别从源码重建。保留 UDP-first、TCP 接管和自动恢复，保持 WEAK、FEC 和生产网络配置。
- 主要改动在 `util/rss` 的用户路由与 DNS、`net/transport/core` 的确认计数、发送预算与开流生命周期、`net/socks` 的 UDP 出口、`net/rpc` 和 `core/ObjectPool`。配置见 [RSS 传输](../../docs/rss-transport.md)。
- 已确认补洞累计 ACK 重复计段、可靠预留误拒和取消后晚到的 UDP 出口未关闭。公网整轮零回包的归因仍需证据。
- 实施提交见 master `2966d0b8f` 及之前各专项，rss-21 `418838a45` 打包。双 JDK 专项各 303 项通过，模块回归存在分组复测、JDK 8 专项和 JDK 21 临时证书提供方差异。未做发布。详情见[测试与基准 §15](../../docs/test-benchmarks.md#15-2026-12-27--rss-多上游传输可靠性与公网对照)。
- 600 秒窗口 `rxperf-271226-2201` 已用完并清理，两端生产状态未变。禁止复用本次预算重跑。公网短样本未接近 Hy2，直连四流缺测，256 B 318/400，8 KiB 35/80（含零收轮）。本机临时记录在 `T:\TEMP\ai\20261227\rss-transport`。
- 后续先对齐 19900/udp 接收队列、EventLoop 消费和重传，区分大包分片与回程超窗。需要另行安排独立资源和压测预算。保持单一传输内核、现有安全和 FEC 默认值，不凭短样本改生产参数。
