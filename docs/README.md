# rxlib 文档导航

文档按 **架构与参考 / 测试记录 / 当前计划与 Review / 历史归档** 分类。当前 API 见 `reference/`，设计与验收历史见 `.memory/` ADR；历史计划不可覆盖最新源码与待修复 Review。

## 1. 介绍文档（Architecture & Reference）

- [org.rx.net 整体架构介绍](net-architecture.md)（含高清架构图 [PNG](org-rx-net-architecture.png) / [SVG](org-rx-net-architecture.svg)）
- [RSS 内置跳传输与配置说明](rss-transport.md)
- [WoW 直连端点与 DDNS 运维说明](rss-wow-endpoint.md)
- 模块参考手册（`reference/`）：
  - 网络：`reference/net/`（[core](reference/net/core.md) · [transport](reference/net/transport.md) · [rpc](reference/net/rpc.md) · [socks](reference/net/socks.md) · [udp](reference/net/udp.md) · [udp2raw](reference/net/udp2raw.md) · [dns](reference/net/dns.md) · [nameserver](reference/net/nameserver.md) · [http](reference/net/http.md) · [flow-control](reference/net/flow-control.md) · [support](reference/net/support.md) · [punch](reference/net/punch.md) · [ntp](reference/net/ntp.md)）
  - 基础与并发：`reference/`（[ThreadPool](reference/ThreadPool.md) · [ObjectPool](reference/ObjectPool.md) · [WheelTimerShutdown](reference/WheelTimerShutdown.md) · [Config](reference/Config.md) · [DistributedId](reference/DistributedId.md) · [EDB](reference/EDB.md) · [IO](reference/IO.md) · [Nx](reference/Nx.md) · [Util](reference/Util.md)）

## 2. 测试文档（Benchmarks & Test Records）

- [网络传输与协议历史测试/基准记录](test-benchmarks.md)（2026-11-24 ~ 2026-11-27 历次吞吐、延迟、丢包、CPU/内存基准及淘汰方案对照）
- [SOCKS / Shadowsocks / UDP 测试场景索引](test/SocksScene.md)

## 3. 当前计划与 Review（Roadmap & Pending Design）

- [未来规划与待实现事项](roadmap-plan.md)（仅保留未落地项、线上待验收项与演进思路）

### Pool / 并发

- [R7 Review 与加固计划（2026-11-30）](plan/20261130-pool-r7-review.md)：当前优先修复项、静态证据、测试和回滚。
- [V5 Pool 合并设计](pool-v5-resource-pressure-hardening-plan.md)：ResourceWatchman、动态 capacity、网络预算和 R6 生命周期设计；开发机已实施，R7 及真实 Linux 整机验收未闭环。

### RSS / 网络演进

- [NodeRegistry、NAT 打洞与 TCP Relay 计划](noderegistry-nat-relay-plan.md)：详细设计与验收要求。
- [2026-11-28 rxlib Review](rxlib-review-20261128.md)、[RSS Launcher Round 4 Review](rss-launcher-round4-review-20261128.md)：保留完整审查证据和安全要求；状态以 roadmap、源码及后续记录核对，不自动判定全部完成。

## 4. 历史归档

- [Pool V2–V5 历史索引](archive/pool-design-history.md)：原始 Review、V2/V3/V4 计划及合并前 V5 原文均固定 SHA 链接，避免过期方案与当前计划并列。
- [Thread/Timer ADR](../.memory/thread_and_timer.md) 与 [Memory/Pool ADR](../.memory/memory_and_pool.md)：实际演进及测试记录。
