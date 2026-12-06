# RSS `weak` 优化后长时与实网验收执行清单（中档模型独立执行）

> **用途**：承接主模型已完成的代码修复（`master@56f9e35c5` → 合并至 `rss-21@01945e876`，单因素 7 次原子提交，双 JDK 8 / JDK 21 `133/133` PASS & `PARANOID LEAK=0`），将剩余耗时较长的真实公网对照、`netem` 隔离测试、内存选型与 1 小时压测交由中档模型独立采集，避免消耗主模型上下文与 Token。
>
> **严禁重复执行已完成且有效的基线测试**：`T:\TEMP\ai\20261206\weak-pretest\` 中的前置基线（`cf3a971` 三载体短/长流）已有效留档，本清单仅对**优化后候选制品**执行增量验收与缺失单项采集。

---

## 0. 冻结候选制品与安全红线

| 项 | 冻结值 |
| --- | --- |
| **`master` 代码提交** | `56f9e35c5`（含 7 笔单因素提交：`73339a1d6` → `b42fd49dc` → `b0c506de0` → `be3fec416` → `aa3815575` → `8f9c94e7a` → `56f9e35c5`） |
| **`rss-21` 代码提交** | `01945e876`（`git merge-base --is-ancestor master rss-21 == 0`） |
| **Fat JAR 路径** | `C:\Users\Youfan-PC\.codex\worktrees\rss-whitelist-fix\rxlib\rxlib\target\rxlib-3.1.1-SNAPSHOT.jar` |
| **Fat JAR SHA-256** | `E2002775D3654320CD37B86E88AD77C1D4EC80C329FC45717D1E5BFCA0399E80` |
| **已修复采集工具** | `D:\projs\rss-env\rss\tools\bench-rss-vps247.py:1380` 已修复 `ss -u -a -n -m -p` 列索引 bug（`local=parts[3]`、`peer=parts[4]`），本轮起可准确归因本地监听端口（如 `:19910`、`:24000`）与 `skmem:(...,d<drops>)` |
| **原始产出目录** | `T:\TEMP\ai\YYYYMMDD\weak-post-opt\`（含 `HANDOFF.md`、`summary.json` 及各子项 JSON） |

### 生产保护红线（每轮前后强制核验）
1. **禁止触碰生产 RSS**：
   - `vps247` (`182.255.85.247`)：生产 PID `3999040`、`/home/rss-svr`、端口 `9900/tcp`、`8082/tcp`、`9910/udp`、`20000-20511/udp`。
   - `rssClient` (`192.168.31.4`)：生产端口 `6885`、`6896-6899`。
2. **禁止未经用户明确授权修改生产主机 `sysctl`、`netem`、防火墙或生产部署文件**。
   - **V3-P03 (`rmem_max`) 授权门禁**：若需在 `vps247` 临时切换 `net.core.rmem_max`，必须在隔离测试 namespace/容器内执行，**或先取得用户明确书面授权并记录回滚校验值**（原值 `212992`）。
3. **测试隔离**：所有测试进程、临时目录（`/tmp/rss-postopt-*`）、临时端口（服务端 `19900/19910/18445/24000-24127`，客户端 `16885/18083/...`）在退出与异常 `finally` 中强制清理，并校验 `vps_intact=true`、`cli_intact=true`、`nft_after_stop_empty=true`。
4. **凭证脱敏**：禁止在任何日志、JSON 或报告中写入明文密码、SSH 凭证或 FAST/udp2raw 密钥。

---

## 1. 任务清单与执行顺序

### Task 1（P0）：三载体六组优化后复测（短流 + 长流 + 真实 Hop `>=3` 次切换）
- **目的**：在相同实网条件下验证优化后制品对 `cf3a971` 基线与 Hysteria2 BBR 的真实收益，并验证 U00a 全范围 128 端口真实切换。
- **分组（3 轮随机交错短流 + 1 轮长流）**：
  - `A / B`：裸 UDP（`hop off`, `udp2raw off`）— **Transport Core 主归因基线**
  - `C / D`：外置 `udp2raw`（`--cipher-mode none --auth-mode hmac_sha1`，`hop off`）— **历史正式 C/D 门槛**
  - `E / F`：128 端口 Hop（候选池 `24000-24127`，`udp2raw off`，默认 `30s` 切换周期；注：生产默认仍为 `512` 端口 `20000-20511`）
- **关键参数**：
  - 短流：`12 MiB` 下载 / `6 MiB` 上传 / `4×3 MiB` 并发下载 / 普通 UDP `256B×150` + `8KiB×60` / 冷热 HTTP Ping
  - 长流：`100 MiB` 或持续 `>= 120s`（必须覆盖 **>= 3 次真实 hop 切换**，即 30s 周期下 `>= 110–120s` 传输；可采用限速或大流保证连续跨 3 次切换）
  - 服务端参数先按**当前默认 `rmem_max=212992`** + **新 896 MiB 低配 preset**（`-Xms128m -Xmx160m -XX:MaxDirectMemorySize=160m -Dapp.net.reactorThreadAmount=1`）运行。
- **必须采集字段**：
  - 每方向吞吐 `min / median / max`（KiB/s）、`RSS / Hy2` 配对比值、`sha_ok`、`tcp_fallback_bytes`
  - 双向公网 IP 字节与放大比（排除 `lo` 重复记账）
  - 分进程 CPU `s/GiB`（Server JVM / Server `epollEventLoop` / `udp2raw` / Hy2 / kernel softirq；Client 同口径）
  - **Socket 级丢包**：采集修复后的 `ss -u -a -n -m -p` 中精确 `local` 端口（`:19910`, `:19900`, `:24000`）的 `rb` / `drops` 与 `/proc/net/snmp` `UdpRcvbufErrors` 增量对照
  - **Hop 真实性证据（仅 E/F）**：
    - `nft list tables` 与 `nft list table inet rxrss_hop_24000_24127_pid_*`（验证 `udp dport 24001-24127 redirect to :24000` 多对一规则与停服后清空）
    - 抓包或 `conntrack -L -p udp` / 服务端统计确认：**实际观测到的不同目的端口数 `>= 4`**（3 次以上真实切换）、切换时刻前后 `1–5s` 吞吐/丢包/尾延迟曲线、零连接中断（`reset=0`, `tcp_fallback_bytes=0`）
    - 核对 RSS Client 侧每跳新 socket 在 grace 期（`2–8s`）后自动关闭，FD 无增长
- **判定标准**：
  - 全部大流 `sha_ok=true`、`tcp_fallback_bytes=0`
  - 裸 UDP `A/B`、udp2raw `C/D`、128-hop `E/F` 相对 Hysteria2 各方向 `>= 80%`（或逐项如实记录真实占比与残余差距，不得剔除慢轮）
  - 服务端 CPU `< 800 s/GiB`（额外目标接近 Hy2 `<= 1.25×`），IP 放大比目标 `1.25–1.50x`
  - Hop `E` 实际切换次数 `>= 3`、观测不同目的端口 `>= 4`、零断流、停服后 nft 表为空

### Task 2（P0）：`rmem_max` 单因素 A/B/A 对照与 Socket 级丢包定位（U01）
- **前提**：先在 Task 1 观察当前 `rmem_max=212992` 下的 `RSS` socket `drops` 与 `UdpRcvbufErrors`。
  - 若 Task 1 在 `rmem_max=212992` 下 `drops == 0` 且上传已达 `>= 80% Hy2`，只需在隔离 netns/本地容器验证即可，无需触碰 `vps247` sysctl。
  - 若 Task 1 仍出现非零 RSS socket `drops`，**先请求用户授权**（或在独立隔离 VM/netns 中）执行严格 A/B/A：
    1. `A1`：`rmem_max = 212992`（原值基线）
    2. `B1`：`rmem_max = 1048576`（1 MiB）
    3. `B2`：`rmem_max = 2097152`（2 MiB）
    4. `A2`：回退 `rmem_max = 212992` 并核实复现基线
- **必须采集字段**：`getsockopt(SO_RCVBUF)` / `ss skmem rb`、精确 socket `local` 与 `drops`、`/proc/net/snmp UdpRcvbufErrors`、上传吞吐、IP 放大比、Server CPU `s/GiB`。
- **判定标准**：明确给出最小可行 `rmem_max` 建议值，同时证明 `212992` 默认值下不会发生重传自激或崩溃。

### Task 3（P1）：隔离环境确定性 `netem` 弱网矩阵（U00/U05）
- **环境**：独立 Linux netns 或本地隔离 loopback/veth pair（`tc qdisc ... netem`，绝不对生产网卡执行 `tc`）。
- **矩阵**：
  - RTT：`180 ms`（必测），可扩展 `80 ms`、`300 ms`
  - 丢包：`0%`、`5%`、`10%`（双向对称 + 10% 上行 / 0% 下行 + 0% 上行 / 10% 下行 不对称各 1 组），3 固定随机种子
  - 负载：`12 MiB` DL、`6 MiB` UL、`4×3 MiB` 并发、普通 UDP `256B×150` + `8KiB×60`
- **必须采集字段**：吞吐、IP 放大比、`minRtt / srtt / cwnd / rto`、KCP `txRetr / txFastRetr / rxDup`、FEC `recovered / unrecoverable / parity`、Server/Client CPU `s/GiB`、普通 UDP 送达率与 P99。
- **判定标准**：
  - `180ms / 0%` 无损场景 `minRtt` 准确反映 `~180ms`（非 `0`）、无无效 ACK 2× 冗余
  - `180ms / 10%` 双向场景上传/下载稳定不塌陷、普通 UDP 送达率无回归（零重复、无 ARQ）
  - 与 `cf3a971` 基线同条件对比给出明确倍率

### Task 4（P1）：同窗 Legacy `L0 / L1` vs Native `N1` 回归对比（U00）
- **目的**：同时间窗口、同链路条件下对比冻结 `L0`（`f020f87e6d76...`）、最新 SOCKS5 增强 `L1`、最新 Native `N1`（裸 UDP + `udp2raw` 至少各 1 组 3 轮）。
- **必须采集字段**：冷/热 Ping P50、`12 MiB` DL、`6 MiB` UL、`4×3 MiB` 并发、IP 放大比、VPS CPU `s/GiB`、`tcp_fallback_bytes`。
- **判定标准**：`N1 >= 90% L0` 且 `N1 >= 90% L1`（预期继续大幅领先），同时区分公共 Core 收益（`L1` 相对 `L0` 提升）与 Native 独有收益（`N1` 相对 `L1` 提升）。

### Task 5（P1）：Server 896 MiB 严格预算 & Client `< 4 GiB` 边际收益选型（S11）
- **Server 896 MiB 严格整机/cgroup 验证**：
  - 优先在独立 `1 vCPU / 896 MiB` VM，或 `systemd`/`cgroup v2` 硬限（`MemoryHigh=580M`, `MemoryMax=700M`, `CPUQuota=100%`，JVM + `udp2raw` 同 cgroup，明确单列 OS 预留 `~196 MiB`）下运行新 `deploy/rss-svr/start.sh` 默认 preset（`-Xms128m -Xmx160m -XX:MaxDirectMemorySize=160m -Dapp.net.reactorThreadAmount=1`）。
  - 采集：`memory.current`、`memory.peak`、`memory.events`（`high / max / oom / oom_kill`）、`VmRSS`、`SwapUsed`、Netty `usedDirectMemory`、`jstat` YGC/FGC、吞吐与 CPU。
  - **额外验证**：确认 `ResourceWatchman` 在 nested cgroup 下读到精确 `700M` 限额且无误触发 `CRITICAL` 饿死 RPC/DNS。
- **Client `< 4 GiB` 边际收益选型**：
  - 固定 Server 896 MiB preset 与同一线路，Client 按档位阶梯实测：`512 MiB` → `1 GiB` → `1.5 GiB` → `2 GiB`（若仍未到平台则继续 `2.5 / 3 / 3.5 GiB`，严格 `< 4 GiB`）。
  - 负载：双向满载 + `4×3 MiB` 并发 + 短交互 + DNS + UDP + 故障恢复，每档 3 轮交错。
  - **平台停止判据**：相邻档位吞吐提升 `< 3–5%` 且 P99 / CPU `s/GiB` / 失败率无实质改善即停止扩张，选定较低平台档 `+ 128 MiB` 安全余量作为推荐 Client 预算。
  - 必须分开报告：Client JVM Heap、Direct、Native/线程栈、进程树内 `udp2raw` RSS、可归属 socket 缓冲，不重复计账，且停载后验证内存回落。

### Task 6（P1）：1 小时严格预算混合稳定性压测（S11 / Q6）
- **配置**：采用 Task 5 选定的 Server `896 MiB` preset + Client 推荐预算，执行 **60 分钟（3600s）连续混载**（不要求 24h）。
- **负载组成**：
  - 周期循环：`4 MiB` DL + `2 MiB` UL + `2×2 MiB` 并发 + 3× HTTP Ping + 普通 UDP `256B` & `8KiB` + DNS 查询
  - 至少包含 1 个持续饱和上传段（`>= 120s`）
  - 注入故障窗（单列统计，不混淆稳态失败率）：
    1. `T+1200s`：主动 `kill -9` 服务端受管 `udp2raw` 子进程 → 验证 S06 自动拉起、新 `generation` 同步、客户端自动对齐且业务恢复，零残留 `/tmp/rx-udp2raw-*`
    2. `T+2400s`：25s 路径黑洞（`SIGSTOP`/`SIGCONT`）→ 验证 `tcp 0 -> 1 -> 0` 无损切换且 `sha_ok=true`
    3. （若跑 hop 场景）全程自然跨 `>= 10` 次 hop 切换
  - 停载后观察 `60s / 120s / 180s` Grace 回落。
- **判定标准**：
  - 业务零未预期失败、100% SHA-256、普通 UDP 无整组 0%
  - `memory.events oom=0, oom_kill=0`、无 RSS/FD/Thread/conntrack 持续增长趋势、停载后资源回落
  - 日志全量扫描：`LEAK=0`、`OOM=0`、活跃通道非预期 `epoll_ctl` 错为 `0`、`pool_capacity` 错为 `0`
  - 退出后校验 `vps_intact=true`、`cli_intact=true`、无残留子进程/nft 表/临时密钥文件

---

## 2. 回交主模型的最小产物格式

中档模型完成后只需向主模型交付以下 2 个汇总文件（原始大日志留存磁盘索引即可）：
1. `T:\TEMP\ai\YYYYMMDD\weak-post-opt\HANDOFF.md`（≤ 150 行：环境与制品 SHA、6 项 Task 结论表、未达标项与异常摘要、原始文件索引）
2. `T:\TEMP\ai\YYYYMMDD\weak-post-opt\summary.json`（机器可读指标汇总：每组吞吐/比值/CPU/放大比/socket drops/hop 端口数/cgroup peak/1h soak 汇总）
