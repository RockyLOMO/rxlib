# RSS 传输性能与普通 UDP 可靠性优化计划

2026-12-27 · 待实施 · 基线 `master@d6b41900594bfc6d72a5c2fe546ad8ed65b5c944` · 服务端 1 vCPU / 768 MiB 整机

**先修正测量和功能缺口，再按证据修改 Transport Core。** 保留 UDP-first RPC、数据与控制父会话隔离、TCP 自动接管与 UDP 恢复。本计划只新增文档，不代表代码、测试、合并或发布已执行。

**用户限定压测最多 30 分钟。** 如需压测，只允许一次累计 1,800 秒的窗口。所有版本、链路、预热、故障、混载及排空共用预算。禁止逐组各跑 30 分钟、追加一小时、失败重开计时或另起性能任务。构建、离线分析、确定性单元测试和功能回归不发持续负载。第 5 节给出可执行时表。

## 1. 决策依据与范围

### 1.1 证据和缺口

以下为用户提供的 rx-linux ↔ vps247 两轮交错测试和 611.82 秒混载摘要的复算。未取得原始 `results.json`、`run.log`、`run_perf_and_soak.py`，没有据此确认因果。下表三元组均按下载、上传、4 并发排列。

| 组别 | NEW 吞吐 KiB/s | NEW / OLD | NEW / Hy2 BBR | NEW / Hy2 服务端 CPU 秒/GiB 比值 | NEW 线流量放大 |
| --- | --- | --- | --- | --- | --- |
| A 裸 UDP，对照 B | 695.7 / 938.9 / 1830.6 | 104.2% / 93.2% / 82.9% | 47.6% / 36.6% / 62.4% | 4.30 / 9.17 / 2.38 | 2.13 / 2.49 / 1.50 |
| C 外置 udp2raw，对照 D | 736.1 / 696.1 / 1376.9 | 112.2% / 102.0% / 87.3% | 40.3% / 45.8% / 72.3% | 2.92 / 3.33 / 1.87 | 1.78 / 3.28 / 1.63 |

- **并发与 CPU**。A 上传 CPU 成本增加 18.9%，C 四并发增加 30.3%。公网丢包波动大，不能用另一个时段 NEW 单流 P50 证明并发没有回归。上传每次报告 4,001–7,481 个 UdpRcvbufErrors，Hy2 为 0–206。端口归属、入队突发、消费停顿和重传的先后关系待验证。
- **普通 UDP**。256 B 每轮 100 包，23 轮中第 12、19、20 轮全零。按其余 20 轮均值估算，整体 20 × 98.55% / 23 ≈ 85.70%，整轮失败 13.04%。8 KiB 每轮 20 包，均值 98.26%。Hy2 大包零回包须单列能力与配置验证。
- **DNS**。A 冷查询 P50 173.3 → 210.4 ms，P95 988.8 → 755.8 ms，P99 1127.3 → 969.7 ms，16 请求合并完成时间 176.7 → 354.6 ms。冷查询样本量小。混载 413,495 / (413,495 + 312) ≈ 99.92% 是 RPC 字节比例。C 同时选择两个上游，缺少独立 RPC UDP 映射的 UDPCLIENT 会直接用 TCP，不计作链路故障。
- **切换与资源**。24 秒双端口故障后 327,680 B 校验一致，39.103 秒为全程耗时。VmRSS 230.4 → 303.3 MiB、FD 31 → 39，未观察到 LEAK/OOM。合并 fork 报告 8 次 mem=CRITICAL，隔离复跑通过，尚缺压力触发时的池状态和资源归还证据。

### 1.2 与既有计划的关系

| 依据 | 保留及本次变化 |
| --- | --- |
| [仓库规范](../../AGENTS.md) | Java 8、Netty、EventLoop 亲和、复用 Core。整机预算涵盖 OS、同机服务、JVM、堆外、栈及内核 socket。客户端独立。 |
| [12 月 20 日计划](20261220-rss-dns-rpc-transport-core-plan.md) | A-01～A-06 已有部分实现和验证，补 A-02/A-04 与饱和语义。A-07 原 60 分钟要求由本次 30 分钟总上限覆盖。保留成功率、QPS、延迟和吞吐判断标准，缩短的采样须披露，未覆盖项单列。 |
| [12 月 6 日复测清单](20261206-rss-weak-post-opt-verification-checklist.md) 与 [历史数据](../test-benchmarks.md) | 复用 socket 定位、单因素对照及隔离原则。旧 896 MiB、长流、额外长稳矩阵不在本次运行。此前批量收包、ACK、预算和 FEC 修复已有实现，先核对运行时是否生效。 |

**范围外**。不重写传输协议，不新增并行 RPC 栈，不修改认证、加密、端口策略或生产 sysctl，不取消 FEC、切换和背压来提高分数。不把旧协议和新协议端点混用。只在隔离测试设施模拟故障，不影响线上服务。

## 2. 实施顺序与改动边界

主代码根为 `rxlib/src/main/java/org/rx/`，测试根为 `rxlib/src/test/java/org/rx/`。下文 `core/` 指主代码根下的 `net/transport/core/`。类名对应同名 Java 文件。未标拟新增的入口已在基线源代码或仓库索引定位。所有调参值和新门槛均为拟定实验值，未经验证不得改变生产默认值。

先做 T01。T02、T03、T04 可并行编写互不冲突的测试，T03 与 T05 涉及同一会话类，依次合入。T05 根据确定性复现、已有原始记录或离线回放选择候选，T06 固定制品，T07 只运行一次，T08 复核与回滚。窗口中不改代码，若只在实测中找到新线索，保留证据并标为待验证，禁止用下一轮未测改动替换验收制品。

### T01 · P0 · 冻结版本和测量契约

1. 核对工作树、远端提交及构建参数。审查时 `rss-21@37eed67e3` 与报告临时基线 `8bb1587ae` 不同，后者未在远端找到。先查执行机器上旧制品的完整 SHA-256、构建日志与依赖。仅有 `0240681037f4…`、`2b8c3a994056…` 前缀不能证明版本一致。禁止复制源码覆盖分支。
2. 定义 OLD 为 RPC 迁移前可追溯的 JDK 21 配套制品，源码参照 `4c241a50d`。BASE 为 `d6b419005` 对应的可追溯 JDK 21 双端制品。FIX 为本次优化经正式合并构建的双端制品，H 为固定版本 Hy2 BBR。记录各自完整提交、依赖差异、构建命令、JAR/程序摘要、JVM、系统、CPU 限额、MTU、配置摘要、实际 profile。OLD ↔ BASE 判断 RPC 迁移影响，BASE ↔ FIX 判断本次修改，OLD ↔ FIX 判断累计变化。缺某版本仅将对应格记为缺证，禁止冒名替代。
3. 先找历史脚本和原始产物。若脚本可用，提取无凭据的负载与计量逻辑。拟新增仓库入口 `tools/rss/bench30.py`、`tools/rss/test_bench30.py`，只负责时间表、已有驱动适配、汇总和清理。找不到驱动时以隔离回环 echo、固定 5 ms resolver、带序号的校验流实现等价输入，导出驱动版本；缺少等价协议能力则明确跳过对应比较，不伪造历史口径。
4. 运行清单的输入字段为 runId、版本与两端制品路径及摘要、测试环境标识、角色、端口、上游、驱动名、profile、MTU、JVM 参数和输出目录。凭据从执行环境读取，禁止写入清单。每次运行记录 `manifest.json`、`samples.jsonl`、`events.jsonl`、`summary.md`、`cleanup.json`。每条采样含 runId、slot、相对单调毫秒、版本、链路、方向、角色、进程、请求数、成功数、超时数、字节、CPU 时间、队列、内存和计数器增量。原始记录保留本地，入库汇总去掉凭据、域名、用户、真实地址和业务 payload。缺失为 null 并写原因，禁止补零。

### T02 · P0 · 修复测试误判与 RPC 计时

- **端口夹具**。修改测试 `net/socks/SocksProxyServerIntegrationTest` 的 `adaptiveNoHopStreamCoexistsWithHoppingStreamOnSameServer` 与 `adaptiveNoHopHonorsNegotiatedMtuThroughForwarderWhileHoppingCoexists`。当前只设置 udpHop，`net/socks/SocksProxyServer` 在 first=0 走单端口分支。测试在回环预占一对连续空闲 UDP 端口 p、p+1（1024 ≤ p ≤ 65534），用 `SocksConfig.setDailyPortRange(p + "-" + (p+1))`，释放后立即建服。仅 bind 冲突重选，最多 8 对，断言失败不得重试。新增未设置范围时不跳端口的反例，生产默认不改。
- **黑洞夹具**。修改测试 `net/transport/core/NativeTransportSessionTest`。现有中继在丢弃前累加 c2sCount，第二场景沿用旧值。各阶段新建中继或取增量，分别记录收到、实际转发、服务端接受握手、应用执行、响应、首次 TCP 拨号和关闭时间。以服务端接受计数确认 ACK 单向丢失。首次拨号在 `core/multiplex/MultiplexTransportSession` 两处 tcpFallbackDialCount 增加点取单调时间，测试钩子默认关闭。应用执行以唯一请求号去重统计。
- **切换计时**。复用 `core/path/ControlTimingPolicy.computeColdUdpWindowMillis`，窗口为 min(600, 剩余毫秒整除 3)，预算不足 1 ms 时不得新增等待。默认预算 3,000 ms 下，冷故障自开始连接至首次 TCP 拨号 ≤700 ms。热故障自“存在待完成请求”和“认证回包停止”两条件同时满足起 ≤850 ms 发起拨号。两种情况均以同一计时起点至完整回环响应 ≤3,000 ms，不能每次 get 重新获得 3 秒。另测请求已被服务端接收后才丢回包，防止把未发送误作已确认。以默认策略验证两次独立成功探测和关闭 TCP，缩短恢复周期的现有用例保留为快速回归。
- **饱和语义**。修改测试 `util/rss/RssDnsRpcTransportTest.baselineSingleRssUpstreamObservation`。保留池 1～2、3 个冷 key、1,500 ms 截止和 1,800 ms resolver 延时，断言三条均在预算加 100 ms 回环容差内给出预定 SERVFAIL，输出 satFailOrServfail=3、无旧 resolveHost、迟到答复不污染下一次租用。另设 5 ms 正常组，3/3 NOERROR、地址与 ID 正确。分开统计成功响应和失败返回。若底层实际超时未转 SERVFAIL，沿 DNS 入口核实并修复，禁止放宽为任意错误。
- **池压力**。在 `net/rpc/RemotingDeadlineTest` 与既有 ObjectPoolV4HardeningTest 覆盖借用排队期间切入/退出 CRITICAL、取消与迟到响应。记录池容量、借出、等待、超时、归还、直接内存和压力来源。保留控制面保底容量，禁止把 fork 隔离或禁用压力检测当作修复。

### T03 · P0 · 定位 256 B 整轮丢失，保证首包生命周期

修改测试驱动，分别验证原入口、独立直连 echo、单个全新代理会话和复用会话。确认实际协议，按路径记录下表适用阶段，不经过的阶段写 N/A，不能把 Shadowsocks 测试默认当作 SOCKS5。拟新增测试 `net/socks/RssUdpColdStartTest.java`，复用 Z3CarrierAndDatagramTest 的夹具。

| 首个异常阶段 | 观察点 | 证据成立时的处理 |
| --- | --- | --- |
| driver / associate | 驱动初始化、真实 send 返回、Socks5Client、入口接收计数 | 每轮独立 ID，socket 就绪后才启动发送。初始化失败单列且计入计划包分母，禁止预发业务包掩盖冷启动。 |
| lease / session | `util/rss/RssUpstreamManager` 及 `core/multiplex/MultiplexSessionPool.acquireSession` | 只在该路径确实使用时记录。区分租约失败、父会话失效和握手超时。仅移除同代失效对象，旧回调不可关闭新会话。 |
| open / bind | `MultiplexSessionPool.openDatagramFlow` → `MultiplexTransportSession.openDatagramFlow` → `net/socks/RssNativeHub.onOpenDatagramFlow` | 分开统计冷 SESSION_OPEN、热 DATAGRAM_OPEN、OPEN_RESULT、出口 bind。已有热开流重试上限 16，检查定时器、截止和重复 openId 处理，不叠加应用重发。bind 失败显式返回失败，关闭与 bind 成功竞争时释放出口 socket。 |
| first send / echo | 首包入队、实际出站、echo 收发、回到入口、驱动接收 | 用轮号和序号去重。首包未交给出口且明确未执行时才能在原截止内交接一次。已交付或结果未知时禁止重放业务包。区分错误源地址、分片、过期、背压和回包超时。 |

若复现“就绪前丢首包”，先复用原 early datagram 与现有队列，禁止同一包被两处持有。确须暂存时只在一个入口持有，每流上限 32 包且 ≤64 KiB，全局新增占用 ≤1 MiB，计入既有内存预算，任一超限丢新包并计数。寿命取原 TTL 与开流剩余时间较小值，未设置 TTL 时只用开流截止。成功按序交接，失败、取消、超时或重载在所属 EventLoop 上清空，ByteBuf 与预算各释放一次。已在途请求不得因重复 ACK 多创建出口。只修复复现的路径。

### T04 · P1 · 区分 DNS 排队、网络与合并开销

1. 修改 `util/rss/RssDnsInterceptor.fetchProxyFresh/fetchViaRpc`、`net/rpc/Remoting` 的采样点，复用 `org.rx.diagnostic.DiagnosticMetrics`。分解缓存、合并等待、池等待、连接/开流、写排队、服务端解析、客户端收到响应和分发。两端各自用单调时钟算耗时，不能相减两机时间戳。对相同 key 记录 leader 数、waiter 数和最后完成时间。主机名不进指标标签。
2. 分开测首连首查、连接已热的唯一冷 key、16 同 key 合并、热命中。若重复 RPC，修正同代同路由同权限的在途合并，失败和取消仅移除当前 future。若服务端已回而等待者仍排队，沿现有完成回调释放，去除证实重复的调度，禁止在 I/O 线程同步等待。若主要差异在网络，保留策略并报告分布，不以缩短超时改善 P99。
3. 保持 `resolveDnsDeadlineMillis` 的统一截止，配置 0/1000/3000/10000 ms 分别得到 3500/1500/3000/8000 ms，方法更短预算优先。保留 RCODE、TTL、ID、用户隔离、代际检查和 DNS Core 缓存语义。复用 `util/rss/RssSupport.applyRpcTransport`，C 组只保留一个明确上游。专用映射可用时单测 UDP，缺映射的 TCP-only 作为功能反例，不混算。

### T05 · P0 · 将 CPU、丢包和四流吞吐定位到具体路径

先取 BASE 证据，按下列顺序检查。每次只修改一个已证明的问题，拆分为可独立撤销的提交，附最小失败用例和修复前后计数。无证据时仅增加诊断和复现用例，禁止同时更换拥塞控制、增大缓冲和调重试。

| 顺序与入口 | 现状及验证 | 成立条件与拟实施动作 |
| --- | --- | --- |
| 1. `net/Sockets.configureUdpRecvBatching`、`net/socks/RssNativeHub.dispatchUdpDatagram/onIngressReadComplete`、`core/multiplex/NativeSessionAcceptor` | 已有 maxMessagesPerRead=64，Epoll 且 0 < 最大报文 ≤4096 B 才配置批量接收，目标缓冲 32 KiB。记录每个实际 channel 的类型、allocator、slot、每次 readComplete 包数和耗时，区分外层 MTU 与 8 KiB 应用报文。 | 若符合条件的入口丢失批读配置，复用原 helper，禁止覆盖为单包。若同 loop 重复提交，保留每个被触碰会话每批一次收尾，跨 loop 走原安全投递。异常、关闭路径也清队列。大报文不得截断。 |
| 2. `core/multiplex/MultiplexTransportSession.createSessionSendBudget`、`core/stream/SendBudget`、`core/path/UdpPacingScheduler` | WEAK 初始 4 MiB/s、15 ms、64 KiB 上限。复用 tryReserveReliable、submit、drain、nextDelayMillis、fastPathSends、queuedBytes、maxBulkQueueDwellMillis 和三类队列。核对 fast path 与排队路径扣费及剩余预留归还。 | 若同样流量在突发回放可稳定触发丢弃，且排除接收配置缺失，先把 WEAK 的字节上限单独试为 32 KiB，保持 15 ms 和速率不变。控制、交互通道与其他 profile 不改。若令牌不足走原 nextDelayMillis 定时器，禁止轮询。仅回放丢弃减少 ≥50%、实测吞吐保留 ≥95% 且 CPU 不增加超过 5% 才保留。 |
| 3. `core/stream/SharedSessionCongestionControl.computeFairStreamCwnd`、`MultiplexTransportSession.recomputeActiveBulkStreamCount` | 已按 nsndQue 或 nsndBuf 有积压计算活跃流，缓存至少为 1。逐事件回放四流启动、一个流清空、ACK-only、关闭和重新写入，比较缓存和扫描真值。 | 若缓存跨更新周期失真，统一两处统计谓词，在队列跨空、关闭、切换时标脏，下一次分配前在 loop 内合并重算。不得每 ACK 全表扫描。保持原远端窗口和发送上限，控制与事件流分开统计。 |
| 4. `core/internal/vendor/kcp/KcpCore`、`core/stream/KcpEngine`、`core/fec/FecStats` | 按新传、快速重传、超时重传、ACK、校验/副本、控制及封装分账。记录 RTT、cwnd、交付量、recoveredBytes、unrecoverableGroups、lateOrDuplicateShards、encodeNanos、decodeNanos。 | 回放顺序、乱序、重复 ACK、已恢复分片和迟到原包。若同一交付重复记账，按现有会话/流/序号状态只在首次确认记交付，不抑制合法重传。若可选冗余挤占可靠预留，修正既有 shedQueuedOptionalBulk 的选择与释放，不能丢已接受的可靠数据。 |
| 5. 热点与内存 | 用现成采样或窗口内 JFR 取 CPU、分配栈、GC 和 EventLoop 停顿。先排名，再核对每 GiB 事件数。 | 只处理占 CPU 样本或分配字节 ≥10% 且可由回放复现的热点。复用已有池化 ByteBuf 和计数器，避免跨线程共享可变缓冲。变更后比较同负载 CPU、分配、直接内存峰值和泄漏检测。无法等量采样时不把差异计作收益。 |

突发字节计算沿用 `min(cap, max(8192, rateBps × burstMs / 1000))`，其中 rateBps 的单位为字节/秒。初始速率下原值约 62,915 B，候选 32,768 B。用假时钟在 0、1、15、500 ms 补充令牌，覆盖休眠后首次发送、同一毫秒连续 drain、单个包恰好足额、少 1 B、预留取消及 clear。现有控制/交互队列各 256 包，bulk 软限 512、硬限 1024 包及 2 MiB 均不调大。硬限前 1、恰到、超 1 逐项验拒绝、恢复和引用计数。

**归因规则**。每秒按进程、网络命名空间、socket inode 和本地端口对齐 `ss -u -a -n -m -p` 的 rb、r、drops、实际 SO_RCVBUF、命名空间 UdpRcvbufErrors 和应用接收量。socket 重建重置基线，计数回退不作负增量。外置载体分别记录前端和后端 socket。命名空间总量无法归属时只作为背景。同一秒共现仅为线索。用 1 ms 发送量直方图、批读取包数、loop 延迟和重传时序区分突发、消费停顿、反馈放大，禁止用系统总量断言单应用根因。

### T06 · P0 · 功能验证与制品冻结

优先用已有测试工作流，必要时在仓库根执行以下 PowerShell。测试改动先在 master 以 JDK 8 验证。新增测试文件落地后再运行对应目标。不要把测试构建跳过或未匹配当成通过。

```powershell
git status --short --branch
git fetch origin master rss-21
java -version
$rpc = 'RssDnsRpcTransportTest,RemotingDeadlineTest,NativeTransportSessionTest,RemotingTest,RemotingTransportConfigTest,RpcLeaseAbaAndDualSaturationTest,ObjectPoolV4HardeningTest'
$data = 'RssUdpColdStartTest,Z3CarrierAndDatagramTest,Z5WeakPerfAndDynamicDeadlineTest,KcpCoreAndEngineTest,R3FecKcpOptimizationTest,TransportCoreTest,TransportPathManagerTest,Z2NativeMultiplexAndZeroRttTest'
$integration = 'SocksProxyServerIntegrationTest,ShadowsocksServerIntegrationTest,Socks5ClientIntegrationTest,RrpIntegrationTest,DnsServerIntegrationTest,R5GfwCleanupEgressAndFastRpcTest,RssUpstreamManagerTest,RssReviewFixesTest,RssStandardSocks5DnsTest,RssTest#dnsAopInterceptsShadowAndSocksTcpUdpAcrossRulesMixedUpstreamsAndServerGuard,DnsRecordExchangeTest,Z4DnsCoreUnifiedCacheTest,NetObjectPoolAndSocksV4Test'
foreach ($suite in @($rpc,$data,$integration)) {
    mvn.cmd -pl rxlib -am "-DskipTests=false" "-Dio.netty.leakDetection.level=paranoid" "-Dtest=$suite" test
    if ($LASTEXITCODE -ne 0) { throw "Failed $suite" }
}
```

T02/T04 必跑 rpc 与 integration，T03/T05 必跑 data 与 integration。修改共享内核后执行三组及模块全量回归。串行运行占端口、DNS 全局状态或压力注入的测试，finally 还原配置、清缓存和释放资源。出现 CRITICAL 时保留首轮现场，允许独立 JVM 单次诊断，原失败仍需原组合修复验证。核对 Surefire 逐类执行数、失败、错误、意外跳过和 LEAK。确保常规测试不隐式启动独立长压。

分支集成仅在执行阶段进行。本计划提交不操作 rss-21。功能代码验证通过并提交 master 后，在干净且与远端对齐的 rss-21 上执行 `git merge master`，保留 JDK 21 打包配置。检查 `git merge-base --is-ancestor master rss-21` 退出码为 0。JDK 21 复跑三组并执行 `mvn.cmd -pl rxlib -am "-DskipTests=false" test` 与 `mvn.cmd -pl rxlib -am "-DskipTests=true" package`，每步失败即停。记录测试提交、打包提交与双端摘要。通用修复返回 master，禁止在 rss-21 手工覆盖或 cherry-pick。

## 3. 统一计量和通过标准

### 3.1 各组相同的采集口径

- 吞吐 = 窗口内接收端校验通过的有效字节 / 有效测量秒数 / 1024。四流用共同起止时间，另列每流值及 Jain 指数 `(Σx)² / (4 × Σx²)`。失败流按 0，四流全零直接失败。CPU 成本 = 进程 user+sys 增量秒 / (有效字节 / 2³⁰)，额外列出载体和总进程成本。分母为零时标失败，禁止输出 0 成本。
- 线放大 = 传输外层同一观测点双向 IP 字节 / 有效业务字节。重传、ACK、冗余均计入，禁止两端重复计量或叠加隧道内外层。DNS 与数据能分端口时分别采集，无法拆分时只报混载总数。预热、切换及稳态单列。不同轮先算配对比值再取中位数，禁止选择最优轮。
- UDP 业务成功率 = 校验通过且唯一的按时回包数 / 计划包数。另报实际发送成功率、发出后回包率、初始化失败率、整轮零回包数、重复、迟到、乱序和截断。每轮发包结束后最多等 2 秒，轮次间不串号。驱动尚未执行的整组为缺证，与执行后初始化失败区分。
- DNS QPS = 预期 RCODE 且答案匹配的完成数 / 秒。按场景和并发分桶，P50/P95/P99 使用升序第 ceil(p × n) 项。成功延迟、失败耗时、超时数分别列出，合并组用最后一个请求完成时间。每桶成功样本 <100 时 P99 只展示，不给通过结论。RPC UDP 字节占比、请求成功率、TCP 拨号数独立。
- 每秒汇总 CPU、进程 RSS、堆、堆外、GC、线程、FD、连接、池借出、等待、在途、队列峰值、预算、丢弃、重传、探测、fallback 和 EventLoop 延迟。每 10 秒采集整机可用内存、cgroup memory.current/stat/events、CPU throttling。未安装 cgroup 时保留整机指标，避免内存重复相加。热路径使用 loop 内原始计数和固定直方图，异步导出，禁逐包日志。标签只用角色、载体、阶段和结果枚举。

### 3.2 判定分层

| 类型 | 可判定条件 | 门槛 |
| --- | --- | --- |
| 必须 · 正确性 | 无损可控链路及功能夹具 | 两种 UDP 包长各 0 整轮失败、100% 唯一交付。强制丢包阶段单列，传输可靠流校验错误、重复执行和泄漏均为 0。正常混载零整轮失败，弱网两种包长分别报总成功率，目标 ≥98%，不低于同条件基线。 |
| 必须 · 防回归 | FIX / BASE、FIX / OLD 同配置分别比较 | 下载、上传、四流及混载吞吐各 ≥95%，单位 CPU 与放大各 ≤105%，四流 Jain ≥0.90。不同环境或缺样本时不得发布“无回归”结论。 |
| 继承 · DNS | 对应链路及同并发基线 | 成功率不下降。无损 UDP 及切稳 TCP 分开要求 QPS ≥95%、P99 ≤110%。弱网目标 P99 ≤90% 或 QPS ≥110%。另查 P50 和合并耗时，增加 >10% 须提供分段原因。 |
| 拟定 · Hy2 效率 | 同载体、方向、MTU 和负载 | 第一目标下载/上传 ≥80%、四流 ≥90%，CPU ≤2 倍、线放大 ≤1.6。远期目标分别为 95% / 95% / 100%、1.5 倍和 1.35。单轮只作线索。 |
| 必须 · 资源 | 独立 1 vCPU、768 MiB 整机测量 | 无 OOM、LEAK、未处理异常、池耗尽或持续控制饥饿。排空后测试借出、pending、待写、未释放预算为 0，关闭夹具后测试连接、定时任务及 FD 回到基线。常驻池保留量单列。 |

## 4. T07 · P0 · 运行条件与时间保护

执行前优先复用已有原始证据。若需要实测，默认选独立 1 vCPU、768 MiB VM，客户端独立固定，记录两端 JDK、CPU、JVM 参数及 netem 生效方向。仅进程 cgroup 限 768 MiB 或更大 VPS 不能证明整机达标。rx-linux ↔ vps247 仅可使用隔离测试端口和目录作外部观察，替代对应窗口，不叠加时间。所有故障与缓冲配置实验仅在完全隔离、可回收的测试设施进行，不能隔离则报告未测。

- **前检**。确认无遗留同名任务，双端进程及端口归属无冲突。按 AGENTS.md 避开全部生产目录、端口和服务，记录生产 MainPID、启动时间和健康状态。固定单上游、RSS WEAK、隔离 VM 默认测试 rmem_max=212992 B、同一应用数据、相同路径 MTU、相同运行资源和日志级别。对照双方关闭 PARANOID。提前准备制品、echo、resolver 和环境，但不得提前发压或让多组服务同时挤占单核。只允许一个调度器持有测试资源。
- **拟新增命令**。在仓库根执行 `python -m unittest discover -s tools/rss -p test_bench30.py`，再执行 `python tools/rss/bench30.py --manifest manifest.json --dry-run`。仅当确需测量且前检通过，执行一次 `python tools/rss/bench30.py --manifest manifest.json --max-seconds 1800`。dry-run 只校验时间表、摘要、隔离和端口清单，不启动负载。实跑前先原子写入本次验收唯一 runId 和启动标记。
- **截止**。首个预热开始前记录单调时钟 t0，各阶段用绝对偏移，剩余时间 = max(0, min(阶段结束, t0 + 1800 s) − now)。参数默认 1800，只接受整数 1～1800，提前截止时截断并标为不完整。子任务只继承剩余时间，远端设独立硬超时并预扣通信余量。每次请求的超时不超过阶段剩余时间。禁止自动重试整轮、补时和并行叠加。进程重启检测到已启动标记时仅允许回收和读结果。
- **故障保护**。生产进程变化、健康失败、隔离失效、校验失败、OOM、LEAK 或无人监护的远端任务立即停压。仅回收本次 runId 创建且进程启动时间匹配的子进程、监听和测试规则。控制连接中断时由测试端看门狗停止。计时结束后只允许无负载清理、核验与离线汇总。

## 5. 唯一压测时间表

区间左闭右开。总计 540 + 180 + 240 + 810 + 30 = **1,800 秒**。各槽按表中顺序串行执行，切换、重启与预热消耗本槽时间，超过准备期则记录有效时长。测量不足原定时长 80% 的子项不参与通过判定。无效槽不顺延。

| 相对时间 | 秒数 | 版本、输入和目标 |
| --- | ---: | --- |
| 00:00–09:00 | 540 | 裸 UDP，9 × 60 s。三轮顺序为 OLD / BASE / FIX，BASE / FIX / OLD，FIX / OLD / BASE。同轮用相同种子 271、272、273。RTT 80 ms，双向各独立丢 2%。每槽 0–8 s 启动预热，8–22 s 下载，22–36 s 上传，36–56 s 四并发，56–60 s 取数与停服。 |
| 09:00–12:00 | 180 | FIX，4 × 45 s，固定 RTT 80 ms、无人工丢包。独立测试 VM 的 rmem_max 依次 212992、1048576、2097152、212992 B。每槽重建 socket，0–8 s 读取有效缓冲与预热，8–40 s 持续上传，40–45 s 采样和回收。结束恢复 VM 原值并验证。 |
| 12:00–16:00 | 240 | 4 × 60 s，A=FIX 裸 UDP、B=H 裸 UDP、D=H 外置载体、C=FIX 外置载体。沿用首段子窗口和弱网参数，统一种子 274。只作 A/B、C/D 横向诊断。C 只有独立映射配置就绪才计 UDP RPC。 |
| 16:00–29:30 | 810 | FIX，默认测试缓冲 212992 B，裸 UDP 连续混载，使用下述 13 分 30 秒剧本。严格报告实际有效负载时间、成功轮数和未完成操作。 |
| 29:30–30:00 | 30 | 停止发新请求，前 15 s 排空并取尾值，随后关闭测试夹具、校验资源、停止剩余测试进程。30:00 到点不得再发压。 |

**固定负载**。下载循环 12 MiB，上传循环 6 MiB，四条并发下载各循环 3 MiB，不等待其他流整批完成才续发。采用固定种子不可压缩数据，每 64 KiB 校验序号和摘要，窗口尾只计完成校验的块，主动截断单列。首段三轮分别混入并发 1、6、32 的冷 DNS，固定回环 resolver 延迟 5 ms，每 2 秒同步发一批不同 key，另每秒一个控制探测。相同并发只在同轮内配对，各并发仅一轮，三轮整体中位数只体现混合负载趋势。DNS 并发批次的冷 key 互异，禁止将同 key 合并结果并入其 QPS。Hy2 对照四槽均关闭额外 DNS 和探测业务。

**缓冲结论**。确认每次真实 rb 改变后，以两次 212992 的平均值为参照。两端基线吞吐相差超过较大值的 15% 时判漂移。否则在同一负载下，若某档 socket drops / GiB 下降 ≥80%、吞吐提升 ≥10%、CPU 成本不增加超过 5%，记录最小满足档和额外内存。基线零丢弃或缓冲未实际改变时不得归因为缓冲。即使满足也不修改生产默认值。

**混载剧本**。相对本段开始，0–30 s 就绪和预热，30–210 s 为 RTT 1 ms / 0% 丢包，210–810 s 为 RTT 80 ms / 双向各 2%。每轮依次 4 MiB 下载、2 MiB 上传、2 × 2 MiB 并发下载、3 次 Ping、全新会话 100 × 256 B 和 20 × 8 KiB UDP（间隔 10 ms）、10 个不同冷 key、5 个热命中、一次 16 同 key 合并。每秒另发一次有唯一 ID 的 RPC 探测，故障前保持一条可校验的在途可靠流。

- 第 300–325 秒在隔离夹具同时阻断数据和控制 UDP 共 25 秒，TCP 保持可用。记录丢包开始、首次拨号、首个成功响应、连续两次恢复探测、切回及 TCP 释放。单列最大相邻有效交付间隔，比较传输前后摘要与服务端执行次数。
- 第 540 秒对测试配置做一次真实代际重载，使用等价目标、改变测试路由标识，保留一个旧代在途请求。核对旧响应不覆盖新代、旧资源在 60 秒加一次既有巡检内释放。发生错误恢复测试配置快照并记失败。
- 不用 13.5 分钟混载声称连续 30 分钟长稳。原计划独立 TCP 稳态全矩阵、每格三轮 120 秒及一小时资源曲线不在本次执行，额外缺少的同条件基线、样本量或环境以“未验证”列出，不追加压测。

## 6. T08 · P0 · 验收、回退和交付

| 需求与优先级 | 实施 | 验收用例与证据 | 当前状态 |
| --- | --- | --- | --- |
| R01 MUST 可复现、可计量 | T01、T06 | A01 缺少摘要、上游混选、无效端口、计数器重置各注入一次。驱动拒绝错误配对或将指标标为缺证。历史 20 个 98.55% 与 3 个 0% 的模拟输入得到 85.70%。 | 待核制品 |
| R02 MUST 测试可信与无损切换 | T02、T06 | A02 两个既有失败、默认无范围反例、冷黑洞、单向 ACK 丢失、热黑洞、空闲、只丢一包、慢 resolver。冷启动、单向丢失和热故障按 T02 验证时限与执行次数，热故障另验会话 ID 与恢复。后三种健康或空闲场景无误拨号。 | 已有部分测试 |
| R03 MUST 普通 UDP 首包 | T03 | A03 两种包长 × 冷/复用 × 正常、首次 OPEN 丢失、首个 RESULT 丢失、bind 失败、取消后迟到成功，共 20 个确定性组合。冷组丢首次 SESSION_OPEN，复用组丢首次 DATAGRAM_OPEN，RESULT 指实际承载开流结果的回包。复用父会话时每例新开 flow。无业务包丢失注入时前三类成功且业务只交付一次，后两类明确失败或取消，无残留 FD、预算或引用。 | 整轮失败待定位 |
| R04 MUST DNS 与池 | T02、T04 | A04 正常/故意饱和、截止值边界、CRITICAL 恢复。16 和 32 同 key 各 1 次 RPC，热命中新增 0，全部 ID/TTL/RCODE 正确。直连、专用映射、无映射分组验证。 | 待补断言 |
| R05 MUST 共享传输性能 | T05、T07 | A05 假时钟预算边界、ACK 与四流回放、收包批次、背压和释放全部通过。按第 3 节列出全部方向的防回归结果及最先异常的阶段。 | 回归原因未定 |
| R06 SHOULD Hy2 效率目标 | T05、T07 | A06 按载体输出六项吞吐、单位 CPU、线放大和样本数。无有效比较时单列原因。不得用效率目标替代 R05。 | 待测 |
| R07 MUST 30 分钟硬限与隔离 | T01、T07 | A07 假时钟验证 0、1、1799、1800、1801 秒输入，0 和 1801 拒绝。模拟阶段超时、时钟回拨、重复启动、失联和 Ctrl+C。确认无越界发压、无遗留测试任务、生产状态不变。 | 本次用户约束 |
| R08 MUST 发布判断 | T06、T07、T08 | A08 JDK 8/21 逐类报告、祖先关系、制品摘要、资源曲线、恢复/重载时间线、排空前后快照与回滚记录齐全。缺证不算通过。 | 待实施 |

**回退原则**。任一可靠数据损坏、重复执行、资源未归还、控制饥饿、误路由或防回归不达标，停止推广。先恢复隔离环境，保留失败制品和最小重现。只撤销已归因的优化提交，在 master 用正向 revert 保留历史，再按项目流程集成。保留测试和诊断。版本回退使用上一对验证过的客户端、服务端与对应配置，禁止新旧协议混跑。计划不直接触发生产切换。

**交付物**。实施完成时在 `docs/test-benchmarks.md` 追加提交、平台、时间预算、实际时长、未测项、分组数据和结论。只在确认重大根因或架构决策后更新 `.ai-agents/network_and_proxy.md`。报告将功能正确性、防回归、Hy2 目标和资源四项分别标为通过、失败或证据不足，并附 T01 五份产物的位置。禁止只交最佳值或用隔离复跑抹去原组合失败。
