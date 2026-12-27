# RSS 交接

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
