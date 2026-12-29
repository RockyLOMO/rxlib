# rxlib 文档导航

文档按 **架构与参考 / 测试记录 / 当前计划与 Review / 历史归档** 分类。当前 API 见 `reference/`，设计与验收历史见 `.ai-agents/` ADR；历史计划不可覆盖最新源码与待修复 Review。

## 1. 介绍文档（Architecture & Reference）

- [org.rx.net 整体架构介绍](net-architecture.md)（含高清架构图 [PNG](org-rx-net-architecture.png) / [SVG](org-rx-net-architecture.svg)）
- [自适应线程池与资源池全景图](rxlib%20自适应线程与资源池全景图.png)，合并版 [rxlib-adaptive-thread-pool-panorama-merged.png](rxlib-adaptive-thread-pool-panorama-merged.png)（对照 [ThreadPool](reference/ThreadPool.md) / [ObjectPool](reference/ObjectPool.md)；图中数字以参考手册和源码为准）
- [RSS Client / Server 配置参考手册](rss-config.md)（`conf.yml` 分层编排、路由与子集分流、`start.sh` / CLI 参数全量说明）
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

- [R7 Review 与加固计划（2026-11-30）](plan/20261130-pool-r7-review.md)：当前优先修复项、静态证据、测试和回滚。已落地的 V5 契约在 [ThreadPool](reference/ThreadPool.md) 与 [ObjectPool](reference/ObjectPool.md)。

### RSS / 网络演进

- 双 NAT、NodeRegistry 与 RRP RAW 的现行说明在 [punch.md](reference/net/punch.md)。未完成验收在 [roadmap](roadmap-plan.md)。
- [RSS 职责收口与 DNS 53 修复计划](plan/20261130-rss-dns-routing-refactor.md)：待实施。不要把其中的 `RssRouter` / `RssUpstreamManager` 当成现行入口。
- Round 4 未关闭的 FAST 实际加密、UDP Group 幂等/身份/配额、TCP Warm Pool 和 capabilities 缓存，写在 [roadmap](roadmap-plan.md) 的「Round 4 未关闭缺陷」。`maxTcpPools` 插入路径已收口，验收用例未单独跑过。2026-11-28 第一轮 Review 里仍有效的全局限速 deferred 和 SS 用户限速验收也在 roadmap §6。

## 4. 历史归档

- [Pool V2–V5 历史索引](archive/pool-design-history.md)：原始 Review、V2/V3/V4 计划及合并前 V5 原文均固定 SHA 链接，避免过期方案与当前计划并列。
- [Thread/Timer ADR](../.ai-agents/thread_and_timer.md) 与 [Memory/Pool ADR](../.ai-agents/memory_and_pool.md)：实际演进及测试记录。
