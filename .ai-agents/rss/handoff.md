# RSS 交接

## 多上游分流、传输性能和 UDP 可靠性

- 目标见[实施计划](../../docs/plan/20261227-rss-transport-performance-and-udp-reliability-plan.md)。本轮用户将 rx-linux ↔ vps247 公网测量和混载合计限制为一次 600 秒。构建和回归串行，避免本机 CPU 饱和。
- 基线为 master `d6b419005`，RPC 前为 `4c241a50d`。原临时制品已找到，分别从源码重建。保留 UDP-first、TCP 接管和自动恢复，保持 WEAK、FEC 和生产网络配置。
- 主要改动在 `util/rss` 的用户路由与 DNS、`net/transport/core` 的确认计数、发送预算与开流生命周期、`net/socks` 的 UDP 出口、`net/rpc` 和 `core/ObjectPool`。配置见 [RSS 传输](../../docs/rss-transport.md)。
- 已确认补洞累计 ACK 重复计段、可靠预留误拒和取消后晚到的 UDP 出口未关闭。公网整轮零回包的归因仍需证据。
- 下一步按计划核对双 JDK 回归、分支关系、制品及受限公网窗口。正式记录见[测试与基准](../../docs/test-benchmarks.md)。
