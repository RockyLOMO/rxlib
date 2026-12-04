# RSS weak 前置测试与证据采集执行计划（中档模型专用）

> 父计划：[20261204 RSS weak 专项 V2](./20261204-rss-weak-uplink-performance-and-runtime-hardening-plan.md)，冻结版本 [60dd32f](https://github.com/RockyLOMO/rxlib/blob/60dd32f76ab772187c467e386862cd56814dfb22/docs/plan/20261204-rss-weak-uplink-performance-and-runtime-hardening-plan.md)。本文件把 Q0、Q1、Q2/Q3 的诊断数据及 Q5 的资源预算预筛独立成可委派任务；不替代父计划的代码修复、安全与最终验收。
>
> 目标：中档模型完成环境核验、可重复测试、证据采集及压缩交接；主模型负责因果归因、修复设计、代码 Review 与最终决策。长任务全部由脚本/实际执行宿主运行，不能假称后台执行或伪造结果。

## 0. 任务边界（先读）

- 必读本文件、AGENTS.md、父计划 §3–9/§15–17、docs/test-benchmarks.md §11–12（按需定位，不必阅读全仓或全部历史计划）。
- 用户最新基线优先于 AGENTS 旧 768MiB：Server 1 vCPU / 896MiB OS 整机；Client 不限制单核，RSS 进程树与可归属资源总预算 <4GiB，按边际收益选型。128 端口只用于实验，生产默认 512 不变。
- **只测，不修**：允许新增/完善独立测试脚本、隔离配置、采样器、结果汇总和测试文档；禁止修改生产 Java 算法、协议、安全、默认参数、部署配置，禁止发布、替换生产 JAR、改生产 sysctl/防火墙。缺失内部指标标 null + 原因 + 建议埋点位置，交主模型；不为获取指标擅改热点代码。
- 保持 Native weak、FAST、旧 SOCKS5 增强兼容、普通 UDP 无 ARQ、udp2raw cipher none/合法外部认证、hop/raw 互斥。仅测试合法自有/获授权端点，使用合成数据、临时用户和受限密钥配置；不记录密码、token、grant、业务明文或私钥。
- 禁止为跑完而跳过失败、换版本、改组定义、降低门槛。没有权限、环境或脚本时记录 BLOCKED；不擅自操作生产。测试方案不要求中档模型完成 1h 最终验收、S06–S11 修复或全量双 JDK 测试，留给后续主计划。

## 1. 入口与测试环境

- 先检查工作树、分支、远端、现有 JAR 与测试脚本，禁止覆盖用户已有修改。固定一个当前候选制品供 A–F 全部使用；记录 master/rss-21 完整 SHA、JAR SHA256、JDK/Netty 与实际构建来源。若需构建，遵守 AGENTS 的 Java8 master→merge master→rss-21 JDK21 流程，在独立 worktree 完成；不要仅为本次文档或测试合并/推送分支。测试命令需显式 -DskipTests=false（若运行 Maven 测试）。
- 复用已归档的本机脚本 `D:\projs\rss-env\rss\tools\bench-rss-vps247.py`，先检查实际存在性、--help、实现、退出码及结果 JSON；脚本在相邻私有工作区，GitHub 当前仓库不保证可读。历史命令（仅已知 A–D 参数，不承诺支持 E/F）：
  ```powershell
  python D:\projs\rss-env\rss\tools\bench-rss-vps247.py --groups C,D,A,B --rss-protocol native --rss-zero-rtt true --rounds 2 --dl-mb 12 --ul-mb 6 --conc 4 --conc-mb 3 --with-udp --with-failover
  ```
  本次实际用3轮起步，按脚本已验证的参数实现；缺 E/F 时只扩展隔离 benchmark harness，先单组 smoke；不得猜测不存在的参数。前置性能矩阵不开故障注入，故障测试单列。
- 测试机器：遵循 AGENTS §9 与 rss-env/readme.md 中授权信息。既有 vps247 为 1vCPU/960MiB 且有生产服务；优先独立 896MiB VM，若只能用现有机，标记 actual_server_mem_mib=960 / strict_896=false。cgroup 只能限制服务，需扣除 OS/必要服务预算，不能标为整机硬限。禁止通过压满宿主来模拟896MiB。
- 测试端口、目录、进程、nft table/qdisc 必须独立且具有 run_id 所有权。生产 9900/tcp、8082/tcp、9910/udp、20000–20511/udp 及本机生产 6885/6896–6899、/home/rss-svr 全部避开；实际占用以启动前探测为准。候选临时 hop 24000–24127 仅在授权隔离环境、无冲突时使用。
- 建立 before/after inventory：生产 PID/端口/健康、测试进程、独立规则与路由、临时文件、sysctl、qdisc、内存。先执行 cleanup 自检和 smoke。无隔离权限则只运行不改变宿主的合法测试；不在共享主机直接写全局 rmem_max、tc、nft；严禁 flush 全局规则、杀同名进程、清全局 conntrack、将秘钥传入 argv 或提交仓库。
- 客户端固定可用 CPU、初始内存预算与 JVM 参数；记录硬件、OS、电源模式、后台负载、JDK、CPU affinity、网卡和测试方向。先保持当前配置，不因切换载体同时改变内存；资源扫描后再确认最终组合。

## 2. 执行队列（可恢复、少打扰主模型）

| 任务 | 优先 | 工作 | 输出 | 是否必须 |
|---|---|---|---|---|
| P00 | 0 | 环境/制品/脚本检查 + 六组 smoke | manifest、环境与清理记录 | 是 |
| P01 | 0 | A–F 同窗短流三轮 | 主对照表、原始逐轮数据 | 是 |
| P02 | 0 | A–F 长流、hop 至少3次切换 | 秒级吞吐、切换事件、burst | 是 |
| P03 | 0 | socket级 drop 与缓冲 A/B/A | buffer sweep、drop证据 | 是；权限不足 BLOCKED |
| P04 | 0 | 方向损失与重复种子 | 受控弱网对照 | 是；无隔离环境 BLOCKED |
| P05 | 1 | 上下行 CPU/alloc、KCP/FEC/CC/pacing 诊断 | hotspot及可用内部指标 | 按分支触发 |
| P06 | 1 | Server/Client 内存收益预筛 | 预算、峰值与拐点候选 | 是；可在核心证据完成后交付 |
| P07 | 1 | 旧增强、历史 pacing 版本与受管 raw 对照 | 差异与复现数据 | 条件触发 |
| P08 | 0 | 清理、机器可读结果与主模型交接 | HANDOFF.md、summary.json、索引 | 是 |

- 脚本按 case_id 独立执行，结果立即写盘、原子更新 manifest，记录开始/结束、命令脱敏、退出码、timeout、异常与清理。状态 PENDING/RUNNING/PASS/FAIL/INVALID/BLOCKED/SKIPPED；PASS 表示该测试完成且完整性成立，不等于性能门槛达标，另有 gate_status。FAIL 保留；INVALID 只用于客观环境/配置错误，原记录不可删除。恢复时跳过已有有效完成项，RUNNING 残留先清理并标 interrupted，不从头重跑。失败最多一次同配置诊断复跑（两次均保留），不得重试直到成功。
- 使用脚本承担长时运行和采样，保存进度到文件。模型不需要逐包/逐秒读取、不需要每组结束唤起主模型；执行宿主支持恢复时从 manifest 继续。若无长期任务能力，明确交接未完成状态，不承诺异步完成。
- 默认分阶段筛选，不做全笛卡尔积；先核心 P00–P04，采集完即可提交第一版 HANDOFF；P05–P07 用条件表执行。主模型无需等非必要全量实验；安全阻塞/生产风险立即停止并报告，不继续试错。

## 3. P01/P02：三载体六组正式前置对照

| 组 | 协议 | 载体 | 条件 |
|---|---|---|---|
| A | RSS Native weak | 裸 UDP | hop/raw off |
| B | Hysteria2 BBR | 裸 UDP | hop/raw off |
| C | RSS Native weak | 外置 udp2raw | hop off |
| D | Hysteria2 BBR | 外置 udp2raw | hop off |
| E | RSS Native weak | hop 128 | raw off |
| F | Hysteria2 BBR | hop 128 | raw off |

- C/D 同外部二进制、raw/auth/cipher 参数、有效 MTU；E/F 同临时128端口范围、双方能支持的共同周期（30s 候选），记录实际生效差异。核实 hop 真实目的端口和切换事件；RSS 若仅一对端口在轮换，标明 effective_port_count，不当作全128范围等价。不开 raw 的组确认无测试 udp2raw 进程/转发；确认实际 Native / BBR、无非预期 fallback。
- 三轮交错候选顺序：R1 A B C D E F；R2 F E D C B A；R3 C D E F A B。执行前冻结顺序，记录时间；若线路波动过大或近阈值，再加2轮，禁止择优删轮。同一时段独立完成，不并发抢同一 VPS/端口。每轮开始/结束采集 RTT、UDP echo、系统负载；echo 是往返送达率，不冒充单向损失。
- 每组每轮短流：cold/warm HTTP ping（3/5次，样本少只报原值与中位数，不伪造稳定P99）、12MiB单下载、6MiB单上传、4×3MiB并发下载、普通 UDP 256B 100PPS/至少150–200包、8KiB至少60包。记录每条流、聚合吞吐和 SHA。使用固定合成不可压缩 payload、同目标服务/入口，另有可压缩测试时分开报告。
- 长流：同制品每组分别持续 UL/DL 60–300s 或100MiB，另测4流（优先 UL、短流已测4DL）；hop 组至少实际切换3次，必要时延长测窗。按秒记录 unique bytes、线字节、socket drops 与CPU；切换前后1–5s单列。若长流筛选成本较高，先每组1轮长流，C/D/E/F与异常组扩展至3轮；这不是父计划最终验收。
- 每个阶段固定相同 server/client资源、接收缓冲、网络/目标、有效 MTU、负载和安全配置；不因载体切换顺便修改 OS 或 FEC。确认实际 SO_RCVBUF（并非仅配置请求），差异不可消除则记录并判定可比性。

## 4. P03：接收缓冲区因果对照（仅隔离授权环境）

先从 P01/P02 找到最慢上传组 C 或其他异常组，并保留相同载体的 Hy2 对照及一个健康 RSS 裸 UDP/hop 对照。

1. 固定 JAR/CPU/Client/线路/MTU/CC，采集基线 rmem_max、实际 socket recvbuf、rmem_alloc、drops。分别定位 RSS fixed UDP、udp2raw、Hy2 的 PID/FD/inode/local endpoint；系统 UdpRcvbufErrors 不是 socket 专属证据。
2. 在可独立控制的环境，依次比较系统当前值（历史212992 B，不能假定当前相同）、512KiB、1MiB、2MiB、4MiB rmem_max。只改变这一项并重新创建测试 socket；实际 SO_RCVBUF 受应用请求和 Linux 内核加倍记账影响，不能将两者混为一谈。若存在合法应用配置，另做256/512KiB、1/2MiB socket请求单因素对照；若硬编码不可调，标 BLOCKED，不修改 Java。
3. 先每档1次6MiB+60s上传筛选，选最小有效档与原值做 A/B/A 再验证，累计至少3轮可比较数据；必要时比较相同条件的 Hy2。若提高缓冲后 drops 与重传同步下降、goodput提高且回退复现，则标支持假设，不宣布唯一根因。
4. 保存修改前后真实配置与 cleanup 结果。无隔离环境/权限时只做读取及现状基准，写 BLOCKED+缺口，严禁修改生产系统值。
5. 输出每档实际 buffer/吞吐/接收队列峰值/drops/CPU/线流量/RTT/P99/内存，推荐最小候选值；若性能无改善，停止继续盲目扩大，转 P05。

## 5. P04：受控弱网

- 只在独立 VM/netns/已授权测试链路做损失注入，不在生产网卡加 qdisc。先核查实际 RTT（180ms 是目标总RTT，不是每方向额外180ms）。每方向 loss 独立记录，保持合成负载和同一制品。
- 首筛 180ms RTT、双向各0/5/10%独立丢包，六组短流/上传优先；固定3个随机种子，如实现不能固定种子则明确记录实际注入设置和重复次数。增加单向上行10%、单向下行10%（另一方向0%）用于区分 ACK loss 与数据 loss；再按需要补突发2–5包、乱序、20/80/300ms和1/3/15%。
- 先一次筛选，再对差距大或接近门槛的组完成3轮（最多5轮）。报告实际方向性收发计数、注入位置、目标RTT和测得RTT；实网与netem结果分开。若只在本地可测，高损实网证据仍为 NOT_TESTED。
- 记录可靠流 SHA、失败、恢复重传、UDP送达/重复/P99、TTFB、流量、CPU；不能把短探测零丢包当全窗零丢包。

## 6. P05/P07：条件触发的深入采样（不改产品代码）

| 发现 | 必做下一步 | 对应父计划 |
|---|---|---|
| A/E 正常、C 慢 | C/A/E 同窗采集 Client UDP→raw→Server raw→loopback 的 burst、socket drops及两端 udp2raw CPU；D/B/F 对照 | U02/U08 |
| C/D 均慢 | 相同载体外部开销、OS/loopback、实际接收缓冲与MTU | U01/U02/U08 |
| A/C/E 均慢或 drops 消失仍慢 | KCP/CC/pacing、接收处理率、目标TCP背压、CPU profile | U03/U04/U06/U07 |
| ACK/重传/线流量偏高 | 按方向采集 ACK/control、RTO、FEC group/recovery；现有合法诊断开关可做单因素实验 | U05 |
| E/F 跳跃时卡顿 | 实际端口、切换时刻、NAT/转发、丢包/短流、socket数量 | U00a/S10 |
| 冷/热延迟或DNS尾部高 | 分阶段 OPEN/RESULT、目标 DNS/CONNECT/首响应、RPC与队列 | U09 |
| Native 独有异常或 pacing 版本疑点 | L0旧R1–R5、同JAR L1 socks5/N1 native，及65372f84/5449223c/a2a132b5可用历史制品同条件复测 | U00/U04 |
| 外置raw正常、受管raw异常 | managed vs manual相同版本/端口/认证/实际MTU，单实例、正常退出/受控子进程故障（仅隔离） | S06/S10 |

- CPU/alloc profiler 仅在独立测试进程中采样，推荐已有 async-profiler/perf/JFR 按权限与版本选择；上传接收端和发送端分别取30–60s热样本，至少一组无采样对照。采样开销与工具不可用写清楚；保存 top20热点、自耗时/总耗时、原始profile文件索引，不把归一化CPU高直接当计算热点。
- 采集网络统计时用已授权测试流量、限制抓包长度/时间/文件大小，优先包长时间戳/统计而非完整 payload；原始文件留本地受限目录。跨机时钟未校准不能直接相减求单向时延。无法取得内部计数时保留 null，交主模型补埋点。
- P05 现有诊断参数只有在确认真实支持、不会弱化安全/改变公开契约时才使用；不得凭计划候选值造参数。KCP-only、ACK单发等只在既有合法隔离诊断入口存在时进行，正式 A–F 保持默认 weak。禁止自行决定改变生产算法。

## 7. P06：资源预算预筛

### Server
- 1vCPU / 896MiB OS 整机优先。记录 MemTotal/MemAvailable、swap、JVM heap/direct/native、线程栈、OS/内核 socket、udp2raw、必要服务、cgroup peak/events。测当前默认和现有候选 Xms128m/Xmx160m/direct160m/1 reactor；只有存在证据显示 GC、堆外或队列受限才细化，其他变量冻结。
- 预算不等于实际RSS，不能相加各理论上限当作已用。960MiB历史结果与896MiB实测分开。无严格环境时标 BLOCKED，不假造768/896通过。

### Client
- 固定 Server 与线路/CPU，先测现状，再以512MiB、1/1.5/2/2.5/3/3.5GiB作为RSS进程树**总预算**候选，含JVM+子进程及可归属资源，不是 Xmx。通过隔离服务限制与已有可配置heap/direct/池参数实现，记录每档真实限制与占用。无法安全实现的档位标 BLOCKED。CPU不限制为单核，测试中固定。
- 每档短流 UL/DL+4并发、短交互、UDP/DNS与高并发（先8/16/32流筛选），记录峰值/空闲/回落、GC、CPU、P99、失败及流量。先每档1轮，可能拐点的相邻档3轮，必要时5轮；出现平台即停止扩大。
- 候选平台：相邻档吞吐改善低于3–5%且P99/CPU/失败率无超出测量波动的实质改善。以128/256MiB细化，选较低有效预算加实测需要的余量。例如2GiB平台+128MiB=2176MiB，仅是候选上限不是强制使用量；更低档已足够则更低。保持<4096MiB，不无脑扩池。预筛只提供证据与候选，不决定生产 JVM 默认，不在此做最终1h验收。

## 8. 必须采集的数据字典

每个 case 至少一条 JSON，所有数值带单位或字段后缀；缺失 null + missing_reason，不能用0冒充未测。内部数据若当前版本无暴露接口不阻塞基本六组测试。

| 分类 | 字段（必须/条件） |
|---|---|
| 身份与环境（必须） | run_id,case_id,round,group,protocol,carrier,code_sha,jar_sha256,jdk,netty,hy2_version,u2r_sha256,os,kernel,cpu_quota,server_mem_mib,strict_896,client_budget_mib,actual_jvm_flags,config_hash,seed,utc_start/end |
| 实际载体（必须） | hop_enabled,hop_range,hop_interval_ms,effective_port_count,hop_count,hop_events,raw_enabled,raw_mode,cipher_mode,auth_mode,effective_mtu,tcp_fallback_bytes,rpc_bytes,verified_protocol |
| 线路（必须） | rtt_ms min/median/max、实际注入上下行loss、echo_sent/received、CPU steal、背景负载、网卡/loopback counters |
| 业务（必须） | workload,direction,concurrency,expected_bytes,completed_unique_bytes,elapsed_s,goodput_kib_s,sha_ok,ttfb_ms,latency_samples,udp_sent/received/duplicate,timeout,error,exit_code,ok |
| 网络成本（必须） | WAN tx/rx IP bytes/packets（同一边界，不把两端重复相加）、外部控制开销、wire_amp、socket_id/inode/role、requested/actual_rcvbuf_bytes、rx_queue/peak、socket_drop_delta、UdpRcvbufErrors_delta、softnet_drop_delta |
| 资源（必须） | client/server JVM/Hy2/u2r CPU seconds 分项、kernel/softirq（可分离时）、CPU s/GiB、RSS/PSS/heap/direct、FD、threads、GC次数/暂停、memory.current/peak/events、swap、OS MemAvailable、采样点时间 |
| KCP/FEC（可用时） | unique/first/fast_retx/rto_retx_bytes、ACK/UNA/SACK、srtt/minrtt/rto、cwnd/sndwnd/rmtwnd/inflight、actualK/M分布、首传/重传/mixed、parity/shed/recovered/useless、encode/decode ns |
| CC/pacing（可用时） | rate/BDP/token/budget、local_reject、queue dwell P50/P99/max、drain/flush/tick、wakeup/packet、EventLoop lag、receiver pressure、目标TCP水位 |
| burst（P05触发必采） | capture_point、direction、window_ms=1/2/5/10/20、packets/bytes P99/max、间隔分布、时钟来源、采样丢包、trace索引 |
| 安全/清理（必须） | production_before_after、owned_processes/rules/files_removed、sysctl/qdisc_restored、credential_redacted、cleanup_ok、evidence_paths、missing_reason |

计算统一：goodput=完成唯一业务字节/1024/实际传输秒；另列端到端含握手耗时。wire_amp=同一观测边界双向IP字节/有效业务字节；CPU s/GiB=累计CPU秒/(有效字节/2^30)，区分JVM/外部/整机，不将挂钟作CPU。部分失败保留实际完成量与失败标记，不进入“成功传输中位数”而不披露成功率。短流/少样本不伪造P99；原始样本不足标注。各比较以同轮配对为主，同时报中位数比与各轮比值，样本少不声称统计显著。

## 9. 输出目录、脚本和主模型交接

建议在既有 rss-env 测试工具输出目录按 run_id 创建（路径可按实际工作区调整，不把大型日志或密钥提交 Git）：

```text
weak-pretest/<run_id>/
  manifest.json            # 冻结制品、计划版本、环境、case状态、断点
  cases.jsonl              # 每次尝试一条，包含失败/无效/重试
  summary.json             # 机器可读汇总、配对比、gate_status、缺口
  carrier-matrix.csv       # A-F × round × workload
  buffer-sweep.csv         # P03
  loss-matrix.csv          # P04
  memory-sweep.csv         # P06
  samples/                 # 双端秒级吞吐/资源/队列，带单位
  evidence/                # 精简日志、profile、受限抓包统计、工具版本
  cleanup.json             # 生产健康、所有资源恢复证据
  HANDOFF.md               # 主模型优先读，<=150行，建议2000–3000 tokens
```

- 使用脚本生成 csv/json/汇总，不依赖模型手算大量数字；每个汇总指标可追溯 case_id 与相对文件路径。压缩/轮转大日志，保存可复现命令、文件 SHA、环境和失败原因。输出不得引用不存在的文件；私有证据留授权工作区，提交仓库仅脱敏小型测试代码/报告（遵循用户授权与分支流程）。
- HANDOFF.md 固定格式：
  1. 一段结论：已完成/阻塞、最有价值发现（区分观测与假设）、是否需要主模型介入。
  2. A–F 表：每组 DL/UL/4DL 中位及范围、成功率、CPU/GiB、wire_amp、socket drops、实际hop次数与可比性。
  3. 比值：A/B、C/D、E/F，及 C/A、E/A、D/B、F/B，按UL/DL/并发分别报告；C/D与E/F各方向80%门槛不互相替代，当前只是前置结果。
  4. buffer A/B/A、损失方向、burst热点、内存拐点的关键证据及证据文件/行索引。
  5. 失败/未测/环境差异（含 strict_896=false 时说明）、清理状态、生产是否完好。
  6. 建议主模型先读的**最多5个**证据文件或源码位置、仍待验证的假设、下一步最小实验（不直接提出大规模改代码）。
- 若需要主模型接力，只传 HANDOFF.md + manifest/summary 文件路径；不把全量 console log、抓包、所有源码复制进提示词。主模型按需打开原始数据。若模型宿主无法直接读取相同工作区，提供脱敏小型摘要与可访问的文件位置，不声称已经跨宿主唤醒。

## 10. 停止与交付判据

- 最小有用交付：P00–P04 核心矩阵与P08汇总，或者阻塞时真实已完成子集；A–F 缺组、低配环境不满足、hop切换不足、无法确认真实 socket drops 等明确标注。P05–P07按触发条件补充，避免无限扩展。
- 安全停止：生产健康下降、端口/规则冲突、隔离失败、资源OOM风险、磁盘空间不足、异常无法清理、凭据风险，立即停止该实验、只清理自有资源、保留证据；不能自行扩大权限或重启生产。
- 性能筛选停止：buffer已达到最小有效档且A/B/A成立；内存进入收益平台；3–5轮已足以定位明显差异。若需要改变算法/协议、增加新埋点、缺少合理资源预算或结果互相矛盾，交主模型，不继续猜测调参。
- 结果可说明“前置数据采集已完成/部分完成”，不可称“修复完成/正式验收通过”。最终 Q6 的同制品高损与公网正式验收、896MiB整机、1h、双JDK及S06–S11由父计划负责。24h soak不恢复，DNS 24h stale不改。

## 11. 给执行模型的任务指令（可直接复制）

> 你负责 rxlib 前置性能测试，不负责核心代码修复。严格执行本 MD 的 P00–P08，优先复用 rss-env 现有 benchmark 脚本。以可恢复的脚本运行测试，固定制品、记录每轮原始结果及失败，完成 RSS/Hy2 裸UDP、udp2raw、128端口hop 六组对照，采集 socket级drops、实际buffer、CPU/流量、延迟/重传、资源与必要profile。生产零影响，无隔离条件标 BLOCKED，不擅自改 Java、生产配置或降安全。测试结束输出 HANDOFF.md（精简、可追溯）及结构化数据文件；主模型按需读取证据进行归因、修复与Review。不要向主模型发送大量原始日志，不要为每轮测试反复请求主模型决策。若中断，按manifest恢复；若无法执行，明确报告阻塞和部分成果，不伪造结果。

## 12. 本文新增执行决策

六组短流三轮起步、长流分层筛选、最多一次失败诊断复跑、HANDOFF<=150行和建议2000–3000 tokens为节省模型额度的执行建议；正式验收仍遵父计划。实际 rss-env 脚本、测试环境权限、内部指标暴露及最新制品尚待执行模型本地核实。本文编写时仅读取父计划/AGENTS/历史报告，未运行测试，未修改生产源码或配置。
