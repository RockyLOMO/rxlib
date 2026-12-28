# RSS 交接

## 当前交接 · 生产日志专项优化（流复位降噪、Humongous GC/Fury/Caffeine 治理、首连重连与公网 IP 冷却、多上游子集路由）（2026-12-28）

2026-12-28，`D:\projs\rxlib`（`master`）。针对线上 `rssClient` / `rssServer-main` / `rssServer-vps247` 日志巡检与 JFR 剖析结果，完成三类根因优化与多上游子集路由增强，并在 `rssClient` 线上完成 `gemini` 路由热更新验证。

### 代码改动与验证

- **问题 1（Native v4 正常流复位刷屏）**：`MultiplexStreamChannel.StreamResetException` 在 `reasonCode == 0` 正常关闭时跳过栈帧采集，`TransportServer` / `TransportClient.handleError` 将正常关闭降级为 `DEBUG`（保留 `onError` 事件与关闭语义），非零复位码保留堆栈与 `ERROR`。
- **问题 2（16 MiB Humongous GC、Fury 线程churn、Caffeine 拒绝与 SerialGC）**：
  - `HybridStream()` 与 `Serializer.serialize(...)` 默认按 `DEFAULT_INITIAL_CAPACITY = 4096` 惰性分配并按需扩容至 16 MiB（保留显式 2/3 参容量契约）；`FurySerializer.serializeToBytes` / `deserializeFromBytes` 直编 8 字节帧头绕过 `HybridStream`/`ByteBuf`。
  - `FurySupport` 静态切换 SLF4J 并新增跨线程有界 `FuryPool`（`FurySerializer`、`FuryRemotingCodecFactory` 经 `FuryCodecSupport.sharedFuryPool` 复用），消除空闲超时线程重复构造 `Fury` 与刷屏 stdout。
  - `MemoryCache.CAFFEINE_EXECUTOR` 优先 `Tasks.tryExecute`，被 `GLOBAL` 拒绝时内联执行防止 `RejectedExecutionException` 与 `policyMap` 泄漏。
  - `deploy/rss-svr/start.sh` 默认 `GC_OPTIONS` 切为 `-XX:+UseSerialGC -XX:-OmitStackTraceInFastThrow`（支持环境变量覆盖）。
- **问题 3（首连失败永久离线、延迟订阅与公网 IP 退避）**：
  - `TransportClient.beginNativeConnect` 首连失败（`reconnect=false`）且 `isShouldReconnect()` 为真时调度指数退避重连，且 `awaitReady` 在 `isShouldReconnect()` 为真时不取消底层建连 `Future`。
  - `Remoting.ClientRef.deferredEvents` 记录首连离线期被延迟的 `SUBSCRIBE`，在首次 `onClientSessionReady` 原子补发（含竞态保护与 `detachEvent` 清理）。
  - `RxConfig.NetConfig` 更新默认 `publicIpEndpoints`（去除不可达 `api.ipify.org`，将 `ip.3322.net` / `icanhazip.com` / `checkip.amazonaws.com` 前置）；`PublicIpObserver.BackoffState` 对失败源执行 `60s -> 180s -> 600s` 冷却与 60s 限频 WARN，Pass 1 优先健康源、Pass 2 兜底。
- **多上游子集路由增强**：`UserRuleMatcher` 新增逗号分隔 `proxy:<id1>,<id2>` 解析与校验，`RssUpstreamManager` 新增 `selectCompatibleUpstreamForIds` / `selectDnsCandidatesForIds` / `pinnedPeers`（严格按能力健康过滤与 fail-closed，不越界泄露到子集外上游）。
- **线上 `rssClient` 实时配置（热重载生效，未重启进程）**：`/home/rss/conf.yml`（备份 `/home/rss/conf.yml.bak.20261228_gemini_route`）已新增 `main-udp2raw`、为 `6896 (rGrey)` 和 `6898 (zangshuyuan)` 配置 `keyword:gemini` 路由至 `main`/`main-udp2raw` 并更新 `publicIpEndpoints`，已端到端验证通过并登记于 `d:\projs\rss-env\AGENTS.md` 与 `d:\projs\rss-env\rss\readme.md`。
- **验证结果（本地 Claude CLI 串行执行）**：
  - `bash -n deploy/rss-svr/start.sh`：PASS。
  - `mvn -pl rxlib,rxlib-x -DskipTests=false test-compile`（JDK 21 `--release 8`）：BUILD SUCCESS。
  - 定向单测 20 个测试类（Batch A+Z2 98/98 + Batch B 55/55，去重共 **150 项**）：全部 PASS（0 fail / 0 error / 0 skip）。
  - 能力目录已同步更新至 [rss-transport.md](../../docs/rss-transport.md)、[transport.md](../../docs/reference/net/transport.md)、[rpc.md](../../docs/reference/net/rpc.md)、[IO.md](../../docs/reference/IO.md) 与 [rss-wow-endpoint.md](../../docs/rss-wow-endpoint.md)。
- **待确认项**：尚未合入 `rss-21`（注意 `rss-21` 当前检出在独立 worktree `C:/Users/Youfan-PC/.codex/worktrees/rss-whitelist-fix/rxlib`）、尚未 `git push` 或重新打包部署生产 JAR。

## 历史交接 · RSS KCP 性能追近 Hy2 与运行基线收口（2026-12-28）

2026-12-28，`D:\projs\rxlib`。**统一开发与验收基线已落入 [AGENTS.md](../../AGENTS.md)**：性能开发、调优、原生加速与实网验收统一以 **Linux、1 vCPU（单线程 CPU）、JDK 21、896 MiB 整机 OS 内存** 为准；`master` 对 **JDK 8 仅要求编译与基本运行兼容不报错**。下方各历史交接节保留原样作追溯。

### 代码与验证结论

- `master`（`3d37afd1d` → **`ef59b5f2a`**）已干净合入 `rss-21`（**`61e2e4606`**），未推送、未替换生产服务。能力目录已同步至 [transport.md](../../docs/reference/net/transport.md)。
- 核心改动：① `org.rx.codec.NativeCrypto` 统一收口 6 处 AES-GCM/HMAC 至 AWS-LC（`AmazonCorrettoCryptoProvider:2.6.0:linux-x86_64`，不全局注册，`-Dapp.net.nativeCrypto=false` 可回退 SunJCE）；② `PathCongestionSignals` + `DeliveryRateWindow` 消除高吞吐 Startup 反复重入锯齿与 `minRtt` 漂移；③ `UdpPacingScheduler.canAcceptParity` 校验缓冲带 + `FecEngine.setParityAcceptGate` 预检门控 + 流通道低丢包 `20:1/20:2` 限档 + `InputOutputByteTableCodingLoop` `code2Rows/code3Rows` 与 `0/1` XOR；④ 基于 `vps247` JFR 剖析新增 `ReusableHeapScratch`（消除逐包 `PoolArena`/`LongAdder` 分配并激活 `SessionPacketEnvelope` 4 B 前缀零拷贝 AEAD 路径）、`KcpSegment.dataLen`、`UdpFinalEgressGuardHandler` `voidPromise` 批量计数及 `AdaptiveZlibEncoder` 指数退避复探。
- **验证与 3 分钟实网对照（`run3min-steady4`，`rx-linux` ↔ `vps247`，两端确认 AWS-LC `selfTest=PASSED` 且清理/恢复完全通过）**：
  - 定向单测：`master` 13 类 **104/104 PASS**、`rss-21` 打包 4 类 **40/40 PASS**，均 JDK 21 + `PARANOID LEAK: 0`；可执行包 `SHA-256: 41be77cae837924ec671617e3a1da243fada5c8f566e93594196901d6683ffe4`。
  - 90s RSS KCP vs 90s Hy2（服务端 `-Xms48m -Xmx112m -XX:+UseSerialGC`）：**四流下载 `6,317.7 KiB/s`（65.7% Hy2，`t≥12s` 稳态 `6,756.0 = 70.2%`，末 6s `8,075 = 83.9%`，Jain `1.000`，0 丢包，CPU `119.73 s/GiB`、Loop `94.9`、GC `0.7`）**；**单流上传 `3,792.0 KiB/s`（99.5% Hy2，vs Hy2 `3,810.3 KiB/s`）**。
- **待确认项**：是否将生产 [start.sh](../../deploy/rss-svr/start.sh) 的 `GC_OPTIONS` 收口为 `-XX:+UseSerialGC`（1-vCPU 896M 实测 GC CPU -96%）；另有下节保留的游戏小包尾延迟专项待续。

## 历史交接 · 轻量 Transport Core 和游戏延迟

2026-12-28，`D:\projs\rxlib`。优先保证游戏小包按时交付，关注负载下的 P95、P99 和抖动。其次看流量成本，吞吐只作回归对照。允许增加能降低延迟的 CPU 或内存开销，服务端仍按单核、768 MiB 整机核算。精简处理流程、重复实现和缺少实测收益的逻辑，保留设计注释。下面各节按历史阶段保留，以本节为当前目标。

### 代码和取舍

- `master@f31186906` 精简，合入 `rss-21@f9c18ae47` 做实测。此后 `fda430cd9` 把设计说明补在共享实现旁，合入 `rss-21@0cfe1ff1f` 重打包。相对 `0bf640807`，Core 生产代码扣除空白和注释净减 706 行，纯注释行由 1798 增至 1822。未推送、发布或替换生产服务。
- 实现位于 `rxlib/src/main/java/org/rx/net/transport/core`。两端共用 `DefaultTransportSession.InboundHandler` 和 `TransportPipeline.installSessionCodecs`，v3/v4 共用 `internal/SessionPacketEnvelope`。保留两种线格式、密钥派生、认证及重放状态隔离。原公开方法可继承调用，外部反射若只看声明方法需核对。清除死状态、重复分片元数据、常驻构造矩阵和只在局部基准获益的 RS 成对展开。见[公共能力目录](../../docs/reference/net/transport.md)。
- `UdpPacingScheduler` 与 `SendBudget` 复用既有普通额度，交互首份最多预支一个路径 MTU，控制预算独立。固定时钟复现普通额度恰好耗尽且队列为空时应发 200 字节、旧版实发 0。这个修复仅有确定性的准入证据，不能代表公网尾延迟改善。

### 验证结果与边界

- JDK 8、21 各 21 类 169 项，收尾注释后各再跑 5 类 45 项，JDK 21 打包通过。公网包与重打包的 11 个变动类经 `javap -p -s -c -constants` 比对一致。Python 离线 15 项通过。独立 QA 复核 Java 66、Python 15 项通过。未跑全量。见[五分钟实测及包摘要 §21](../../docs/test-benchmarks.md#21-2026-12-28--轻量-transport-core-与游戏延迟对照)。
- rx-linux → vps247，单次 300 秒 `rxperf-2812-1247` 已结束，测试目录、进程、端口均已清理，内核上限已恢复。临时证据在 `%TEMP%\ai\20261228\rss-lean\rxperf-2812-1247`，勿上传原始目录或配置。基线为 §20.6 的 POST。128 B、目标 50 Hz，按精简前 / 精简后 / Hy2 排列，小包 P95 分别为只发小包 357 / 210 / 156 ms，四流 502 / 677 / 286 ms，上传 417 / 740 / 178 ms。上传时 250 ms 内到达率分别为 61.7% / 45.1% / 77.0%。**有负载时尾延迟退化，游戏目标尚未达到。**
- 各阶段换本地 UDP 端口，首次建路、预热残留、短窗口和不同饱和速率都会影响结果。新版上传开始前接收队列约 2.3 MiB，服务端编译线程在两个负载窗口各占约四成单核。现有探针跟踪 WEAK 多路会话，游戏走独立的 [Shadowsocks 增强 UDP](../../docs/reference/net/socks.md#普通-udp-出口与首包)，还无法确定卡顿由哪一段主导。

### 续接入口

> 先读 rxlib 的 AGENTS、当前交接和实测 §21，核对分支与工作树。复用 `tools/rss/traffic.py`、`RssUdpColdStartTest` 和 `NativeDatagramFixture`，在本地用同一游戏 socket 贯穿空载、定速下载、定速上传和排空，与换端口建路对照。单列首包及持续游戏 P95、P99、抖动和未交付。沿 `SocksUdpUpstream.initUdpFirstDatagramAsync → RssUdpFirstSession → TransportPathManager` 核对首次握手、队列和实际发送时刻。限核串行，先证明等待发生在哪一段再改共享实现。现有公网预算已用完。

## 单核启动、发送复用与上传超时

- 本轮唯一 600 秒 `rxperf-2812-1151` 已用完。rx-linux 和 vps247 都已核验监听、进程、目录清理及内核原值。见[实机及回放结果 §20](../../docs/test-benchmarks.md#20-2026-12-28--单核启动kcp-发送开销与上传重传)。本机临时证据在 `T:\TEMP\ai\20261228\rss-single`，其中配置和原始日志勿上传。
- `master@e0bc5bf99` 去除启动阶段网卡和整份配置输出，跳过禁用的诊断，用现有 Lazy 首次异步访问 /hf 才建立 HTTP 客户端。两条传输路径复用 KCP 分包分类、RS 原包前缀和严格模式单包 RTT 观测。BASE / Hy2 / FIX 为 `0e0c08d6e`、两端原二进制、`188740945`。vps247 就绪 45.99 / 1.46 / 40.31 秒，四流 2267 / 11019 / 2894 KiB/s，上传 2997 / 5554 / 2889 KiB/s。FIX 单位 CPU 四流下降 21.81%，上传增加 10.85%，未过推广门槛。
- 上传 36 秒，JIT 和 GC/VM 线程合计 102.33 → 132.48 CPU 秒/GiB，事件循环 141.78 → 137.12。测试 socket 丢弃 2407 → 9209。后 24 秒会话级超时占首发 37.78% → 48.08%，快速重传 31.34% → 18.55%，合计略降。FIX 仍有两个流对象，现有探针不能按上传流精确归因。两个 RSS 包均已实测脚本生效，接收 4 MiB。保留现有内核、RTO 和拥塞控制参数。
- 公网后 `master@8c0cf9b5f` 将同一收发时刻的严格 RTT 观测跨报文合并，`55ba2f76b` 修复 TCP_PREPARE 早于首次拨号时间发布的测试竞态。JDK 8、21 各 139 项，改动测试同步后另跑 JDK 8 该类 4 项，独立 QA 75 + 4 通过。当时收尾包为 `rss-21@41d224506`，仅 KcpCore.class 与 FIX 有差异。固定时钟 64 段、每包 16 条 ACK 训练，228 ms 返回确认且只丢末段时，重传 17 → 1。
- 受限接收端的隔离单流回放，8 秒预热加 16 秒计量的四次合并，POST 吞吐比 FIX 低 16.82%，超时几乎持平。24 秒预热加 36 秒计量的一组反序对照，POST 吞吐高 5.80%，超时 1.93% → 1.55%。预热影响很大，保留短时回归。POST 后续已作为 §21 的公网基线，上传只计量 7 秒，较长窗口仍未验证。

## Hy2 就绪、四流与上传同窗口对照

- 本轮新增的 600 秒已用完，运行号 `rxperf-2812-1102`。沿用 rx-linux 与 vps247 的隔离连接方式，已核销端口、子进程、目录、生产服务身份并读回网络原值。原始证据位于本机临时目录 `T:\TEMP\ai\20261228\rss-combined`，不要上传包含运行配置的目录。详见[结果与证据 §19](../../docs/test-benchmarks.md#19-2026-12-28--四流与上传同窗口复测)。
- master `37957fe4c` 在 tools/rss 的 traffic.py 抽出 `listeners_ready`，同一快照分别确认代理和回环目标 PID、协议、状态和端口。每版端到端探测后，四流、上传分别预热 24 秒并按接收端计量 36 秒，间隔 4 秒。公网包依次为 `5d8042944`、Hy2、`16db3036d`。四流依次 2167 / 11483 / 2121 KiB/s，上传 2633 / 4965 / 3061 KiB/s。相对 Hy2 两个方向都未达到目标。
- 四流控制队列中位数 255 → 0 包，超时重传字节 / 首发 32.04% → 7.47%，首段吞吐仍低。Linux 启动脚本将 vps247 接收上限提至 2 MiB，监听 socket 实测 4 MiB。上传丢弃 34470 → 1322，但两版均只剩单条上传流的后 24 秒，超时重传占比 24.28% → 32.01%。保留 RTO 和缓冲策略。下一步应分别复现编译负载与接收积压，关联发包、收到数据、ACK 和重传时间，再评估发送节奏。
- 后续 master `0a22687c9` 只调整共享 RS 编码循环，补 R3FecKcpOptimizationTest 和传输能力目录。JDK 21 回放每 GiB 编码时间减少 14%–16%，整链路未证实提速，JDK 8 局部基准有升有降。与公网包分开记录。JDK 8、21 各 93 项，离线 13 项，独立 QA 隔离临时数据库后通过 Java 45 项和 Python 13 项。rss-21 `9d7de4115` 已打包，未推送、部署或补跑公网。

## 四流重传与 Linux 启动参数

- 目标为解释超时重传占比上升，优先复用共享传输层，在 Linux 每次 RSS 启动时检查有效的网络优化。新一轮 600 秒 `rxperf-2812-0944` 已用完，测试资源和两端原始参数均已复查。见[实测与诊断 §18](../../docs/test-benchmarks.md#18-2026-12-28--四流复测ack-排队与-linux-接收上限)。本地证据在 `T:\TEMP\ai\20261228\rss-rto`，勿上传含运行配置的原始目录。
- 背压前后公网 4204.8 → 3275.2 KiB/s，前 40 秒占净差额 86.3%。Hy2 目标就绪竞争，仅有独立的 6 秒预热加 6 秒计量样本 10933.3 KiB/s。未过推广门槛。当前 10 分钟额度没有剩余，未推送或部署。
- master `a197bd74d` 将 ACK 副本限制在现有可立即使用的控制额度内，`734994c72` 抽出 `DeliveryRateWindow`，避免反向小确认误设初始带宽。固定反馈延迟回放 22270.9 → 24298.1 KiB/s，超时段数 157253 → 4。变延迟下复现并修复控制额度滑落。未用公网验证本轮新代码。
- `968700243` 和 `d0e67bdf8` 在 RSS 两个 Linux 入口前共用内置脚本，只将不足的 `net.core.rmem_max` 提到 `Sockets` 的 2 MiB 请求值。dash 用 read 读取 procfs 会截断，已改固定 /bin/cat。回环 1024 包 839 → 0 → 839 丢包。实际启动不会在退出时复原，测试工具已还原。可用 `-Dapp.rss.tuneRmem=false` 关闭。
- 功能合入 rss-21 `16db3036d`，双 JDK 专项先 124 项，脚本修正后各重验 8 项，最终独立 QA 59 项 PASS。后续优先分开核验 Hy2 目标监听与代理监听，双端分别采集 ACK 额度与队首等待，再做同窗口公网四流和接收瓶颈对照。

## 四流下载与 UDP 接收缓冲

- 用户本轮追加 600 秒，允许沿用上次测试机连接方式，仅复测四流并核对缓冲。`rxperf-2812-0022` 已用完，双端测试目录、端口与生产身份核验完毕。原始证据和四流回放在本机临时目录 `T:\TEMP\ai\20261228\rss-four`。详见[实测与诊断 §17](../../docs/test-benchmarks.md#17-2026-12-28--四流下载回归与-udp-接收缓冲)。
- master `22cd662f1` 修复 KcpCore、KcpEngine 受阻重传的重复处理，`fd2c45907` 在 RssNativeHub 双向合并刷新，`6608064d8` 用 Sockets 统一 6 处 UDP 初始化，`41e92c81b` 扩展 tools/rss。rss-21 在 `2b3c28cff` 打包。双 JDK 专项各 131 项，独立 QA 36 项 Java、12 项 Python 通过。
- 公网四流上轮 1076.3、候选包 956.8、Hy2 9640.5 KiB/s。对上轮双向 IP 速率 +0.35%，IP 倍率 +12.9%，79.5% 的有效字节差额出现在末 20 秒。性能未通过，停止推广。不能用本地回放认定公网已恢复。
- vps247 普通 SO_RCVBUF 受 rmem_max 限制，2 MiB 和 8 MiB 均读回 416 KiB。同机临时 Netty Epoll socket 有 CAP_NET_ADMIN 时强制请求 8 MiB 读回 16 MiB，与 Hy2 对应源码吻合。两版四流正式窗口均未见两端测试 socket 丢包。未改权限、内核、协议或默认值。
- 公网结束后在本地用两个各 1 核的隔离 JVM、两端各自的全局恢复预算与 96 MiB 服务端堆外上限复现 OOM。第二次跨高水位未立即暂停，KCP 接收前的 Netty 待写队列达 44.88 MiB，未计入恢复预算。master `af1bf0feb` 改共享 TcpBackpressureHandler，补 TcpBackpressureHandlerTest 和网络能力目录。rss-21 `5d8042944` 与公网候选包逐类对比仅背压类改变。双 JDK 各 69 项追加专项通过。
- 新包完成本地 12 秒预热和 60 秒四流校验，待写采样峰值 0.25 MiB，直接内存 34.44 MiB，吞吐 22723.5 KiB/s。上轮、回退前加同款背压修复分别为 20116.8、20126.5 KiB/s。用 `split5-FIX`、`split6-BP`、`split7-*` 对照，前期缺少模块开放参数的回放不可计入。复现程序见临时目录 `Four.java`、`split5-src`、`pair5.py`、`pair7.py`。
- 最终独立 QA 为 INCONCLUSIVE。追加背压的 Java 48 项和 Python 12 项命令均通过，逐类核对后 DeepSeek 审核两次超时。此前 36 + 12 的 PASS 不覆盖背压修复。
- 优先定位超时重传占比上升及公网末段放大，按秒对齐队列、ACK、RTO、FEC、应用交付与编译负载。新包未经公网验证，本轮无剩余公网预算。未推送或部署。

## 上传与 Hy2 预热对照

- 用户追加一次 600 秒，只比较前后版本和 Hy2 直连，统一预热和接收端校验。唯一有流量窗口 `rxperf-2712-2339-b` 已用完且清理，生产状态未变。原始数据在本机任务临时目录 `rss-upload`。详见[实测与诊断 §16](../../docs/test-benchmarks.md#16-2026-12-27--rss-上传回归分析和-hy2-预热对照)。
- master `9fe657b8c` 修改 KcpCore、共享及独立拥塞控制、SendBudget 和 RssNativeHub，`6a6ffb968` 扩展 tools/rss。rss-21 `afcff07c1` 对照 §15 原包 `418838a45`。双 JDK 各 71 项，独立 QA 31 项 Java、11 项 Python 通过。
- 正式窗口上传 +28.3%，单流下载 +14.7%，四流 −16.1%，四流单位 CPU +16.0%。未通过防回归，未发布。上传服务端接收队列仍溢出，四流正式窗口两端测试 socket 未见丢包。两者分开诊断。
- 后续本地优先补持续四流回放，分离确认处理与共享限速的影响，记录每 RTT 重传、预算、排队和事件循环耗时。保持现有协议和默认值。再次公网对照需新预算。

## 多上游分流、传输性能和 UDP 可靠性

- 目标见[实施计划](../../docs/plan/20261227-rss-transport-performance-and-udp-reliability-plan.md)。本轮用户将 rx-linux ↔ vps247 公网测量和混载合计限制为一次 600 秒。构建和回归串行，避免本机 CPU 饱和。
- 基线为 master `d6b419005`，RPC 前为 `4c241a50d`。原临时制品已找到，分别从源码重建。保留 UDP-first、TCP 接管和自动恢复，保持 WEAK、FEC 和生产网络配置。
- 主要改动在 `util/rss` 的用户路由与 DNS、`net/transport/core` 的确认计数、发送预算与开流生命周期、`net/socks` 的 UDP 出口、`net/rpc` 和 `core/ObjectPool`。配置见 [RSS 传输](../../docs/rss-transport.md)。
- 已确认补洞累计 ACK 重复计段、可靠预留误拒和取消后晚到的 UDP 出口未关闭。公网整轮零回包的归因仍需证据。
- 实施提交见 master `2966d0b8f` 及之前各专项，rss-21 `418838a45` 打包。双 JDK 专项各 303 项通过，模块回归存在分组复测、JDK 8 专项和 JDK 21 临时证书提供方差异。未做发布。详情见[测试与基准 §15](../../docs/test-benchmarks.md#15-2026-12-27--rss-多上游传输可靠性与公网对照)。
- 600 秒窗口 `rxperf-271226-2201` 已用完并清理，两端生产状态未变。禁止复用本次预算重跑。公网短样本未接近 Hy2，直连四流缺测，256 B 318/400，8 KiB 35/80（含零收轮）。本机临时记录在 `T:\TEMP\ai\20261227\rss-transport`。
- 后续先对齐 19900/udp 接收队列、EventLoop 消费和重传，区分大包分片与回程超窗。需要另行安排独立资源和压测预算。保持单一传输内核、现有安全和 FEC 默认值，不凭短样本改生产参数。
