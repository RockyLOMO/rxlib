# rxlib 未来规划与待实现计划（Roadmap）

> 阅读状态（2026-11-30，master `ec80efa1`）：下文 `[x]` 只表示该轮编码、当时的双 JDK 回归和文中引用的公网短测已经落地。Round 4 未关闭缺陷见本文「Round 4 未关闭缺陷」。DNS 职责收口仍是待实施，见 [plan/20261130-rss-dns-routing-refactor.md](plan/20261130-rss-dns-routing-refactor.md)，不要把 `RssRouter` 写成现行入口。Pool 现行契约见 [ThreadPool](reference/ThreadPool.md) 与 [ObjectPool](reference/ObjectPool.md)；未修复项见 [R7](plan/20261130-pool-r7-review.md)。双 NAT 现行行为见 [punch.md](reference/net/punch.md)，未完成验收见本文「双 NAT 未完成验收」。

> 本文档仅记录**尚未实现、待验证或未来规划**的演进事项与设计思路。2026-11-28 第一轮、第二轮（P1 §3–§5，提交 `29bd0e65`..`0c47859f`）与第三轮（P1 §8–§12，提交 `3044e7c5`..`927475a6`）的工程落地项——含 Nameserver 强制认证 v2 AEAD 与共享 `NodeRegistry` 子系统会话隔离、具体会话 UDP 路径绑定、统一 `PathAttempt` 原子取消、`RendezvousService`/`PeerUdpPuncher` 资源预算、公开 `RrpServer`/`RrpClient` 空 token fail-closed、`EgressCodec` 恢复旧 HTTP 随机模板与局部继承修复、认证 fail-closed 与独立业务解压预算、**统一 `SecurityMode`（默认固定 `FAST` = `AES-128-GCM` + `HMAC-SHA256`）与 RSS 轻量握手（`HandshakeMode.LIGHTWEIGHT` 默认：纯 `plain` 无 AEAD 零 `RXTC`/零重放缓存，非 AEAD `plain+zlib`/增强模式经 SOCKS5 `0x8c` 零新增 RTT 捎带协商且 `AUTO` 零歧义）**、**`SocksRpcCapabilitiesCache` 单飞缓存 + `plain` UDP 私有 RSS 优先 RPC Relay Group（零专用 SOCKS5 TCP 控制连接）+ `UdpRelayGroupManager` 原子容量预留与幂等**，以及按需收缩的共享调度 TCP Warm Pool 与 `rpcMinSize=1`（支持 `0`）——均已完成编码、双 JDK 32 类 389 项 `PARANOID LEAK=0` 回归及公网高丢包 VPS A/B 实测，实测数据见 [测试与基准记录](test-benchmarks.md) §6–§8。本文件继续保留长期压测、外部载体/生产切换及 P2/P3 演进项。

---

## Unified Plan V3（Z1–Z6）与 RSS Native `weak` 专项修复（R0–R6）进展及剩余待办（2026-12-04）

- **Z1–Z6 + R0–R6 全量代码落地与双 JDK `PARANOID` 回归已通过（`master` `3258d3a8e`..`3145aecd8`，合入 `rss-21@e2e7630d2`）**：详见 [plan/20261202-rss-native-0rtt-transport-dns-core-unified-plan.md](plan/20261202-rss-native-0rtt-transport-dns-core-unified-plan.md)、[plan/20261203-rss-native-weak-performance-regression-and-stability-plan.md](plan/20261203-rss-native-weak-performance-regression-and-stability-plan.md) 与 [test-benchmarks.md §11–§12](test-benchmarks.md)。在 Z1–Z6 基础上，R1–R5 与长稳修复落地 22 个单因素提交：可靠发送原子准入、Native 冷启动幂等、EventLoop 批处理与合并 flush、KCP 重传旁路 FEC 与轻起步自适应 RS、Schur 补快速 RS 解码、SACK 感知在途控制、`onAppLimited`/近窗 minRTT/微突发平滑、plain-RPC 健康解耦、受管 `udp2raw` 租约续租/代际隔离、按需 512 端口 hop 池、`ResourceWatchman` Linux `/proc/meminfo` `MemAvailable` 修复与半关闭 `epoll_ctl ENOENT` 防护；双 JDK 677 用例回归全部 **`PARANOID LEAK=0`**（既有非本轮失败单列于 §12.5）。
- **`rssClient ↔ vps247` R6 验收与 60 分钟连续混载真机压测结果（[test-benchmarks.md §12](test-benchmarks.md)）**：
  - [x] **下载与 4 并发达标 C/D 80% 门槛 & CPU/流量降本**：3 轮交错主对照（`r6_acceptance_v7`）`N1-C` 下载 `1861.0 vs 2044.7 KiB/s`（**`91.0%`**、`1.30x`、`456.5 s/GiB`）、4×3M 并发 `2132.8 vs 2034.6 KiB/s`（**`104.8%`**、`1.33x`、`428.4 s/GiB`），单核 VPS CPU 较 R0（`3485 s/GiB`）下降 **`7.6×`**，线流量放大由 `3.74x` 降至 `1.30x`。
  - [x] **`L0/L1/N1` 同窗回归、UDP 冷启动与普通 UDP 独立保护**：Part B `N1-C` 达到 `L0` 的 `4.05×–5.08×`、`L1` 的 `2.07×–3.07×`（下载 `3138.1` / 上传 `2037.6` / 4×3M `3632.9 KiB/s`），冷/热 `ping` 降 `30.1%–34.6%`，`tcp_fallback_bytes=0 B`；普通 UDP 256B 与 8KiB 均 `100.0%`（0 重复）。
  - [x] **受管 `udp2raw` 与 512 端口 hop 全局池真机 Root 验收**：Part D1/D2 验证按需 `nftables` 属主/代际表、合并 `ip_local_reserved_ports`、`--cipher-mode none`、`0600` 临时密钥文件无 `-k` 泄漏与停服清理。
  - [x] **60 分钟连续混载稳定性验收（替代原 24h）**：`soak_60m.json` 完成 `242/242` 轮 0 失败（`2.364 GiB` SHA-256、UDP 256B `99.97%`、UDP 8KiB `99.92%`、DNS P50 `0.88 ms`、40 次受管 `udp2raw` 续租、`T+1806s` 受控黑洞 `tcp 0->1->0` 完整恢复），VPS `VmRSS` 稳态 `294–300 MiB`（零增长，注宿主 `960 MiB`）、FDs `51 -> 42`、CLI `FGC=0`、`0` OOM/LEAK/`epoll_ctl`。
- **仍未达成与留待后续的核心事项**：
  - [ ] **关闭 Part A 单流 6 MiB 上传 vs `H1-D` 80% 差距**：`r6_acceptance_v7` Part A 上传中位数 `987.9 vs 1982.6 KiB/s`（**`49.8%`**，未达 80% 门槛），实证根因为 `vps247` 默认内核 `net.core.rmem_max=212992` 导致高速上行触发 `1,341–3,085` 次 `UdpRcvbufErrors`；需进一步评估内核接收缓冲调优或上行微突发节流复测。
  - [ ] **P2 `daily`/`game-fec`/`game-replication` 专项对照与 `udpHop` 周期调优（T9）**。
  - [ ] **独立 `768 MiB` cgroup/VM 硬限隔离复测**及 3–5 固定种子 100 MiB 长流归档。

---

## RSS UDP-first（KCP + UDPspeeder RS）重构与第二轮 Review 加固进展（2026-12-01 ~ 2026-12-02）

- **第一轮重构 + 第二轮 Review 16 项加固已全量落地（`master` `06898b92`..`b4939c8c5`）**：详见 [plan/20261201-rss-udp-first-kcp-udpspeeder-plan.md](plan/20261201-rss-udp-first-kcp-udpspeeder-plan.md)、[plan/20261202-rss-udp-first-review-hardening.md](plan/20261202-rss-udp-first-review-hardening.md) 与 [rss-transport.md](rss-transport.md)。核心变更：源码内置 MIT KCP、Backblaze GF(2^8) RS 与 UDPspeeder Mode-1 FEC 分组管理（零新增运行依赖）；R1–R5 补齐原子 `RecoveryMemoryBudget` + KCP 接收背压与 probe RTT 采样修复、真正零预建 TCP 锚点的独立 UDP-first 会话（`RssUdpFirstSession`/`RssUdpFirstHub`/`RssUdpFirstChannel`）、4 阶段切换屏障、双向探测与瞬态 UDP 重建、half-close/FIN/RESET/fatal 生命周期、增强普通 UDP 接入共享路径与 UDP-over-TCP 兜底、统一 `FecEngineFactory`、`UdpPacingScheduler` + 动态 BDP 窗口（`512 -> 2048`）、删除 `TransportFlags.GFW`（`0x4000` 退役拒绝）、统一 `EgressConfig` 及 `FAST` fail-closed RPC 安全（关闭下文 Round 4 P1-01）。
- **双 JDK `PARANOID` 与真实公网 VPS 对比验收已通过（见 [test-benchmarks.md](test-benchmarks.md) §9–§10）**：
  - 双 JDK（Temurin JDK 8 / OpenJDK 21）全量 R1–R5 与既有核心回归 **`PARANOID LEAK=0`**；`rss-21` 合入并通过 OpenJDK 21 打包。
  - `rssClient ↔ vps247 (182.255.85.247)` 真实高丢包公网对比（~181 ms RTT、6.7% ICMP / 10.5% 原始 UDP 丢包）：新版 `weak` 10 MiB 单流达 **`1301.9–1445.0 KiB/s`**（旧版 Dec 1 RSS `weak` 仅 `29.4 KiB/s`、同窗 Hysteria2 `902.4 KiB/s`），活跃下载全程 `vps247:19900` TCP 连接数恒为 **`0`**；正常 UDP 100 PPS `weak`/`game-fec` 送达 **`99.5%`**（原始直连 `89.5%`、旧 `weak` `88.0%`，`0` 重复）；`nft` 冷 UDP 黑洞自动回退 TCP（1 MiB TCP 流 `SHA-256` 完整、普通 UDP-over-TCP `50/50 = 100%`）并在解除黑洞后恢复零 TCP 纯 UDP（`420.0 KiB/s`）；`1 vCPU / 960 MiB` VPS 峰值 `VmRSS 322 MiB`、`34` 线程。
- **尚未执行的长期/外置载体项（未完成）**：
  - [ ] 外部独立部署 `udp2raw` 与 `udpHop` 实机抓包对照（独立计量 `udp2raw` 外层字节与进程 CPU）。
  - [ ] 公网 3–5 个固定随机种子 **100 MiB 长流**多轮交错压测与双向 `nftables` 精确字节/CPU s/GiB 归档。
  - [ ] 真实 `1 vCPU / 768 MiB` 整机 **24h 长稳压测**（验证 32 MiB `RecoveryMemoryBudget`、堆外 Direct 内存与 FD 回收）。

---

## Pool / 并发当前工作入口（2026-11-30）

- [R7 Review 与精简加固计划](plan/20261130-pool-r7-review.md)：共享预算空转、采样与 cgroup 有效性、SERIAL 无主链、非阻塞边界等；尚待修复/复现。V5 已落地的容量、采样和终结器契约在参考手册里，不再单列一份设计计划。
- 真实 Linux 1 vCPU / 768 MiB 整机验收仍未执行。开发机 10 轮同 JAR A/B：V4 中位 `7,870 req/s`，V5 中位 `7,687.5 req/s`（`-2.3%`），P95 `194.2 vs 194.6 us`，P99 `252.6 vs 258.6 us`，`0 GC`，direct `12 MiB`。这不是整机验收，也不能用 `-Xmx192m` 代替。
- [历史 Pool 设计索引](archive/pool-design-history.md)。V5 合并计划原文在提交 [`ec80efa1`](https://github.com/RockyLOMO/rxlib/blob/ec80efa19eb37e05e94f3b7dad0f2675d1d02338/docs/pool-v5-resource-pressure-hardening-plan.md)。

## Round 4 未关闭缺陷

审查基线 [`55aff29f`](https://github.com/RockyLOMO/rxlib/commit/55aff29f563802463b38085de1e379c926c18a3d)。原文在 [`ec80efa1`](https://github.com/RockyLOMO/rxlib/blob/ec80efa19eb37e05e94f3b7dad0f2675d1d02338/docs/rss-launcher-round4-review-20261128.md)。下面是仍未勾完的要求和验收。没有证据证明某次生产会话已被窃听。顺序：P1-01，然后 P1-03 再 P1-02，然后 P1-04，P2-05，最后 P2-06。全部 P1 完成、无已知安全降级、双 JDK 回归和资源验收之前，不视为可发布。

### P1-01 FAST 枚举不等于已经加密（已于 2026-12-02 R5 `cf2dc538b` + `b4939c8c5` 关闭）

- [x] 盘点并迁完 RSS pooled/stateful client、server、嵌套 SOCKS carrier、Nameserver 复制、RRP、Rendezvous：移除 `RssServer` / `RssUpstreamManager` 旧 `GFW + CIPHER_BOTH`，统一走纯 TCP `RXTC` + `SecurityMode.FAST`（`AES-128-GCM + HMAC-SHA256`）+ `enableEncryption=true` + `EgressConfig`。
- [x] `TransportProtocol.verifyHelloAuth`/`verifyHelloAckAuth` 拒绝 null/空 secret；`TransportConfig.validateSecurity` 在 `Remoting.createFacade`（含 `minPoolSize=0`）、`Remoting.register`、`RpcTransportClientPoolImpl`、`TransportClient`/`TransportServer` 前置 fail-closed 校验；`RssRpcApp.resolveHost` 校验已认证加密 RPC 会话；`RssClient.hasConfigChanged` 检测 `@JSONField(serialize=false)` 密钥变更触发热更新。
- [x] 新增 `RssSupport.resolveRpcAuthSecret`/`deriveRpcAuthSecret`（域分离 HMAC-SHA256，禁止公开默认值）；`RssClientConf.rpcAuthSecret` / `nodeService.authToken` / `TransportConfig.authSecret` 均已 `@JSONField(serialize=false)` 脱敏，真实公网运行日志 `grep authSecret == 0`。
- [x] 端到端回归（`R5GfwCleanupEgressAndFastRpcTest`、双 JDK `PARANOID LEAK=0`）：覆盖 `NONE`/`ZLIB_STORED`/`HTTP` 对 Server `AUTO`、wire 抓包加密验证、错密钥/空密钥/重放/密文篡改拒绝、`minPoolSize=0` 活跃健康探测、`openUdpRelayGroup` 敏感操作与热更新检测。

### P1-02 UDP Group 并发幂等

基线是先读幂等缓存、分配资源、最后 put，没有在途 single-flight。相同请求的并发副本可能各自 bind，最后只缓存一个结果。现有重复请求测试是串行的。

- [ ] 已认证 principal + 结构化 requestId 做键。校验长度和规范化，避免拼接碰撞。相同 ID、不同参数必须拒绝。
- [ ] 有界 in-flight single-flight。唯一 owner 做分配，其他调用共享结果。不要拿全局锁 bind，也不要阻塞 EventLoop。一个 waiter 取消不能取消其他调用。
- [ ] 成功结果和活跃 Group 的生命周期一致。写明 TTL、关闭、过期、失败重试和容量满。不要为了新请求淘汰仍需幂等的活跃条目。异常、取消、晚到 bind 和 dispose 都要回收。
- [ ] 客户端一次逻辑 open 只用一个 requestId，重试复用它。不承诺跨重启 exactly-once。

验收：32 路相同已授权请求并发，全部指向同一 Group，实际 bind 只有一次。不同参数、不同 principal、丢响应重试、超时、取消、失败重试、关闭和上限都没有孤儿资源。

### P1-03 UDP Group 身份与配额

`clientId` 来自请求自己。open/add/remove/heartbeat/close 校验的是共享 RPC token，没有逐 Group 的 principal。持有 token 不等于可以操作别人的 Group。

- [ ] principal 来自认证上下文。`clientId` 只作声明或诊断。不能凭自报用户 ID 划用户边界，也不能用 socket 地址或 NAT IP 当身份。
- [ ] 创建、续租、扩容、移除、关闭和幂等返回都检查 owner。管理员跨 owner 要单独授权。认证失败不分配资源、不返回密钥。
- [ ] 同一 principal 的增减和删零必须在一次原子更新里完成。先减到 0 再 `remove` 会和并发 acquire 交错，使配额和实际组数不一致。
- [ ] 每个 Group 的 relay 上限要原子预留。全局 CAS 不能代替单 Group 上限。close 在 socket 真正关闭前释放配额时，要把 closing/reserved 算进硬上限。
- [ ] 默认 Group 4096、每 Client 256、Relay 8192 只是逻辑上限，不代表 768 MiB 机器承载得住。不要凭推测上调。

验收：同一 principal 的 0 到 1 交错；跨 owner 被拒绝；并发 add 不超过每 Group cap；三级预算打满后拒绝且不再打开 socket；失败、关闭和晚到回调后，实际 FD 与计数一起回到零。

### P1-04 TCP Warm Pool 生命周期

默认：pool key 64，全局 warm channel 预算 64，并发建连 8，维护调度全局共享。

- [ ] refill 在 `isClosed` 检查和入队之间仍可能把新 Channel 放进已关闭的池。入队后要重新校验，由成功 `remove` 的一方负责释放。borrow 不能交出已关闭或已淘汰 generation 的连接。
- [ ] 建连或认证超时后，Future 可能还没完成。要保留 connect/channel 引用，取消、关闭，并处理晚到成功。认证失败、超时、取消、拒绝和 dispose 都归还 inFlight 与 warm reservation，且只归还一次。
- [ ] `maxTcpPools` 的新 key 插入已在 `tcpRegistryLock` 内拒绝超额 put。128 个不同 key 并发、关闭后 FD 归零、空闲后取消调度、下一次需求能恢复，这些验收还没跑。已有 pool 的借用不要加全局锁。没有可淘汰 pool 时走冷连接，不阻塞数据面。

验收：poolCount、warm reservation、inFlight 都不超过上面的默认上限。按实际关闭状态统计，不以计数归零代替 socket 已关闭。保留冷连接、预热命中、用户/路由/安全模式隔离、自适应健康回调和合法半关闭。

### P2-05 capabilities 双缓存

`SocksUdpUpstream.forFacade` 和 `ForwardingSocksRpcContract.capabilitiesCache` 有两层。mismatch 可能只清外层，内层仍返回旧结果。`invalidateAll` 清 entries 时，在途 loader 仍可能事后写回。普通 capability 不是授权。

- [ ] 每个 facade/token 只留一份缓存。按 peer、凭据和 generation 隔离。正/负 TTL 有界。瞬时错误和认证异常不缓存。
- [ ] invalidate、断线、重启、热更和 mismatch 与 loader 发布用 generation 对齐。旧在途结果不能写入新 generation。失效后的新调用不加入旧 in-flight。
- [ ] in-flight 有界，不阻塞 EventLoop，不新增线程或定时器。RPC 不可用时 AUTO 的既有回落可以保留，但不能绕过必须保护的路径。

验收：并发第一次查询只打一次真实 RPC。执行中 invalidate、断线、热更、token 轮换之后，下一次请求必须重新查询。旧 loader 晚到不能覆盖新值。

### P2-06 低配与长稳验收

已有双 JDK 389 项和公网短测只证明功能覆盖和短连接字节下降，不证明交错、FD 生命周期或 768 MiB 长稳。lightweight 每组只有 10 次，部分 P50/P95 反而上升。Plain UDP Group 的 7/10 与 8/10 不能比较可靠性。VPS 短测整机峰值 414/960 MiB，不是 768 MiB / 1024 节点 / 24h。

- [ ] 真实 1 vCPU / 768 MiB 整机（含 OS），1024 节点，至少 24 小时。分开记注册节点、活跃 session、UDP Group 和 socket。超预算拒绝并可恢复，不 OOM。
- [ ] 记录 IP 字节、成功/失败/超时、P50/P95/P99/Max、CPU、cgroup/OS 峰值、FD 回收。加入连接风暴、断网、热更、密钥轮换和重连。固定 seed，多轮交错 A/B。
- [ ] Java 8 和 21、PARANOID、RSS/Core/SOCKS/RPC/Nameserver/RRP/SS。输出 commit、命令和 Surefire 数字。非 ByteBuf 泄漏单独看。
- [ ] 受保护 RPC 的成本单独记录。禁止为了旧性能跳过认证或加密。plain 零额外 Core 状态、`0x8c` 轻量协商、按需池和 UDP Group 复用保持。

## P1 · 近期优先（真机验收与运维切换）

### 1. 真实外部载体、多上游切换与长期 Linux Native `epoll` 验收
- **外部载体实机抓包**：覆盖 `RssFixedUdpEntry`（外部 `udpclient` + 外部 `udp2raw`）、`RssSocksCarrier`（嵌套 SOCKS5 如 Hysteria2 `CONNECT` + `UDP ASSOCIATE`），以及多上游混配下的故障切换、热切排空与回滚（统一 `EgressCodec` `NONE` / `ZLIB_STORED` / `HTTP` 与 Server `AUTO` 已于 2026-11-28 在高丢包 VPS `182.255.85.247` 完成实测）。
- **Linux `epoll` / `SO_REUSEPORT` 长期压测与应用层实测**：
  - 2026-11-28 已在 `182.255.85.247` 完成短期 4-profile + `SO_REUSEPORT=2` + SS 用户限速热更新、以及统一 `EgressCodec` + `NodeRegistry`/`RendezvousService`/`RrpServer` RAW Relay 实测；后续补充长时间稳态压测、对比 `kcptun` 的多随机种子 Linux 基准，以及真实 QUIC/HTTP3、外部 UDP 应用与 WoW 3.3.5a 公网联机验证。
- **更多双 NAT 组合（全锥/受限锥 NAT）公网打洞直连验收**：
  - 已验证同网多网卡直连优先（`AnZhi-PC → Xsy-PC`，`17.43 Mbps` + UDP `6.63 ms` 升轨 + 断洞无损修复，VPS 中继 `0 B`）与跨运营商双 NAT（`YOUFAN-PC` 端口受限锥型 NAT ↔ `AnZhi-PC` 对称型 NAT，RFC 5780 双向诊断并平稳按需降级至 E2E AEAD RRP RAW Relay）；后续待在**两端均为锥型 NAT** 的独立运营商链路补充公网跨 ISP UDP 打洞升轨直连与中继退避统计。
- **`RssDatagramFragmenter` 边界与物理内存实测**：
  - 验证 Linux Pooled Direct Allocator 在高丢包乱序与 OOM 预算下的 backing-capacity 压缩表现。
  - 验证多分片写出时前置分片失败的 Write Promise 聚合行为，并补齐 `MTU=256`、64 分片上限及魔数转义边界测试。

### 2. 生产运维切换（6896 下线 `kcptun` / WoW TLS 验收）
- **6896 (`rGrey`) 切换**：在确认 `udp2raw` 与 `Adaptive UDP` 链路稳定后，将生产 `6896` 切至 `ssCipher: chacha20-ietf-poly1305` + `udpHop: false` + `main-tun`（直连 `udp2raw` `127.0.0.1:4080` / `9910`），下线 `client_linux_amd64` / `server_linux_amd64`（`kcptun`）及其保活 cron（保留 `udp2raw` 保活），对比 `6896` 与 `6898`（跳端口 `daily`）双端抓包。
- **WoW 直连端点**：完成生产 TLS 证书与公网游戏登录全链路验证；后续按需评估 IPv6 支持。

---

## 2026-11-28 第二轮 Review 与后续实施计划（实施状态）

源码基线：[7b858624](https://github.com/RockyLOMO/rxlib/commit/7b858624f4b37676ce3994e7c1390b91a370cd72)；对比重构前 [6af56245](https://github.com/RockyLOMO/rxlib/commit/6af562450dca67d67884f19119b66213de70fe9f)；本轮落地提交：`29bd0e65`..`0c47859f`。现行行为见 [punch.md](reference/net/punch.md)。2026-11-28 设计全文在 [`ec80efa1`](https://github.com/RockyLOMO/rxlib/blob/ec80efa19eb37e05e94f3b7dad0f2675d1d02338/docs/noderegistry-nat-relay-plan.md)。本节记录 P1 §3–§5 实施状态及仍留待长期/运维验证的剩余项。测试实测数据集中在 [test-benchmarks.md](test-benchmarks.md) §6–§8。

本轮用户决策：恢复 HTTP Pseudo 原有随机 Host/URL Path/Query、请求头与响应头生成行为，沿用旧内置参数而不要求用户配置自己的域名，公共 EgressCodec 继续作为唯一实现；RSS 私有增强链路统一 Transport Core；RRP UDP over TCP 记录后续实施，本阶段不开发。不恢复旧私有 wire、RSZ、UdpClient/UdpHolePunch* 或独立 HTTP Pseudo handler。全局限速旧问题继续暂缓。优先正确性/安全/稳定性，再减少实际公网流量和 CPU；资源有界，RSS Server 1vCPU/768MiB 整机约束不变。

### P1 · 3. 上一轮 Review 的正确性、安全和资源边界

- [x] **Nameserver 强制认证传输**（`29bd0e65`）：`NameserverImpl` / `NameserverClient` / 副本连接在启用凭据或 `NodeRegistry` 时强制使用 v2 AEAD（现行字段是 `transportAuthToken`，空则回落 `replicaAuthToken`；当时记录里的 `authToken` 已不存在），凭据禁止明文会话传输；副本鉴权绑定身份与来源白名单；共享 `NodeRegistry` 通过子系统会话（`authenticateAndAttachSession`/`detachSubsystemSession`）隔离 `NameserverImpl` / `RendezvousService` / `RrpServer`，单子系统下线不误踢其他子系统，禁用/改密跨子系统立刻吊销；标准 DNS TCP/UDP 保持不变。
- [x] **具体会话的 UDP 路径绑定**（`fb06888a`）：`PathSelector` / `PeerEndpointAcceptor` 将已验证 UDP 路径从单纯 `nodeId` 键升级为复合键 `(initiatorNodeId, correlationId/attemptId)` + 服务名 + 有效期 + 会话代际绑定，并消除 `punchSessionId` 与 `peerIdTag`/`SelectedConnection` 构造时间错位；路径先到/会话先到均正确，禁止旧路径跨会话复用，有界缓存并在撤销/断开/过期时清理。
- [x] **RSS AUTO 业务 zlib 歧义**（`ecc594b2` + 真机 `182.255.85.247:18915` 实测）：通过 §5 的 `TransportCoreCarrier`（`RXTC` v2 统一握手帧在 `EgressCodec` 内层、业务 `zlib` 之前出现）彻底消除 `AUTO` 识别出口 `ZLIB_STORED` 与无加密内层业务 `zlib` 的首字节歧义；单元测试与公网真机 3 组无 AEAD `plain + zlib 3`（`NONE`/`ZLIB_STORED`/`HTTP_RANDOM`）在单端口 `AUTO` 下全部无歧义通过且 `LEAK=0`。
- [x] **PathAttempt 生命周期**（`fb06888a`）：统一 `PathAttempt` 原子取消/失败/超时/所有权转移，覆盖未赢 TCP 连接、UDP 检查、未消费 RAW carrier、定时器、pending future、`inFlightClients`/`uncheckedReasons` 并发边界，以及 `SelectedConnection.close()` 联动清理；专项测试验证调用方取消、晚到协调、Relay 后握手失败与短连接风暴无泄漏。
- [x] **打洞资源上限**（`fb06888a`）：`RendezvousService` 同步限制 initiator / target / tenant 并发与配额并在邀请投递失败或过期时回收；`PeerUdpPuncher` 为动态候选、在途会话、检查任务、nonce/ACK 状态增加独立条目与字节上限，零计数条目自动回收，拒绝未授权反射/扫描。
- [x] **公开 RRP 的空 token 安全边界**（`29bd0e65`）：`RrpServer` / `RrpClient` 独立构造时即强制校验：公网监听或启用 RAW Relay 禁止空 `authToken`（fail-closed），仅显式受控 loopback 场景允许本地测试豁免；未认证帧与反序列化前即校验截断。
- [x] **AUTO/HTTP 首包及资源边界**（`fc4777db`）：修复 `EgressAutoDetector` 按整个可读缓冲区误判 `maxHeaderBytes` 的合并读 bug，严格区分首部预算与 payload 预算；补齐写 promise 聚合、慢首部超时、EOF/FIN、分片/空帧、解码输出上限与失败关闭测试。
- [x] **直连优先与路径恢复**（`fb06888a`）：保留 16 TCP / 32 UDP 候选与 64 KiB 探测预算默认基线；实现多网卡轮询公平性截断（避免次网卡被主网卡多地址挤掉）、通配绑定 `UDP_MAPPED` 优先级加权、网络 generation 变更触发缓存重验；可用直连时不创建 Relay。
- [x] **验收补齐（双 JDK 28 类超集 + 30 轮 HTTP 基准 + 跨网双 NAT 诊断）**（`0c47859f` + §7）：已完成 JDK 21 与 Temurin JDK 8 全量 28 类 373 项 `PARANOID LEAK=0` 超集回归；完成 `182.255.85.247` 30 轮 `AUTO` 出口（`NONE`/`ZLIB_STORED`/`HTTP_FIXED`/`HTTP_RANDOM`，含小包交互/4 并发/大流）与 6 组 RSS v2 真机实测；完成 `YOUFAN-PC`（PRC NAT）↔ `AnZhi-PC`（Symmetric NAT）RFC 5780 诊断与双向同时打洞/按需中继实测。
- [ ] **验收遗留（需长期窗口 / 外部硬件条件）**：① 1024 在线节点 + 慢消费者 + 多并发 Relay 的 **≥24h 稳态压测**（按 `768 MiB` 整机红线持续采样峰值 RSS/堆外/cgroup/CPU/IP 字节）；② **两端均为锥型 NAT** 的独立运营商公网跨 ISP UDP 打洞直连升轨验收；③ 保留 §1 的外部载体（`udpclient`/Hysteria2）、multi-upstream、QUIC/HTTP3、WoW 及 SS 生产切换验证；不修改全局限速旧问题，不在无实测瓶颈时重写 FEC。

### 双 NAT 未完成验收

`NodeRegistry`、`RendezvousService`、`PeerUdpPuncher`、`PathSelector` 和 `RrpServer` RAW 已在 master。下面这张表还没跑完，不能把代码存在写成生产已验收。进程 VmHWM 不能代替整机 768 MiB。中继节点要单独记双向转发流量。未启用这些模块的普通 RSS Server 不应因此增加常驻资源。

| 测试 | 必须验证 |
|---|---|
| 双 NAT 拓扑 | A/B 都无公网入站，公网节点可达；UDP 成功及 UDP 完全阻断时可靠传输 |
| 多候选与中继流量 | 多网卡候选、独立 UDP/TCP 路径；可靠直连时 Relay 业务通道和业务字节均为 0；控制流量单列 |
| 局域网 / IPv4 / IPv6 | 同 LAN、不同 NAT、可直接 TCP、UDP 映射变化、网络切换；不保证所有 NAT 可打通 |
| Relay 故障 | 任一端断线、公网节点重启、半关闭、慢消费者、权限撤销、超额和积压 |
| 认证安全 | 未授权、过期、重放、伪造身份、候选替换、越权目标、坏帧；公开模式无明文凭据 |
| 传输一致性 | 同一逻辑流 UDP 与 TCP 切换、在途修复、乱序/丢包、无重复交付；RPC 非幂等失败语义 |
| 资源 | 0/100/1024 在线节点、慢 H2、满盘、分页、并发配额；Relay 待写、堆外、CPU |
| 既有功能 | Nameserver 多节点、RPC、RRP SOCKS、RSS 4 profile、SS 用户限速、DNS/Geo |
| 构建 | Java 8 与 JDK 21，`-DskipTests=false`，PARANOID leak |

旧全局限速继续 deferred。DNS RR TTL、Question 校验和 Geo 热路径如果和 [DNS 计划](plan/20261130-rss-dns-routing-refactor.md) 交叉，以该计划和源码为准，不在这里另开一套路由重构。

### P1 · 4. HTTP 出口能力恢复及重构遗漏核对

依据旧 [HttpPseudoHeaderEncoder.java（重构前）](https://github.com/RockyLOMO/rxlib/blob/6af562450dca67d67884f19119b66213de70fe9f/rxlib/src/main/java/org/rx/net/HttpPseudoHeaderEncoder.java)、[EgressConfig.java](https://github.com/RockyLOMO/rxlib/blob/fc4777db/rxlib/src/main/java/org/rx/net/EgressConfig.java) 与 [EgressCodec.java](https://github.com/RockyLOMO/rxlib/blob/fc4777db/rxlib/src/main/java/org/rx/net/EgressCodec.java)，已在单一公共 `EgressCodec` 内全部落地（提交 `fc4777db`）：

| 能力 | 实施状态 | 说明 |
|---|---|---|
| 随机 Host、URL Path、Query | **已恢复（`fc4777db`）** | 恢复旧内置随机 Host/URL Path/Query 参数池，固定 `httpHost`/`httpPath` 保留为显式选项（`EgressConfig.clientHttpFixed`）；不参与真实 DNS/路由/TLS 校验 |
| GET/POST 混用 | **已恢复（`fc4777db`）** | 私有 HTTP 随机模式恢复 80% `GET` / 20% `POST` 选择，同步覆盖 `EgressAutoDetector` 与 HTTP decoder 识别及严格上限校验（明确非标准通用 HTTP 语义） |
| User-Agent / Accept / Connection | **已恢复（`fc4777db`）** | 恢复旧请求头模板（Chrome 137 `User-Agent`、`Accept`、`Connection: keep-alive`） |
| Date / Server | **已恢复（`fc4777db`）** | 恢复响应头模板（实时 UTC `Date` 与 `Server: Tengine`） |
| HTTP 二进制 Body / Content-Type | **保持方案 A** | 统一保持 `Content-Type: application/json` + 真实 `Content-Length` + 可选 `deflate` 二进制 Body 私有约定 |
| 纯 zlib-stored / RSZ | **保持纯 RFC 1950** | 不恢复 `RSZ` 头 |
| 旧 RRP 连接清理与失败释放测试 | **已补齐（`29bd0e65`）** | 对照 `TransportSession` 生命周期在 `RrpIntegrationTest` 补齐 SOCKS 认证、连接失败、重连清理、远端绑定失败重试、慢消费者背压与零泄漏用例 |
| 旧 Adaptive + 实际压缩边界测试 | **已补齐（`fc4777db` / `9df28529`）** | 在 `EgressCodecTest` 补回 `compressionRunsOnceAboveAdaptiveStreamAndEgressWrapsOnlyPhysicalTcp` 集成回归 |
| RSS 配置公共化 | **已落地（`fc4777db`）** | 全量透传至 `RssClientConf`、`RssTransport`、`RssClient`、`BoundRoute`、`OutboundProfiles`、`TcpWarmPoolKey`、`UpstreamSupport` 与 `RssServer` CLI，第三方标准 SOCKS5 禁止非 `NONE` 出口 |

- [x] **恢复旧 HTTP Pseudo 内置随机参数与请求/响应头**（`fc4777db`）：不要求用户配置自有域名，不恢复旧 handler/旧 wire，固定模式保留为显式选项，Host 仅作私有报文头字段绝不驱动真实拨号或第三方访问。
- [x] **保持方案 A 与严格边界校验**（`fc4777db`）：`GET`/`POST` 均遵循方案 A `Content-Type: application/json` + 精确 `Content-Length` + 可选 `deflate`，不放宽认证、头/体长度或错误关闭策略。
- [x] **RSS/RPC/RRP 共用完整 `EgressConfig` 与实测对照**（`fc4777db` + §7.3）：全量透传配置、热更与 `TcpWarmPoolKey` 隔离；完成公网 30 轮 `NONE` / `ZLIB_STORED` / `HTTP_FIXED` / `HTTP_RANDOM` 对照（`NONE` 零额外开销，`HTTP_RANDOM` 相对 `NONE` 额外线字节 `+3.56%`、`LEAK=0`）。
- [x] **补齐旧 RRP 断线/失败/背压与 Adaptive+压缩边界回归**（`29bd0e65`、`fc4777db`、`9df28529`）。

### P1 · 5. RSS 私有增强链路统一 Transport Core

仅覆盖 **RSS↔RSS 私有增强 TCP 链路**；标准 Shadowsocks、标准 SOCKS5、第三方标准 upstream、标准 DNS 与原生 UDP（`DatagramTransport`/`RssDatagramHandler`）线协议完全不变。

- [x] **梳理业务矩阵并实现 `TransportCoreCarrier`**（`ecc594b2`）：`TransportProtocol` v2 扩展 `FLAG_RAW_STREAM`、`FLAG_UDP_HOP`、2-bit profile（`plain`/`daily`/`weak`/`game`）与 `HelloAck.serverUdpAliasPort`，首字节即 fail-fast 校验 `"RXTC"` 魔数。新建 `org.rx.net.transport.core.TransportCoreCarrier` 透明承载 SOCKS5 握手与字节流，不引入 RPC 序列化、额外线程或额外 TCP Socket，完整支持 4 档 profile、`udpHop`、`udpMtu`、固定 `adaptiveUdpClient`、嵌套 `RssSocksCarrier`、`TcpWarmPoolKey` 预热池、half-close、背压与 SS 用户带宽限速。
- [x] **统一认证、单层 AEAD、业务压缩分层与清理旧实现**（`ecc594b2`）：私有入口强制 `FLAG_AUTH` + `NonceReplayCache` 防重放；受保护端口使用单一 `TransportAeadCodec`（基于 `RSS_TCP_AES_KEY` PSK 或认证密码派生）取代 `RssHopAes`，业务 `zlib 1..9` 严格位于 AEAD 内层与 `AdaptiveTcpHandler` 之上、出口 `EgressCodec` 仅位于最外层物理 TCP 一次；删除已取代的 `RssHopAes`、`RssTcpCodecSelector`、`SocksAdaptiveHandshake` 及其旧测试，新增 `TransportCoreCarrierTest`（8 项专项回归）。
- [x] **双 JDK 回归、公网真机验证与 `rss-21` 合入**（`ecc594b2`..`0c47859f` + §7.4）：JDK 21 与 JDK 8 全量 28 类 373 项 `PARANOID LEAK=0` 通过；`182.255.85.247:18915` 实测 6 组场景（无 AEAD `plain + zlib 3` 三出口过 `AUTO` + `daily`/`weak`/`game` 全部升轨 `usingUdp=true`）零误判、零泄漏；低配 RSS Server 未启用 `NodeRegistry`/Rendezvous/RRP 时零新增常驻资源与线程。
- [ ] **外部载体真机联调（合并归口至 §1）**：外接 `udpclient`/`udp2raw` 与嵌套 Hysteria2 SOCKS5 实机抓包对照改造前后数据，归口至 §1 统一验收。

## 2026-11-28 第三轮 Review · RSS 无损迁移、轻量握手与 RPC 降 RTT（实施状态）

源码基线：[7d1aefa6](https://github.com/RockyLOMO/rxlib/commit/7d1aefa67df199f27f80079b901958c87bf79e72)；本轮落地提交：`3044e7c5`、`086be044`、`927475a6`（实测数据见 [test-benchmarks.md](test-benchmarks.md) §8）。本节覆盖 §5 中“RSS 必须执行完整 RXTC 握手”的旧决定：保持标准 SOCKS5 业务协议、RSS 默认 `LIGHTWEIGHT` 轻量握手、RPC 降 RTT、私有安全传输默认固定 `FAST` 套件。

**用户明确目标**：RSS 保持标准 SOCKS5 业务协议及既有功能，统一公共传输组件不等于强制统一 wire/握手；相同功能、安全等级和网络条件下尽可能保持或减少 RTT、公网流量、CPU、内存，不因重构增加额外消耗。优先复用已有 SOCKS5 协商与共享 RPC 控制面，不默认启用额外加密、压缩、连接、线程或可靠流多路复用。RPC/RRP、Nameserver、Rendezvous 的既有认证传输与安全要求不放宽。RSS Server 1vCPU/768MiB 整机红线，公网业务 Relay 仍仅按需。

### P1 · 8. 功能无损与迁移缺陷修复

#### 8.1 功能保留矩阵（源码核对与单/双 JDK 及公网验收）

| 能力 | 当前状态 | 剩余要求 |
|---|---|---|
| 公共 HTTP 出口原有随机参数与请求/响应字段、固定模式、Body 可选 `zlib-stored`、AUTO | 已保留并修复 `EgressHttpDecoder.findHeaderEnd` 边界越界（`3044e7c5`），§7.3 / §8.2 已实测 | 无 |
| `plain`/`daily`/`weak`/`game`、实际 `zlib 1..9`、按目的端口保护/绕过、单层 `FAST` AEAD | 已完成 `LIGHTWEIGHT` vs `CORE` 同配置公网 A/B 实测（§8.2） | 混合大并发/多随机种子长稳压测归口 §1/§3 |
| Adaptive UDP/FEC、TCP repair、UDP hop/no-hop、MTU/PMTU、原生 UDP LZ4/FEC/AES、分片 | 双 JDK 32 类 389 项 `PARANOID LEAK=0` 全通，公网 `daily`/`weak` 实测通过 | 长期稳态压测归口 §1 |
| UDP Lease Pool/Relay Group、TCP Warm Pool、上游权重及健康、热更/排空/回滚 | §8/§10/§11 配置、认证、健康反馈、单调度按需预热池与原子容量已全部修复并单测覆盖（`086be044`、`927475a6`） | 无 |
| 外部 `udpclient`/`udp2raw`、嵌套 Hysteria2 SOCKS5 | 参数和适配仍在 | 归口 §1 真机抓包验收，作为 §2 切换前置条件 |
| 标准 SOCKS5/SS/第三方上游、DNS/Geo、SS 用户级限速 | 保留独立业务路径，修复 `SSTcpProxyHandler` `LocalChannel` 来源链接竞态（`3044e7c5`） | 无 |

#### 8.2 本轮 Review 缺陷及风险

- [x] **Egress 局部继承（`3044e7c5`、`927475a6`）**：`RssClientConf.Egress.tcpCodec`/`udpCodec` 默认 `null`（区分未设置与显式 `"none"`），实现 `global → user → upstream` 局部字段合并并按最终合并结果校验；拒绝客户端配置 `allowedCodecs`；统一 `docs/rss-transport.md` 与 `RssClientConf`/`RssServer` CLI 参数名（`maxHeaderBytes`/`maxBodyBytes`/`maxInflateBytes`/`detectTimeoutMillis` 及 `-tcpEgressMax*`）；补齐 `RssRound3ConfigAndAuthTest` 全局/用户/上游组合、JSON 往返及 `TcpWarmPoolKey` 隔离回归。
- [x] **认证兼容性与轻量策略（`3044e7c5`、`927475a6`）**：纯 `plain` 非 AEAD 无压缩直走标准 SOCKS5（不再强制 `RXTC` HMAC），非 AEAD `plain+zlib` 与增强模式经 `0x8c` 在认证密码上执行防重放 HMAC-SHA256，受保护端口与显式 `CORE` 强制认证 `RXTC` AEAD；启动校验明确必要密钥，禁止静默安全降级。
- [x] **业务认证与授权 fail-closed（`3044e7c5`、`927475a6`）**：修复 `RssServer` `defAuth.login` 错密误返 `ANONYMOUS` 改为返回 `null`；`Socks5PasswordAuthRequestHandler` 强制拒绝 `null` 与 `ANONYMOUS`（开启认证时）并校验 `ATTR_CORE_AUTH_USER` 与 SOCKS 用户名一致；`Socks5InitialRequestHandler` 严格执行 RFC 1928 方法匹配（向启用认证服务端仅提供 `NO_AUTH` 返回 `0xFF UNACCEPTED`）；共享 PSK 不可绕过用户授权；补齐错密、未授权方法、`0x8c` 重放零字节拒绝、Core-vs-SOCKS 身份不一致与 `RssAuthenticator.reload` 撤销专项测试。
- [ ] **外部载体验收（归口 §1）**：固定外部 UDP 映射（`udpclient`/`udp2raw`）与嵌套 Hysteria2 SOCKS5 的真实外部进程抓包验收归口 §1，作为 §2 生产切换前置条件。
- [x] **业务压缩和出口解码预算独立（P2，`3044e7c5`、`927475a6`）**：新增独立 `maxBusinessInflateBytes`（默认 4 MiB，`4 KiB..64 MiB`；`TransportConfig`/`SocksConfig`/`RssServer` `-maxBusinessInflateBytes`），与 `EgressConfig.maxInflateBytes` 彻底解耦；专项测试验证小 `EgressConfig.maxInflateBytes`（64 KiB）不中断 128 KiB 业务 `zlib` 流，同时小 `maxBusinessInflateBytes`（4 KiB）可靠拦截 64 KiB 高压缩比炸弹且 `LEAK=0`。
- [x] **TCP warm pool UDP 健康反馈（P2，`3044e7c5`、`086be044`）**：`Socks5WarmupHandler` 透传并绑定当前 route generation 的 `UpstreamSupport`，在 `TransportCoreCarrier` 中与 `Socks5ClientHandler` 等价上报 UDP 探测健康，并在 `UpstreamSupport.markClosed()` 后静默忽略旧代际事件，零额外探包。

### P1 · 9. RSS 轻量握手：保持 SOCKS5、无新增独立 RTT

#### 9.2 实施策略

- [x] **统一底层、可选择握手策略（`3044e7c5`）**：新增 `HandshakeMode`（`LIGHTWEIGHT` 默认用于 RSS，`CORE` 作为显式选择并保持为 RPC/RRP/Nameserver/Rendezvous 默认），复用于 `TransportCoreCarrier`/`TransportAeadCodec`/`AdaptiveTcpHandler`/`EgressCodec`，不恢复任何旧私有 wire 或旧 handler。
- [x] **标准 SOCKS5 边界（`3044e7c5`、`927475a6`）**：纯 `plain` 非 AEAD 无压缩直走标准 SOCKS5 握手（零 `RXTC`、零 `TransportCoreCarrier` 客户端 handler、零 `NonceReplayCache` 分配、零 deadline timer）；外部标准入口与第三方上游保持标准 SOCKS5 语义。
- [x] **增强链路最少必要协商（`3044e7c5`、`927475a6`）**：非 AEAD `plain+zlib` 与 `daily`/`weak`/`game` 经私有方法 `0x8c` 将 35 B 客户端扩展与 43 B HMAC-SHA256 服务端应答直接捎带在现有 RFC 1929 密码认证往返中（**零新增 RTT**，`Socks5PasswordAuthRequestHandler` + `LightweightServerExtHandler` 单 TCP 段写出并在重放/错密时零字节关闭）；受保护端口（`RSS_PSK_AES` / `SecurityMode.FAST`）或显式 `CORE` 执行单次认证 `RXTC` v2 AEAD 握手；`SocksProxyServer.coreReplayCache` 改为首次收到 `RXTC`/`0x8c` 时惰性分配。
- [x] **AUTO 不退化（`3044e7c5`、`927475a6` + §8.2）**：轻量路径内层首字节恒为 `0x05`（`nmethods 1..32`），业务 `zlib` 严格在 `0x8c` 认证完成后安装，与 `EgressAutoDetector` 的 `'P'`/`'G'`/`RFC 1950` 低 4 位 `8`/`'R'` 首字节完全互斥；单元与公网 `182.255.85.247:18960` 单端口 `AUTO` 实测 `NONE`/`ZLIB_STORED`/`HTTP_RANDOM` 下 `plain+zlib 3` 零歧义、零退化。
- [x] **预算及验证（`927475a6` + §8.2）**：单元验证精确往返次数少 1 RTT 且纯 `plain` `hasCoreReplayCache()==false`；公网高丢包 VPS `182.255.85.247` 5 组同配置 A/B 实测 `LIGHTWEIGHT` 较 `CORE` 稳定降低 **136.5–197.3 ms**（约 1 RTT），单连接线字节减少 **50.8–541.6 B**（`plain-NONE` `-39.8%`、`plain-HTTP_RANDOM` `-22.6%`），双端 `PARANOID LEAK=0`。

### P1 · 10. 复用 RPC 控制面减少 UDP 首包 RTT 与 TCP 控制连接

- [x] **能力缓存（`086be044`、`927475a6`）**：新增零线程有界单飞缓存 `SocksRpcCapabilitiesCache`（绑定对端 facade 实例与 token SHA-256 哈希，双检防并发重复穿透、60 s 正缓存 / 5 s 显式 `UNSUPPORTED` 短负缓存、绝不缓存瞬态异常、支持断线/健康翻转/能力不匹配/关闭即时失效），16 线程并发首查严格合并为 1 次 RPC。
- [x] **plain UDP 私有 RSS 优先 RPC Group（`086be044`、`927475a6` + §8.3）**：`SocksUdpUpstream` 在 `AUTO` 模式下对已认证私有 RSS 对端（`!isStandardSocks5 && facade != null`）让 `plain` UDP 同样优先 RPC Relay Group（零专用 SOCKS5 TCP 控制连接、缓存命中后仅 1 次 `open` RPC、同 association/policy/generation 跨目标复用零额外控制 RTT）；新增本地 `ControlReadiness` 提示使 RPC 不可达时 `plain AUTO` 0 ms 回退 `SOCKS5_COMPAT` 而增强模式严格 fail-closed；标准第三方 SOCKS5 `UDP ASSOCIATE` 与显式非 RSS `UdpLeasePool` 完整保留。
- [x] **传统 lease 按需保留与幂等保护（`086be044`）**：保留既有 `UdpLeasePool` 与标准 `UDP ASSOCIATE`；为 `UdpRelayGroupOpenRequest` 增加 `clientRequestId` 及服务端有界 15 s 幂等去重表，防止超时重试泄漏重复 relay group。
- [x] **安全和资源前置（`086be044`、`927475a6`）**：修复 `UdpRelayGroupManager.open` 容量竞态，改为原子 `reservedGroups` / `reservedRelays` + 每客户端 `clientGroupCounts`（归零自动移除）+ 绑定失败严格回滚；32 线程并发压测验证精确守住全局与每客户端上限且关闭后计数归零。
- [x] **验收（`927475a6` + §8.3）**：公网 `182.255.85.247` A/B 实测 `RSS_RPC_GROUP` 10 组仅触发 `1` 次 `capabilities()`、`0` 条专用 SOCKS5 TCP 控制连接（对比 `SOCKS5_UDP_ASSOCIATE` 8 条），缓存首包 P50 从 `1,015.9 ms` 降至 **`782.2 ms`**（`-23.0%`，P95 `-31.1%`），同关联跨目标复用 P50 仅 **`192.9 ms`**（1 次纯 UDP RTT，零额外控制 RTT），双端 `PARANOID LEAK=0`。

### P2 · 11. UDP/TCP/RPC 生命周期与资源优化

- [x] **UDP group 合法复用（`086be044`、`927475a6`）**：移除 `SocksUdpUpstream` 中向 Netty 全局 `ConstantPool` 持续泄漏的动态 `AttributeKey.valueOf(...)`，改为静态 per-channel `ATTR_SESSION_GROUPS`/`ATTR_SESSION_INITS` 映射，按 `(routeGeneration, endpoint, username, trafficUser, features, udpHop, effectiveMtu, controlMode)` 复合键隔离；同关联/策略/代际跨目标零开销复用，跨用户/策略/代际严格隔离。
- [x] **TCP Warm Pool 按需动态容量（`086be044`、`927475a6`）**：重构 `Socks5UpstreamPoolManager` 为单一共享惰性维护调度器（零 per-pool 定时器，全部关闭自动取消）、闲置超 `maxIdleMillis` 收缩至 0 停止无效建连、进程级总预算（`maxTcpPools=64`、`maxTotalWarmChannels=64`、`maxInFlightCreates=8`）、`TcpWarmPoolKey` 纳入 `handshakeMode`/`securityMode`/完整 `EgressConfig`，并暴露 `TcpWarmPoolStats`（含 `hit`/`miss`/`unusedExpired`/`createFailures`/`schedulerActive`）。
- [x] **RPC 池按需收缩（`086be044`、`927475a6`）**：`RpcTransportClientPoolImpl` 允许 `minPoolSize >= 0` 且将 `borrowTimeout` 收敛至 `requestTimeoutMillis`；`RssClientConf.rpcMinSize` 默认值由 `2` 降至 `1`（空闲连接减半并保持 0-RTT 热 RPC 与健康检测，同时支持显式设为 `0` 完全按需收缩）。
- [x] **状态开销（`3044e7c5`、`086be044`）**：无独立握手的 `plain` 路径零 `NonceReplayCache`/deadline/queue 分配；不引入每连接线程与默认全业务 TCP 多路复用。
- [ ] **长期统一验收遗留（归口 §1/§3）**：`1024` 节点 / `≥24h` `768 MiB` 整机红线长稳压测、外部载体（`udpclient`/`udp2raw`、Hysteria2）实机抓包与双锥型 NAT 跨 ISP 打洞留待对应环境窗口补齐。

### P1 · 12. 统一 SecurityMode：固定 FAST 算法套件

2026-11-28 用户决定：**所有 rxlib 私有安全传输默认 `FAST`，固定 `AES-128-GCM + HMAC-SHA256`，不再立项其他加密/MAC 算法或安全模式的对比验证**。本轮仅实现与验收 `FAST` 与 `NONE`；`NORMAL`/TLS 1.3 不新增实现，不影响既有标准 TLS 能力。

#### 12.1–12.3 实施与验收状态

- [x] **统一 `SecurityMode`（`NONE` / `FAST`）与五维正交配置（`3044e7c5`、`927475a6`）**：新增 `org.rx.net.SecurityMode`（默认 `FAST`），贯穿 `TransportConfig`、`SocksConfig`、`RssClientConf`、`RssTransport`、`RssServer`（`-securityMode`）与 `TcpWarmPoolKey`，与 `HandshakeMode`、`EgressCodec`、业务 `Compression`、`TransportProfile` 五维独立正交；禁止 `NONE` 与 `enableEncryption=true` 或受保护端口组合，不改变既有端口保护/绕过策略，不注入标准外部协议。
- [x] **固定 `FAST` 安全参数与零 XOR 认证（`3044e7c5`、`927475a6`）**：复用单一 `AES-128-GCM`（2 B 长度 + 16 B GCM Tag，最大 16 KiB 明文记录，方向隔离会话密钥与唯一 nonce）+ `HMAC-SHA256`（16 B 握手认证标签，恒定时间 `MessageDigest.isEqual`，零 `ByteBuffer` 临时分配）+ 有界 `NonceReplayCache`；严禁 XOR 替代安全 MAC，不引入替代算法选型或微基准。
- [x] **双 JDK `PARANOID` 与公网 `FAST` 回归验收（`927475a6` + §8）**：双 JDK 32 类 `389/389` 全通且 `PARANOID LEAK=0`；公网 `182.255.85.247` `weak-FAST_AEAD-ZLIB_STORED` 8/8 全通且 `SHA-256` 一致、双端 `LEAK=0`，远端清理核验 `PROC:0 DIR:clean NFT:0`。

## P2 · 中期演进（待定治理项）

### 6. 现有全局流量整形（`NetworkFlowControl` `GlobalChannelTrafficShapingHandler`）治理（暂缓）
- **现状**：为避免影响现有线上默认行为，本次未修改全局 `GlobalChannelTrafficShapingHandler`（用户级带宽限速已通过独立 `BandwidthLimiter` / `TcpBandwidthPacer` 实现，RRP RAW Relay 已具备独立 4 级待发字节预算与轮询调度）。
- **已识别风险**：`refresh()` 全量遍历更新、高并发连接下共享写缓冲延迟，以及与 `TcpBackpressureHandler` 的叠加。全局 handler 还可能装在同一次代理的多个 Channel 上，造成重复计费；从禁用热开启后，`refresh()` 只更新已经安装的 handler，已有 Channel 可能不会装上新限速。本项继续 deferred，不重构 `GlobalChannelTrafficShapingHandler`，也不阻塞已经落地的用户级 `BandwidthLimiter` / `TcpBandwidthPacer`。
- **SS 用户限速验收仍未勾完**（实现已在，下列不是已通过的证明）：单用户多 TCP/UDP 不能倍增额度；上下行、未配置、超额 UDP 与压缩/FEC/重传不重复计费；只在 SS 入口限速；热更新不重启 listener，失败回滚；关闭旧全局限速后单独证明用户额度。无用户限速时的 CPU/流量/内存基线回退没有在本轮重测。
- **Geo 热更新验收仍未勾完**：2026-11-28 Review 记录定时 `reloadAsync` 未必换掉远端文件，已编译的用户 matcher 可能继续用旧数据。代码后来有更新，但还没有一次「热更新后规则立即生效、旧 matcher 不再被持有」的验收。不要把当时的行号当成当前缺陷位置。

---

### 7. RRP UDP over TCP（用户明确记录，后续再实现）

当前 RRP 的 SOCKS 反代公网监听为 TCP，RRP transport 为 pure TCP；ACTION_RAW_* 是可靠逻辑字节流，内网 SocksProxyServer 支持 UDP 并不等于公网具备完整 UDP ASSOCIATE 或 UDP 反代。依据 [RrpConfig.java L34-L49](https://github.com/RockyLOMO/rxlib/blob/7b858624f4b37676ce3994e7c1390b91a370cd72/rxlib/src/main/java/org/rx/net/socks/RrpConfig.java#L34-L49)、[RrpServer.java L709-L727](https://github.com/RockyLOMO/rxlib/blob/7b858624f4b37676ce3994e7c1390b91a370cd72/rxlib/src/main/java/org/rx/net/socks/RrpServer.java#L709-L727)、[RrpClient.java L768-L777](https://github.com/RockyLOMO/rxlib/blob/7b858624f4b37676ce3994e7c1390b91a370cd72/rxlib/src/main/java/org/rx/net/socks/RrpClient.java#L768-L777)。

后续优先评估用户提出的 UDP over TCP 方式，而非现在实现独立公网原生 UDP Relay。**本项仅记录，当前实施阶段不开发，不作为 §3–5 的阻塞条件**。在 RRP 已有认证可靠 carrier 上评估数据报封装，保持每个原始 datagram 边界、双向关联和会话生命周期；需要时补齐标准 SOCKS5 UDP ASSOCIATE 的公网数据报入口与内网实际 UDP 出口，严格限制目标授权、端口、数据报长度、待发字节、任务、关联数、超时、断开回收及慢消费者影响。复用公共 DatagramTransport 做原生 UDP 端点 I/O、复用现有 RRP/Transport Core 做可靠承载，不恢复 UdpClient、不另造可靠协议。

UDP over TCP 会改变传输时延和丢包行为，TCP 丢包可造成队头阻塞；不保证游戏、语音、QUIC 延迟与原生 UDP 相同。默认关闭，必须显式启用；直连原生 UDP/打洞可用时仍优先直连，公网业务中继按需。不要将独立数据报和 Adaptive UDP 可靠流混淆，也不要为 TCP 中继再叠加一套 Adaptive FEC。原生 UDP Relay 是否单独开发留待真实业务需求决定。

后续独立验收：UDP 双向数据报边界、多个关联、IPv4/IPv6、SOCKS5 UDP ASSOCIATE、授权撤销、拥塞/队头阻塞、过期数据、资源上限、TCP 断开及真实应用延迟；与直连原生 UDP 对比公网字节及 CPU。具体 wire、API、队列策略和默认阈值待后续专项方案，不在本轮提前固化。

---

## P3 · 长期备选 / 暂缓项（按真实瓶颈触发）

- **抗突发丢包编解码**：`weak`（RS 20:10 / 10:5）与 `game-fec`（RS 2:4）已于 2026-12-01 通过内置 Backblaze GF(2^8) RS + UDPspeeder Mode-1 落地；`daily` 保持轻载 XOR，后续按公网 VPS A/B 实测决定是否继续微调参数。
- **独立 TCP 补传通道**：已于 2026-12-01 UDP-first 重构中彻底移除（增强模式由 KCP+FEC 独立恢复，仅在持续 UDP 黑洞超时或本机 UDP 不可用时互斥切入 TCP 兜底）。
- **出站伪装与配置扩展**：`egress.udpCodec` 除 `none` 外的编码格式、`EgressCodec` 后续扩展协议（如真 TLS / HTTP2 外壳）、以及 `socksServers` 配置项更名为 `upstreams`。
- **Shadowsocks 服务端先发 FIN 半关闭**：当前完整支持客户端先发 FIN 的单向半关闭；若需支持后端先 `shutdownOutput` 且客户端持续读取的双向半关闭，需单独设计。
- **高频路径微优化与结构整理**（当前无瓶颈证据，暂缓）：大包聚合/零拷贝批量写、`SaltHistory` 多域 O(1) 淘汰、以及 P3 级包名重构（`net.handler`/`net.flow`/`net.rss.security`/`net.socks.udp2raw` 等）。

> 注：2026-11-28 第二轮 Review（P1 §3–§5，提交 `29bd0e65`..`0c47859f`）与第三轮 Review（P1 §8–§12，提交 `3044e7c5`..`927475a6`）均已完成编码、双 JDK `PARANOID LEAK=0` 回归及公网真机验证（实测见 [test-benchmarks.md](test-benchmarks.md) §6–§8）。本文件继续保留长期 24h 稳态压测、双锥型 NAT 跨 ISP 组合、外部载体抓包/生产切换及 P2 §6/§7、P3 演进项。
